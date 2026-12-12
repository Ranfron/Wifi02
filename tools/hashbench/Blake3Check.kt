package hashbench

/** Checks Blake3 against the official vectors. Run: java -cp ... hashbench.Blake3CheckKt */
fun main() {
    var bad = 0
    for ((len, expected) in Blake3Vectors.hashes) {
        val input = ByteArray(len) { (it % 251).toByte() }
        // feed in awkward pieces too, to exercise the incremental path
        val h = Blake3()
        var p = 0
        var step = 1
        while (p < len) {
            val n = minOf(step, len - p)
            h.update(input, p, n)
            p += n
            step = (step * 3 + 1) % 1500 + 1
        }
        val got = h.digest().joinToString("") { "%02x".format(it) }
        if (got != expected) { bad++; println("MISMATCH len=$len\n  got      $got\n  expected $expected") }
    }
    println(if (bad == 0) "BLAKE3: all ${Blake3Vectors.hashes.size} official vectors match" else "BLAKE3: $bad mismatches")
    if (bad != 0) kotlin.system.exitProcess(1)
}
