# Turbo: lanes, verified records and the USB cable (1.4.0 - 1.4.1)

## What it does

A big file is sent over **several TCP connections at once**, and some of them can run over a **USB cable**.
Everything else is unchanged: one ordered file, one CRC-32, resume from the stored prefix, "only whole files appear".

```
sender                                        receiver
  FILE(index, name, size...)  ------------->
                              <-------------  FILE_START(offset, prefixCrc, [OFFER: token, maxLanes, endpoints])
  open lanes to the endpoints (token) ------>  lane listener admits only the one-time token
  STRIPE_BEGIN(index, lanes)  ------------->
  records on main + lanes     ------------->  per-connection reader threads -> reorder buffer -> ChunkPipe (CRC, disk)
  FILE_END(crc)               ------------->
                              <-------------  FILE_ACK
```

* **The receiver listens, the sender dials**, whichever phone is the Wi-Fi Direct host. The offer lists the
  receiver's addresses: the one the main connection runs on, plus the cable's address when there is one.
* **Records** (1.4.1): `[offset:8][length:4][crc32:4][bytes]`; length 0 ends a connection. Each connection carries rising
  offsets. The receiver checks every record's CRC-32 before it lets the record in, on the thread of its connection.
  A damaged record stops the transfer *there*: everything verified and contiguous before it is still handed to the
  disk, the file is suspended like after a dropped link, and it resumes from that byte. A lane that delivered a
  damaged record is left out for `laneCoolDownMs`. Records are also used with zero extra lanes (one connection).
* **No scheduler to tune**: one producer reads the file in order; one writer per connection takes the next chunk when
  its connection is free. A faster connection takes more chunks.
* **Bounded memory**: the receiver lets out-of-order data in only up to `stripeWindowChunks` chunks, except the chunk it
  is waiting for, which is always let in. Every connection delivers rising offsets, so that chunk is always at the head
  of its connection and a full window cannot deadlock (a test removes that rule and fails).
* **Lane plan** (`LanePlanner`): with a cable, about half of the lanes use it; otherwise all extra lanes use the link.
  Default is 4 lanes in total (`Tuning.maxLanes`), files from 16 MB (`Tuning.stripeMinBytes`).
* **If anything goes wrong**: a lane that cannot be opened is skipped; if none opens, the file goes over the main
  connection; a lane that breaks mid-file interrupts that file exactly like a broken link (the stored prefix is kept
  and the file resumes), and striping stays off for two minutes (`laneCoolDownMs`) so a bad lane cannot make every retry
  fail. A broken *main* connection does not switch striping off.

## Wire compatibility with 1.3.x

Nothing in the protocol version changed. New fields are the last field of an existing frame, which 1.3 ignores:

* `HELLO.caps` (int): bit 0 = lanes, bit 1 = verified records (1.4.1). Lanes and records are used only with a peer that
  has bit 1; the 1.4.0 preview (bit 0 only, records without checksum) is treated like an old build.
* `FILE_START.offer`: only sent to a peer that said it verifies.
* `STRIPE_BEGIN` (type 10): index, lane count, `records` flag; only sent after an offer.

Checked with the real builds as separate processes: 1.3.2 / 1.4.0 preview / 1.4.1 in every pairing that matters (an
old or preview phone on either side: no lanes, files arrive intact), and 1.4.1 with 1.4.1 (4 lanes on both sides).

## Security

* A lane is admitted only with a 128-bit one-time token that was sent over the already connected link; unknown or spent
  tokens, garbage, and more lanes than allowed are dropped. At most 16 half-open lane handshakes, 5 s timeout each.
* The sender dials **only private IPv4 literals** from the offer (never names, never public addresses).
* A hostile sender cannot overflow the receiver: records over 4 MB, records outside the file, overlapping or repeated
  records fail the transfer.
* The lane listener exists only while a link exists.
* The data on lanes is **not encrypted by the app** (same as the main connection): on Wi-Fi Direct the WPA2 link
  encrypts it, on the cable it is a plain cable. TLS is a separate step.

## The USB cable: what is needed

USB tethering turns the cable into a normal network (RNDIS/NCM). One phone (the "gadget") owns it (usually
`192.168.42.129`), the other (the "host") gets an address from it. To the engine this is one more address.

1. Plug the cable in and switch on **USB tethering** on either phone. An app cannot do that by itself; the session screen
   shows a hint while a cable is plugged in, and a tap opens the system tethering screen.
2. The app finds the cable's network by the interface name (`rndis*`, `usb*`, `ncm*`, `eth*`) and advertises its address.
3. The sender binds the cable lanes to the USB network when Android has one for it (`AndroidLaneDialer`); the phone
   that provides the tethering has no such network object and leaves from the cable's own address.

**Limits you should know about**

* The USB host phone must manage USB Ethernet. Newer Android versions do, many older ones do not, and then the cable
  never gets an address: the app then just stays on Wi-Fi. Test the pair you care about.
* A cable only helps if both ports and the cable are fast (USB 3.x); a USB 2.0 cable is not faster than good Wi-Fi.
* This is **not tested on real phones** here. The decision logic, wire format, security and fallbacks are tested; the
  Android routing of the USB lane is written for the documented behaviour and needs a real pair to confirm.

## Why not BLAKE3 + Merkle tree (Bao verified streaming)?

A proposal to replace CRC-32 with BLAKE3 and a Merkle tree was examined. Its goals are right (check chunks one by one,
do not lose a whole file to one bad chunk, a stronger whole-file hash); 1.4.1 reaches the first two without it. Why the
rest was left out:

* **Striping does not need a mergeable hash.** The receiver puts the chunks back in order *before* the file is hashed,
  so SHA-256 would also be one plain sequential hash. (The CRC *combine* in the code is for resume, not for lanes.)
* **Speed.** The proposal assumes BLAKE3 is ~3x faster than SHA-256 on phones. That holds for BLAKE3 with SIMD; the
  library suggested (appmattus cryptohash) is plain Kotlin. `tools/hashbench` has a BLAKE3 in plain Kotlin that matches all
  35 official test vectors, measured on 512 KB chunks, one thread, JIT warmed up (Xeon with SHA extensions, JDK 21):
  CRC-32 ~72,000 MB/s, CRC-32C ~76,000, **SHA-256 (JDK) ~1,600 MB/s, plain-Kotlin BLAKE3 ~270 MB/s**. A phone is not this
  machine: the point is that a hardware-accelerated SHA-256 (ARMv8 SHA2 instructions, used by the platform's SHA-256)
  can beat a SIMD-less BLAKE3, so it must be measured on the phones - not assumed. A native (NDK) BLAKE3 would be a
  different case. At USB speeds (100+ MB/s) a 100-200 MB/s hash on the pipeline would be the bottleneck.
* **"Tamper-proof" needs a trusted root.** A hash that travels on the same unauthenticated connection can be replaced
  together with the data. Only an authenticated channel (TLS with pinning, a pairing) makes it mean something - and
  then the channel's own record integrity already covers in-flight changes. Bao-style verified streaming is built for data
  that comes from *untrusted sources* (many peers); here there is one peer.
* **Bao needs the root before the first byte**, so the sender would have to read (and hash) the whole file once before
  sending anything: a multi-GB file would wait many seconds to start, and every file is read twice.
* **No holes to repair.** A resumed file is always a verified contiguous prefix, so a tree to prove arbitrary missing
  ranges is not needed. (The one real plus of a tree hash: a strong whole-file hash that resumes without re-reading the
  stored part, which SHA-256 cannot do because its state cannot be saved. Worth revisiting if a strong whole-file hash
  becomes useful, e.g. for deduplication by content.)
* A protocol break ("v2") that ends compatibility with 1.3.x is not needed for any of this.

Not verified: the appmattus library itself (Maven is not reachable from the sandbox used here) and anything on a phone.

## Research notes (2024-2026 papers, summarised for this app)

What was checked and what follows from it. "Verified" means checked against a source or the code in this repository.

| Idea | What was found | Done |
|---|---|---|
| **SMUFF** (NSDI 2024): custom transport for Wi-Fi Direct | Verified: real paper; abstract says up to 94.7% of the practical line rate, 22.6% more throughput than state of the art, 37% less CPU, 15% less power, on four phone models. It is a custom transport with on-device buffer management, not a TCP setting. | No: biggest possible gain, biggest cost. Measure first (see below). |
| **WDTCP** (IWQoS 2024) | Not found by search: unverified. The idea (TCP ACKs carried in link-layer ACKs) exists as HACK (USENIX ATC 2014) and needs the Wi-Fi driver/NIC. | No: needs the MAC layer, impossible for an app. |
| "Use TCP_QUICKACK to send fewer ACKs" | Backwards: QUICKACK switches the immediate-ACK mode on or off (tcp(7)); delayed ACK (one ACK per two full segments) is already the normal state. Android's API (checked on the API 33 stubs) exposes TCP_NODELAY and TCP_USER_TIMEOUT only. | No. |
| TCP_FASTOPEN | Saves one round trip when a connection starts; our connections are long-lived. Not exposed by the Android API either. | No. |
| Socket buffers = 2 x BDP | `Tuning.socketBufferSize = 0` is deliberate (see Support.kt): Linux autotunes TCP buffers, and fixing a size turns autotuning off for that socket. TCP_NODELAY is already on. | No (would likely hurt). |
| BBRv3 / BBR-n+ / per-socket congestion control | The Android API has no TCP_CONGESTION constant and `setsockoptInt` takes ints only; it would need native code and a kernel that offers the algorithm (stock Android kernels usually offer cubic/reno). | No. |
| QUIC | Agreed, not planned. | - |
| Zero-copy (`transferTo`, sendfile) | Conflicts with verified records: the CRC needs the bytes in user space. SAF sources are not `FileChannel`s anyway. At Wi-Fi speeds the copy is not the bottleneck (not measured on a phone). | No. |
| Smarter lane scheduling (qaLRTT, R-MPTCP, APFTP) | The scheduler here is pull-based: a connection takes the next chunk when it is free, so chunks follow speed by themselves, and the receiver's reorder window is bounded. Delay-aware chunk sizes would help only if head-of-line blocking really happens. | **Measuring added** (below). |
| More than 4 lanes | Agreed to stay at 4 (`Tuning.maxLanes`); no data to go higher. | - |

**The report.** Because the right next step depends on data, a striped file now reports where its bytes went: per
connection the bytes and average MB/s (kind: main link, lane, USB), the duration, and the most out-of-order data the
receiver had to hold. The session screen shows it after a big file ("Last big file, MB/s: main 18.2 · lane 1 21.0 ·
USB 64.3"). Reading it: lanes with similar speeds and a low buffer peak mean the radio is the limit; one slow lane and a
buffer peak near the window means head-of-line blocking (then scheduling work pays); every lane slow and CPU high points
to the transport (then something like SMUFF is worth its cost).

## Not done yet (ideas for the next rounds)

* A USB-only link with no Wi-Fi Direct at all: the same-network mode (1.5.0, `docs/LAN.md`) already connects over a cable
  address when Android gives one; a guided flow and tests on phones are missing.
* A phone-created local-only hotspot (app-controlled name and password, Android 8+) so that no hotspot has to be switched
  on by hand.
* USB accessory (AOA) mode for phones that cannot do tethering networks; it is usually USB 2.0 speed.
* Encryption with an authenticated key exchange (relevant mainly for same-router / hotspot discovery and the cable;
  Wi-Fi Direct is already WPA2), a transfer-speed chart, a diagnostics export.

## Tests

`StripeTest` (47): planner, wire compatibility, reorder reader, record verification, writers, lane listener.
`StripeLinkTest` (21): the whole link over real sockets, including a bit flipped on a lane / on the main connection / on
a single connection (the file stops at the damaged chunk and resumes from the verified part). `UsbNetTest` (10): cable.
Mutation checks done by hand: removing the "always let in the awaited chunk" rule fails 3 tests; switching the record
check off fails 7 (4 unit, 3 end-to-end); removing the wait for the main connection's END marker fails the link tests
intermittently (it is a race, which is why it matters).
