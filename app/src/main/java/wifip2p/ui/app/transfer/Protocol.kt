package wifip2p.ui.app.transfer

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Wire protocol (v2). Everything is big-endian.
 *
 * Control messages are small length-prefixed frames: `[type:1][length:4][payload]`.
 * File contents are NOT framed: after FILE_START the sender writes exactly `size - offset` raw bytes,
 * then FILE_END carries the CRC-32 of the whole file.
 *
 *   both    : HELLO, HEARTBEAT (idle side every few seconds; the receiver also during transfers)
 *   sender  : BATCH -> (receiver: BATCH_REPLY) ->
 *             { FILE(header with key) -> (receiver: FILE_START(offset) or a refusal),
 *               raw bytes, FILE_END -> (receiver: FILE_ACK) }* -> BATCH_END
 *
 * [FILE_START.offset] lets an interrupted file continue where it stopped: the receiver keeps the
 * partial bytes, the sender sends only the rest.
 */
object Protocol {
    const val PORT = 1995
    const val MAGIC = 0x57465032 // "WFP2"
    const val VERSION = 2

    /** Longest device id that is read from a HELLO. */
    const val MAX_DEVICE_ID_CHARS = 40

    const val ROLE_SENDER = 1
    const val ROLE_RECEIVER = 2

    const val TYPE_HELLO = 1
    const val TYPE_BATCH = 2
    const val TYPE_BATCH_REPLY = 3
    const val TYPE_FILE = 4
    const val TYPE_FILE_END = 5
    const val TYPE_FILE_ACK = 6
    const val TYPE_BATCH_END = 7
    const val TYPE_FILE_START = 8
    const val TYPE_HEARTBEAT = 9

    /** Sender -> receiver, right after FILE_START when the receiver offered lanes (see [StripeBegin]). */
    const val TYPE_STRIPE_BEGIN = 10

    /** Link speed test: sender -> receiver, followed by that many throw-away bytes (see [Probe]). */
    const val TYPE_PROBE = 11

    /** Receiver -> sender: all the bytes of the test have arrived (see [ProbeDone]). */
    const val TYPE_PROBE_DONE = 12
    /** A short message on its own connection, so it never waits behind a file. */
    const val TYPE_NOTE = 13
    const val ROLE_CONTROL = 3
    const val CAP_NOTES = 16

    /** HELLO capability: understands the link speed test. Only phones that say so are sent a PROBE frame. */
    const val CAP_PROBE = 4

    /** A test never asks for more than this, whatever a peer says. */
    const val MAX_PROBE_BYTES = 256L * 1024 * 1024

    /** HELLO capability bits. The field is optional, so builds before 1.4.0 simply do not have any. */
    const val CAP_LANES = 1

    /**
     * Big files travel as VERIFIED records (each with its own CRC-32), so a damaged chunk is caught at once and the
     * file resumes from the last verified byte instead of being thrown away. Lanes (1.4.0 preview builds had only
     * [CAP_LANES], with unverified records) are used only with peers that have this bit.
     */
    const val CAP_VERIFIED = 2

    /**
     * Small files go without a question per file: the sender announces a file and sends it at once, and does not wait
     * for the receiver's START and ACK before the next one (see [FileHeader.optimistic]). On a link with a round trip
     * of a few milliseconds this removes about two round trips per file - the difference between 20 and 50 MB/s for
     * a folder of photos. Only used when BOTH phones say so in their HELLO.
     */
    const val CAP_FAST_FILES = 8

    fun supportsFastFiles(peerCaps: Int): Boolean = peerCaps and CAP_FAST_FILES != 0

    /** Lanes and verified records are used only with a peer that says so. */
    fun supportsVerifiedRecords(peerCaps: Int): Boolean = peerCaps and CAP_VERIFIED != 0

    const val MAX_PAYLOAD = 64 * 1024
    const val MAX_FILES_PER_BATCH = 1_000_000
    const val MAX_NAME_CHARS = 255
    const val MAX_KEY_CHARS = 128

    /** The role the other side must have on the same connection. */
    fun complementOf(role: Int): Int? = when (role) {
        ROLE_SENDER -> ROLE_RECEIVER
        ROLE_RECEIVER -> ROLE_SENDER
        ROLE_CONTROL -> ROLE_CONTROL
        else -> null
    }
}

open class ProtocolException(message: String) : IOException(message)

/** The two phones run different builds of the app. Reported to the user, not retried silently. */
class VersionMismatchException(message: String) : ProtocolException(message)

class Frame(val type: Int, val payload: ByteArray = EMPTY) {
    companion object {
        val EMPTY = ByteArray(0)
    }
}

object FrameIO {

    private const val HEADER_SIZE = 5

    @Throws(IOException::class)
    fun write(out: OutputStream, frame: Frame) {
        val size = frame.payload.size
        if (size > Protocol.MAX_PAYLOAD) {
            throw ProtocolException("Frame too large: $size")
        }
        // One single write() so a small control frame never gets split into several tiny TCP packets.
        val buffer = ByteArray(HEADER_SIZE + size)
        buffer[0] = frame.type.toByte()
        buffer[1] = (size ushr 24).toByte()
        buffer[2] = (size ushr 16).toByte()
        buffer[3] = (size ushr 8).toByte()
        buffer[4] = size.toByte()
        System.arraycopy(frame.payload, 0, buffer, HEADER_SIZE, size)
        out.write(buffer)
        out.flush()
    }

    @Throws(IOException::class)
    fun read(input: InputStream): Frame {
        val header = ByteArray(HEADER_SIZE)
        readFully(input, header, HEADER_SIZE)
        val type = header[0].toInt() and 0xFF
        val size = ((header[1].toInt() and 0xFF) shl 24) or
                ((header[2].toInt() and 0xFF) shl 16) or
                ((header[3].toInt() and 0xFF) shl 8) or
                (header[4].toInt() and 0xFF)
        if (size < 0 || size > Protocol.MAX_PAYLOAD) {
            throw ProtocolException("Invalid frame size: $size")
        }
        if (size == 0) {
            return Frame(type, Frame.EMPTY)
        }
        val payload = ByteArray(size)
        readFully(input, payload, size)
        return Frame(type, payload)
    }

    /** Reads up to [length] bytes. Returns less than [length] only when the stream ended. */
    @Throws(IOException::class)
    fun readUpTo(input: InputStream, buffer: ByteArray, length: Int): Int {
        var offset = 0
        while (offset < length) {
            val n = input.read(buffer, offset, length - offset)
            if (n < 0) {
                break
            }
            offset += n
        }
        return offset
    }

    /** Reads exactly [length] bytes or throws [EOFException]. */
    @Throws(IOException::class)
    fun readFully(input: InputStream, buffer: ByteArray, length: Int) {
        val n = readUpTo(input, buffer, length)
        if (n < length) {
            throw EOFException("Connection closed ($n of $length bytes)")
        }
    }
}

private inline fun encode(block: (DataOutputStream) -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream(64)
    DataOutputStream(bytes).use(block)
    return bytes.toByteArray()
}

private inline fun <T> decode(frame: Frame, expectedType: Int, block: (DataInputStream) -> T): T {
    if (frame.type != expectedType) {
        throw ProtocolException("Unexpected message type ${frame.type} (expected $expectedType)")
    }
    return DataInputStream(ByteArrayInputStream(frame.payload)).use(block)
}

/** First message sent by both sides right after the TCP connection is up. */
data class Hello(
    val role: Int,
    val deviceName: String,
    val version: Int = Protocol.VERSION,
    /** The nonce of the QR code the guest scanned; empty when the guest found the host by search. */
    val token: String = "",
    /**
     * A random id made once per installation. It tells two phones with the same name apart, so a file
     * that belongs to one phone is never sent to the other. Builds before 1.3.0 do not send it (empty);
     * they ignore it when they receive it, because it is the last field of the frame.
     */
    val deviceId: String = "",
    /**
     * What this build can do beyond the base protocol ([Protocol.CAP_LANES], ...). Last field of the frame, after
     * [deviceId]: builds before 1.4.0 do not read it, and send none (0), so both sides fall back to one connection.
     */
    val caps: Int = 0
) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_HELLO, encode {
        it.writeInt(Protocol.MAGIC)
        it.writeShort(version)
        it.writeByte(role)
        it.writeUTF(deviceName.take(64))
        it.writeUTF(token.take(32))
        it.writeUTF(deviceId.take(Protocol.MAX_DEVICE_ID_CHARS))
        it.writeInt(caps)
    })

    companion object {
        fun parse(frame: Frame): Hello = decode(frame, Protocol.TYPE_HELLO) {
            if (it.readInt() != Protocol.MAGIC) {
                throw ProtocolException("The other device is not running this app")
            }
            val version = it.readUnsignedShort()
            if (version != Protocol.VERSION) {
                throw VersionMismatchException("The two phones run different versions of the app - update both")
            }
            val role = it.readUnsignedByte()
            val name = it.readUTF()
            val token = it.readUTF()
            // absent in the HELLO of older builds
            val deviceId = if (it.available() > 0) it.readUTF().take(Protocol.MAX_DEVICE_ID_CHARS) else ""
            val caps = if (it.available() >= 4) it.readInt() else 0
            Hello(role = role, deviceName = name, version = version, token = token, deviceId = deviceId, caps = caps)
        }
    }
}

data class BatchInfo(val fileCount: Int, val totalBytes: Long) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_BATCH, encode {
        it.writeInt(fileCount)
        it.writeLong(totalBytes)
    })

    companion object {
        fun parse(frame: Frame): BatchInfo = decode(frame, Protocol.TYPE_BATCH) {
            val count = it.readInt()
            val total = it.readLong()
            if (count < 0 || count > Protocol.MAX_FILES_PER_BATCH || total < 0) {
                throw ProtocolException("Invalid batch description")
            }
            BatchInfo(count, total)
        }
    }
}

data class BatchReply(val accepted: Boolean, val message: String) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_BATCH_REPLY, encode {
        it.writeBoolean(accepted)
        it.writeUTF(message.take(300))
    })

    companion object {
        fun parse(frame: Frame): BatchReply = decode(frame, Protocol.TYPE_BATCH_REPLY) {
            BatchReply(accepted = it.readBoolean(), message = it.readUTF())
        }
    }
}

/**
 * Announces one file. [key] identifies the file across attempts: a resumed transfer announces the
 * same key, so the receiver can find the bytes it already has.
 */
data class FileHeader(
    val index: Int,
    val name: String,
    val size: Long,
    val mimeType: String,
    val lastModified: Long,
    val key: String = "",
    /**
     * "The whole file follows right now, from byte 0, then FILE_END - do not wait for my reaction to your START." The
     * receiver still answers START (it may already have the file, or refuse it) and ACK as usual, and swallows the bytes
     * it does not need. Last field of the frame and written only when set, so a build that does not know it never
     * sees it (the sender sets it only for a peer with [Protocol.CAP_FAST_FILES]).
     */
    val optimistic: Boolean = false
) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_FILE, encode {
        it.writeInt(index)
        it.writeUTF(name.take(Protocol.MAX_NAME_CHARS))
        it.writeLong(size)
        it.writeUTF(mimeType.take(100))
        it.writeLong(lastModified)
        it.writeUTF(key.take(Protocol.MAX_KEY_CHARS))
        if (optimistic) {
            it.writeByte(FLAG_OPTIMISTIC)
        }
    })

    companion object {
        fun parse(frame: Frame): FileHeader = decode(frame, Protocol.TYPE_FILE) {
            val index = it.readInt()
            val name = it.readUTF()
            val size = it.readLong()
            val mime = it.readUTF()
            val modified = it.readLong()
            val key = it.readUTF()
            if (index < 0 || size < 0 || key.length > Protocol.MAX_KEY_CHARS) {
                throw ProtocolException("Invalid file header")
            }
            val flags = if (it.available() > 0) it.readUnsignedByte() else 0
            FileHeader(index, name, size, mime, modified, key, optimistic = flags and FLAG_OPTIMISTIC != 0)
        }

        private const val FLAG_OPTIMISTIC = 1
    }
}

/**
 * The receiver's answer to a FILE header: either "send from [offset]" (0 for a new file, more for a
 * resumed one), or a refusal with a [refusal] reason, in which case no bytes are sent at all.
 */
data class FileStart(
    val index: Int,
    val offset: Long,
    val prefixCrc: Long = 0L,
    val refusal: String = "",
    /** The file is already complete on the receiving phone: no bytes are sent for it. */
    val alreadyStored: Boolean = false,
    /**
     * Optional, last field: the receiver can take this file over several connections ("lanes") and says where the
     * sender may open them. Builds before 1.4.0 do not read it and never send it, so they stay on one connection.
     */
    val offer: LaneOffer? = null
) {

    val accepted: Boolean
        get() = refusal.isEmpty()

    fun toFrame(): Frame = Frame(Protocol.TYPE_FILE_START, encode {
        it.writeInt(index)
        it.writeLong(offset)
        it.writeInt(prefixCrc.toInt())
        it.writeUTF(refusal.take(300))
        it.writeBoolean(alreadyStored)
        it.writeBoolean(offer != null)
        if (offer != null) {
            it.writeUTF(offer.token.take(LaneTokens.LENGTH))
            it.writeByte(offer.maxLanes.coerceIn(1, LanePlanner.MAX_LANES))
            val endpoints = offer.endpoints.take(LanePlanner.MAX_ENDPOINTS)
            it.writeByte(endpoints.size)
            for (e in endpoints) {
                it.writeUTF(e.host.take(64))
                it.writeShort(e.port)
                it.writeByte(e.kind.code)
            }
        }
    })

    companion object {
        fun parse(frame: Frame): FileStart = decode(frame, Protocol.TYPE_FILE_START) {
            val index = it.readInt()
            val offset = it.readLong()
            val prefixCrc = it.readInt().toLong() and 0xFFFFFFFFL
            val refusal = it.readUTF()
            val alreadyStored = it.readBoolean()
            if (index < 0 || offset < 0) {
                throw ProtocolException("Invalid file start")
            }
            var offer: LaneOffer? = null
            if (it.available() > 0 && it.readBoolean()) {
                val token = it.readUTF()
                val maxLanes = it.readUnsignedByte()
                val count = it.readUnsignedByte()
                if (!LaneTokens.isValid(token) || maxLanes !in 1..LanePlanner.MAX_LANES || count > LanePlanner.MAX_ENDPOINTS) {
                    throw ProtocolException("Invalid lane offer")
                }
                val endpoints = ArrayList<LaneEndpoint>(count)
                repeat(count) {_ ->
                    val host = it.readUTF()
                    val port = it.readUnsignedShort()
                    val kind = LaneKind.fromCode(it.readUnsignedByte())
                    endpoints.add(LaneEndpoint(host, port, kind))
                }
                offer = LaneOffer(token, maxLanes, endpoints)
            }
            FileStart(index, offset, prefixCrc, refusal, alreadyStored, offer)
        }
    }
}

/** "Here come [bytes] bytes that only measure the link: read them and throw them away", then answer with [ProbeDone]. */
data class Probe(val id: Int, val bytes: Long) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_PROBE, encode {
        it.writeInt(id)
        it.writeLong(bytes)
    })

    companion object {
        fun parse(frame: Frame): Probe = decode(frame, Protocol.TYPE_PROBE) {
            val id = it.readInt()
            val bytes = it.readLong()
            if (bytes < 1 || bytes > Protocol.MAX_PROBE_BYTES) {
                throw ProtocolException("Invalid link test size")
            }
            Probe(id, bytes)
        }
    }
}

data class ProbeDone(val id: Int) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_PROBE_DONE, encode { it.writeInt(id) })

    companion object {
        fun parse(frame: Frame): ProbeDone = decode(frame, Protocol.TYPE_PROBE_DONE) { ProbeDone(it.readInt()) }
    }
}

/** What a link test measured: how many bytes went through one connection, and how long until the receiver had them all. */
data class ProbeResult(val bytes: Long, val nanos: Long) {
    val megabytesPerSecond: Double get() = if (nanos <= 0) 0.0 else bytes / 1_000_000.0 / (nanos / 1e9)
}

/**
 * Sender -> receiver, straight after a FILE_START that carried a [LaneOffer]: how many extra lanes the sender managed
 * to open ([lanes], 0 = none) and whether the file follows as verified records ([records], see [StripeIO]) - spread
 * over this connection and the lanes - or as plain bytes on this connection, as before.
 */
data class StripeBegin(
    val index: Int,
    val lanes: Int,
    /** The file follows as verified records on this connection (and the lanes); false = plain bytes, as before. */
    val records: Boolean = false
) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_STRIPE_BEGIN, encode {
        it.writeInt(index)
        it.writeByte(lanes)
        it.writeBoolean(records)
    })

    companion object {
        fun parse(frame: Frame): StripeBegin = decode(frame, Protocol.TYPE_STRIPE_BEGIN) {
            val index = it.readInt()
            val lanes = it.readUnsignedByte()
            val records = it.available() > 0 && it.readBoolean()
            if (index < 0 || lanes > LanePlanner.MAX_LANES) {
                throw ProtocolException("Invalid stripe start")
            }
            StripeBegin(index, lanes, records)
        }
    }
}

/**
 * Sent by the sender after the raw bytes of a file. [crc32] is the CRC-32 of the WHOLE file (the
 * stored part included on a resume). [incomplete] = true means the sending phone could not read the
 * whole file: the missing bytes were padded so the stream stays in sync, and the file is dropped.
 */
data class FileEnd(val crc32: Long, val incomplete: Boolean = false) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_FILE_END, encode {
        it.writeInt(crc32.toInt())
        it.writeBoolean(incomplete)
    })

    companion object {
        fun parse(frame: Frame): FileEnd = decode(frame, Protocol.TYPE_FILE_END) {
            val crc = it.readInt().toLong() and 0xFFFFFFFFL
            FileEnd(crc, it.readBoolean())
        }
    }
}

data class FileAck(val index: Int, val ok: Boolean, val message: String) {

    fun toFrame(): Frame = Frame(Protocol.TYPE_FILE_ACK, encode {
        it.writeInt(index)
        it.writeBoolean(ok)
        it.writeUTF(message.take(300))
    })

    companion object {
        fun parse(frame: Frame): FileAck = decode(frame, Protocol.TYPE_FILE_ACK) {
            FileAck(index = it.readInt(), ok = it.readBoolean(), message = it.readUTF())
        }
    }
}

/** Liveness signal. Sent between files and by the receiver during transfers, never inside file data. */
object Heartbeat {
    fun frame(): Frame = Frame(Protocol.TYPE_HEARTBEAT)
}
