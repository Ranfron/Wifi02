package hashbench

/**
 * BLAKE3 (default hash mode only), written plainly in Kotlin with no SIMD - which is what a pure-Kotlin library on
 * Android is. It exists to MEASURE and to check the claims about BLAKE3 against this app's pipeline; it is not part of
 * the app. Checked against the official test vectors (see Blake3Check).
 */
class Blake3 {
    private companion object {
        val IV = intArrayOf(0x6A09E667, -0x4498517B, 0x3C6EF372, -0x5AB00AC6, 0x510E527F, -0x64FA9774, 0x1F83D9AB, 0x5BE0CD19)
        val PERM = intArrayOf(2, 6, 3, 10, 7, 0, 4, 13, 1, 11, 12, 5, 9, 14, 15, 8)
        const val CHUNK_START = 1
        const val CHUNK_END = 2
        const val PARENT = 4
        const val ROOT = 8
        const val BLOCK = 64
        const val CHUNK = 1024
    }

    private val state = IntArray(16)
    private val msg = IntArray(16)
    private val tmp = IntArray(16)

    // chunk state
    private val cv = IV.copyOf()
    private val block = ByteArray(BLOCK)
    private var blockLen = 0
    private var blocksDone = 0
    private var chunkCounter = 0L
    private val stack = ArrayList<IntArray>()
    private var totalChunks = 0L

    private fun g(a: Int, b: Int, c: Int, d: Int, mx: Int, my: Int) {
        val s = state
        s[a] = s[a] + s[b] + mx
        s[d] = Integer.rotateRight(s[d] xor s[a], 16)
        s[c] = s[c] + s[d]
        s[b] = Integer.rotateRight(s[b] xor s[c], 12)
        s[a] = s[a] + s[b] + my
        s[d] = Integer.rotateRight(s[d] xor s[a], 8)
        s[c] = s[c] + s[d]
        s[b] = Integer.rotateRight(s[b] xor s[c], 7)
    }

    private fun round() {
        val m = msg
        g(0, 4, 8, 12, m[0], m[1]); g(1, 5, 9, 13, m[2], m[3]); g(2, 6, 10, 14, m[4], m[5]); g(3, 7, 11, 15, m[6], m[7])
        g(0, 5, 10, 15, m[8], m[9]); g(1, 6, 11, 12, m[10], m[11]); g(2, 7, 8, 13, m[12], m[13]); g(3, 4, 9, 14, m[14], m[15])
    }

    /** Compresses msg[] with [chain]; leaves the 8-word result in [out]. */
    private fun compress(chain: IntArray, counter: Long, len: Int, flags: Int, out: IntArray) {
        val s = state
        for (i in 0 until 8) s[i] = chain[i]
        s[8] = IV[0]; s[9] = IV[1]; s[10] = IV[2]; s[11] = IV[3]
        s[12] = counter.toInt(); s[13] = (counter ushr 32).toInt(); s[14] = len; s[15] = flags
        for (r in 0 until 7) {
            round()
            if (r < 6) {
                for (i in 0 until 16) tmp[i] = msg[PERM[i]]
                System.arraycopy(tmp, 0, msg, 0, 16)
            }
        }
        for (i in 0 until 8) out[i] = s[i] xor s[i + 8]
    }

    private fun loadBlock() {
        for (i in 0 until 16) {
            val o = i * 4
            msg[i] = (block[o].toInt() and 0xFF) or ((block[o + 1].toInt() and 0xFF) shl 8) or
                    ((block[o + 2].toInt() and 0xFF) shl 16) or ((block[o + 3].toInt() and 0xFF) shl 24)
        }
    }

    private fun startFlag() = if (blocksDone == 0) CHUNK_START else 0

    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        var pos = offset
        var left = length
        while (left > 0) {
            if (blocksDone * BLOCK + blockLen == CHUNK) {
                // the chunk is full and more data follows: it is not the last one
                finishChunk(false)
            }
            if (blockLen == BLOCK) {
                loadBlock()
                compress(cv, chunkCounter, BLOCK, startFlag(), cv)
                blocksDone++
                blockLen = 0
            }
            val take = minOf(BLOCK - blockLen, left)
            System.arraycopy(data, pos, block, blockLen, take)
            blockLen += take; pos += take; left -= take
        }
    }

    /** Ends the current chunk (its last block) and pushes its chaining value. */
    private fun finishChunk(@Suppress("UNUSED_PARAMETER") last: Boolean) {
        java.util.Arrays.fill(block, blockLen, BLOCK, 0)
        loadBlock()
        val out = IntArray(8)
        compress(cv, chunkCounter, blockLen, startFlag() or CHUNK_END, out)
        totalChunks++
        var node = out
        var n = totalChunks
        while (n and 1L == 0L) {
            node = parent(stack.removeAt(stack.size - 1), node, 0)
            n = n shr 1
        }
        stack.add(node)
        System.arraycopy(IV, 0, cv, 0, 8)
        blockLen = 0; blocksDone = 0; chunkCounter++
    }

    private fun parent(left: IntArray, right: IntArray, extra: Int): IntArray {
        for (i in 0 until 8) { msg[i] = left[i]; msg[i + 8] = right[i] }
        val out = IntArray(8)
        compress(IV, 0, BLOCK, PARENT or extra, out)
        return out
    }

    /** The 32-byte hash. */
    fun digest(): ByteArray {
        // the last chunk: compressed with CHUNK_END, and with ROOT when it is the only chunk
        java.util.Arrays.fill(block, blockLen, BLOCK, 0)
        loadBlock()
        val out = IntArray(8)
        if (stack.isEmpty()) {
            compress(cv, chunkCounter, blockLen, startFlag() or CHUNK_END or ROOT, out)
            return toBytes(out)
        }
        compress(cv, chunkCounter, blockLen, startFlag() or CHUNK_END, out)
        var node = out
        var i = stack.size - 1
        while (i >= 0) {
            node = parent(stack[i], node, if (i == 0) ROOT else 0)
            i--
        }
        return toBytes(node)
    }

    private fun toBytes(w: IntArray): ByteArray {
        val b = ByteArray(32)
        for (i in 0 until 8) for (j in 0 until 4) b[i * 4 + j] = (w[i] ushr (8 * j)).toByte()
        return b
    }
}
