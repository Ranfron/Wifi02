package hashbench

import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.CRC32C

/**
 * Single-thread throughput of the candidates for a file checksum on 512 KB chunks (the app's chunk size).
 * Run: java -cp ... hashbench.HashBenchKt [seconds-per-case]
 * The numbers are for THIS machine and the JVM it runs; a phone is different (that is the point of running it there).
 */
fun main(args: Array<String>) {
    val seconds = args.firstOrNull()?.toDoubleOrNull() ?: 4.0
    val chunk = ByteArray(512 * 1024).also { java.util.Random(1).nextBytes(it) }

    fun bench(name: String, work: (ByteArray) -> Unit) {
        // warm up so the JIT has compiled the hot loop
        val warmEnd = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < warmEnd) work(chunk)
        var bytes = 0L
        val start = System.nanoTime()
        val end = start + (seconds * 1e9).toLong()
        while (System.nanoTime() < end) { work(chunk); bytes += chunk.size }
        val mbs = bytes / 1e6 / ((System.nanoTime() - start) / 1e9)
        println("%-34s %8.0f MB/s".format(name, mbs))
    }

    println("java ${System.getProperty("java.version")} on ${System.getProperty("os.arch")}, 512 KB chunks, ${seconds}s each")
    val crc = CRC32(); bench("CRC-32 (java.util.zip)") { crc.update(it, 0, it.size) }
    val crcc = CRC32C(); bench("CRC-32C (java.util.zip)") { crcc.update(it, 0, it.size) }
    val sha = MessageDigest.getInstance("SHA-256"); bench("SHA-256 (JDK MessageDigest)") { sha.update(it) }
    bench("BLAKE3 (plain Kotlin, no SIMD)") { Blake3().also { h -> h.update(it) }.digest() }
}
