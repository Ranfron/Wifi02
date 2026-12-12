# hashbench

Not part of the app. Measures the candidates for a file checksum on the app's chunk size (512 KB), one thread.

* `Blake3.kt`: BLAKE3 in plain Kotlin (no SIMD), like a pure-Kotlin library on Android. `Blake3Check.kt` checks it against
  the 35 official test vectors (`Blake3Vectors.kt`, from github.com/BLAKE3-team/BLAKE3), fed in awkward pieces.
* `HashBench.kt`: CRC-32, CRC-32C, SHA-256 (JDK `MessageDigest`) and the plain-Kotlin BLAKE3.

```
kotlinc Blake3.kt Blake3Vectors.kt Blake3Check.kt HashBench.kt -d out
java -cp out:kotlin-stdlib.jar hashbench.Blake3CheckKt      # all 35 official vectors match
java -cp out:kotlin-stdlib.jar hashbench.HashBenchKt 4      # 4 seconds per case
```

Result on the machine this was written on (Xeon with SHA extensions, JDK 21, 512 KB chunks):

| | MB/s |
|---|---|
| CRC-32 (java.util.zip) | ~72,000 |
| CRC-32C (java.util.zip) | ~76,000 |
| SHA-256 (JDK) | ~1,600 |
| BLAKE3, plain Kotlin | ~270 |

This is NOT a phone. Run the equivalent on the phones you care about before choosing a whole-file hash.
