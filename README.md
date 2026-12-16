# WifiP2P 1.10.0

Fast file transfer between two Android phones over **Wi-Fi Direct** - no internet, no router, no mobile data.
Any file type, any number of files, any size. English and Hindi UI, light and dark theme.

Original idea: [Android file transfer without network](https://juejin.cn/post/6844903565186596872)

## What is new in 1.10.0 - your own save folder, photos without their place, diagnostics, auto-join

The file engine is untouched (speed as in 1.8.0). New, all in Settings:

* **Save folder** (`SafMedium`): receive into any folder the Android folder picker can reach (an SD card, another storage
  app). The bytes go straight into the partial file by file descriptor and the file is only renamed when it is complete,
  so there is no copy at the end. The folder is tried (a file is made and removed) before it is accepted; "Use default"
  goes back to Downloads/WifiP2P. Items remember which place they were made in, so changing the folder never strands a
  half-received file.
* **Photos without their location** (`LocationPrivacy`, off by default): the GPS bytes of a JPEG are overwritten with the
  same number of zero bytes while it is sent (and an XMP block that names a position is hidden from readers). The size does
  not change, so nothing is copied or buffered, the photo goes at full speed and resume still works. Date, orientation
  and camera stay. Photos only: a HEIC, a video, or the video inside a Motion Photo is not changed.
* **Diagnostics** (`DiagLog`): a small log of connection events, errors, lane reports, link tests, the average speed of
  each batch and any crash, on the phone only. "Share diagnostics" sends the newest part with the phone model and the
  settings, no files and no photos. This is how a slow transfer on a real phone can be understood.
* **Average speed in the summary** of a finished batch ("Sent 120 of 120 - 340 MB - 38 MB/s on average"), only for
  batches that lasted at least 1.5 s and moved at least 2 MB.
* **Messages look like a chat**: a text row shows up to four lines of the message.
* **Auto-join** (off by default): when exactly one remembered phone is waiting on the network, join it without a tap.
* Tests: `LocationPrivacyTest` (little and big endian EXIF, XMP, damaged and non-JPEG files, reading in pieces, resume),
  `LocationPrivacyLinkTest` (the photo through the real link, fast way and careful way), `DiagLogTest`, snippets.

## What is new in 1.9.0 - remembered phones, a card for what just arrived, instant "send clipboard"

Nothing in the file engine changed (1.8.0 speed is untouched); these are the layers around it.

* **Remembered phones + "nearby"** (Settings: on by default, can be forgotten): a phone you connected to with a QR code is
  remembered. Later, a phone that waits for a friend on the same network (hotspot / same Wi-Fi) sends a small UDP "I am
  here" packet (`LanBeacon`: its name, a short id, the port - nothing secret). On the other phone the remembered ones
  appear in the join list as "Nearby on this network" and one tap connects - no QR code. The remembered phone proves
  itself with a token made from a secret both phones derived from the QR code of their first visit (`TrustedAuth`, HMAC,
  valid about a minute, fresh for every attempt), checked on the host next to the QR token. If the host runs with
  encryption on, the pin of its certificate is kept from the first visit and the link is encrypted as before.
  **What it is worth:** the secret is as private as the first connection - a Wi-Fi Direct group or an encrypted link is
  private; a plain same-network link can be recorded by somebody on that network. Switch encryption on when the network
  is not yours.
* **"Just received" card**: when a file arrives, a card with its picture shows for a few seconds - the picture assembles
  itself from big blocks to sharp (`PixelRevealView`), the phone gives a short tap (`Haptics`, no permission), and a folder
  arriving fast is one card that counts the rest ("and 12 more"). Tap it to open the file.
* **Send clipboard, instantly**: a Quick Settings tile (lit while connected), a long-press shortcut on the app icon, and
  text / links shared from other apps through the Share sheet (they wait for the connection and go as soon as it is
  there). Android only lets an app read the clipboard while it has the focus, so the tile opens an invisible activity
  (`ClipboardSendActivity`) for an instant.
* Tests: `TrustedPhonesTest` (the secret, the proof, clock tolerance, the book on disk, UDP beacon on real sockets),
  `TrustedLinkTest` (a remembered phone joins a strict host without the QR token; strangers and wrong secrets are refused).
* Android 6 safe: two Java 8 library calls that need Android 7 were replaced.

## What is new in 1.8.0 - speed for folders of photos and many files

Big files were already limited only by the radio (one pipeline, per-chunk CRC, up to 8 lanes). What was slow is what
happens **per file**: a question and an answer before the bytes, another round trip after them, and bookkeeping on the
phone. On a Wi-Fi with a 4 ms round trip, 1000 photos of 200 KB moved at **20 MB/s** while the same link carries a big
file at 40-60 MB/s. Measured on one machine with a latency proxy (`SpeedBenchmark`, `DelayProxy`):

| 4 ms round trip | 1.7.0 | 1.8.0 |
|---|---|---|
| 1000 x 200 KB | 20 MB/s (9.8 ms per file) | **150 MB/s** (1.3 ms per file) |
| 300 x 2 MB | 152 MB/s | **398 MB/s** |
| 40 x 20 KB at 20 ms | 1.69 s | **0.06 s** |

(The absolute numbers are this machine's, not a phone's; the ratio is the point: a file no longer waits for the network.)

* **Fast files** (`Protocol.CAP_FAST_FILES`, files up to 8 MB that would not use lanes): the sender announces a file and
  sends it at once, and does not wait for START or ACK before the next one (at most 64 unconfirmed; the answers are
  settled as they arrive). The receiver still answers START (it may already have the file, refuse it, or hold a part of
  it - it swallows or skips the bytes it does not need) and ACK, and publishes the finished file in the background while
  the next one is already arriving. Used only when BOTH phones say so in HELLO; otherwise nothing changes. A cut link
  marks the unconfirmed files "interrupted" (never a false "done") and they go through on the next link.
* **Bookkeeping that grew with the batch**: the "already saved" registry is appended to (it rewrote up to 5000 entries
  for every file), the history is appended to (it re-read 500 entries for every file) and the outgoing ledger writes
  removals in one go (it rewrote itself for every finished file). All three were quadratic work for a folder.
* **Picking files**: the details of the picked files (name, size, fingerprint) are read four at a time, in order, instead
  of one after the other, so the first byte leaves sooner.
* **Priority** of the threads that move the bytes is raised (`ThreadTuning`), so Android does not leave them on a little
  core while the screen is dim.
* Unchanged: how big files move (pipeline, lanes, resume, per-chunk CRC; `ChunkPipe` and `Stripe` got one line each for the
  thread priority) and `key.jks`.
* Tests: `FastFilesTest` (both directions, windows, mixed batches, already-saved files, refused batches, resume prefix,
  a flipped bit, unreadable and short sources, a broken store, a cut link, an old receiver and an old sender, and the
  speed with a round trip), `CompletedLogTest`, `BookkeepingCostTest`. `SpeedBenchmark` is a manual benchmark
  (it does not end in "Test" so the normal run skips it).

## What is new in 1.7.0 - send text, and optional encryption for hotspot / same-Wi-Fi

The file engine and the default behaviour are unchanged: Wi-Fi Direct, USB and plain same-network links work exactly as
in 1.6.0 (same speed, no questions asked). Both new features are additions.

* **Send text / link / clipboard**: a new button next to "Send files". Type or paste, press Send. The text travels as a
  tiny file through the normal engine; the other phone puts it on its clipboard by itself (switch off in Settings) and
  shows its first line in the list - tap the row to copy it again. No question on either side. Only while connected.
* **Encrypted same-network mode** (Settings, off by default): TLS 1.3 (1.2 on older phones) on every connection of a
  hotspot / same-Wi-Fi / cable link, including the extra lanes of big files. The host's QR code carries a pin of its
  certificate, so a stranger on the network cannot stand in the middle; the guest is already proven by the code's secret
  token. Nobody is asked anything. A Wi-Fi Direct group is already encrypted (WPA2), so it is never wrapped again.
  The key lives in the Android Keystore. A 🔒 line shows on the session screen. Both phones need 1.7.0; a phone that
  scans an encrypted code but cannot make a key says so instead of connecting in the clear.
* Tests: SecureLinkTest (encrypted two-way transfer, striped lanes in both directions, "the wire really is encrypted",
  a wrong certificate is refused, a stranger cannot poison the learned certificate), TextShareTest, LanCodePinTest.

## What is new in 1.6.0 - a card that shows the speed, and safer names

Nothing in the transfer engine changed (`ChunkPipe`, `Stripe`, `Lanes`, `DuplexLink`, `Records`, the sender and the
receiver are byte-for-byte the same as 1.5.1), the wire protocol is unchanged, and `key.jks` is untouched. 1.6.0 talks to
1.5.1 and the other way round. A connected phone still sends and receives with no question asked.

* **Liquid progress bar** (`LiquidProgressView`): the transfer card fills like a liquid in the colour of the direction
  (violet = sending, green = receiving), with a soft wave at the front and a sheen. It draws only while it is visible and
  not finished, stops when animations are switched off in the system settings, and lives on the UI thread only.
* **Live speed graph** (`SpeedSparklineView` + `SpeedTrend`): the last ~12 seconds of the speed as a smooth filled line
  under the bar, with **peak and average** below it. A drop (a lane lost, a pause) is visible at a glance. The card is
  tinted in the colour of its direction.
* **Safer received names**: direction controls (U+202E and friends), zero-width and other invisible characters, and
  broken surrogates are removed or replaced, so `invoice<RLO>fdp.exe` can no longer be drawn as `invoiceexe.pdf`. Hindi
  joiners (ZWJ / ZWNJ) and emoji are kept.
* **Marked, never blocked**: a received file that can run something (APK, exe, scripts) gets an amber note in the list, and
  `invoice.pdf.exe` is called out as "looks like a document, but it is a program". No prompt, no refusal.
* Tests: 14 new JVM tests (`NameSafetyTest`).

## What is new in 1.5.1 - the cable is seen, and the slow hotspot is explained

* **Why a hotspot gave 8 MB/s while Wi-Fi Direct gave 37 MB/s.** The transfer engine is the same in both modes, and
  nothing in it is specific to Wi-Fi Direct (checked: socket options, Wi-Fi lock, buffers; the ExplorerPro server
  uses plain 64 KB writes and no tricks). What differs is the radio: the app asks Wi-Fi Direct for 5 GHz, while a phone
  hotspot is on **2.4 GHz** unless it was changed, and 2.4 GHz tops out near 10 MB/s in practice. 8 MB/s is exactly
  that. A 40 MB/s result for another app means a 5 GHz network was used. The app now **shows it**: on the phone that
  joined a hotspot or router the session screen says "Wi-Fi 2.4 GHz, link 72 Mbps, about 4 MB/s at best" and, on 2.4
  GHz, how to fix it (hotspot settings -> 5 GHz band, or use the Wi-Fi Direct code).
* **Test link speed** (new button once connected): sends 32 MB of throw-away data over one connection and shows MB/s, with
  no disk and no checksum. If a real file is much slower than this, the app is the limit; if it is the same, the network
  is. Works only between two 1.5.1 phones (an older phone is never sent the test).
* **USB cable: the app now notices it, and says what to do.** Before, a hint appeared only after a connection existed and
  only from the charging state. Now the home screen and the session screen show, as soon as a cable is plugged in, one
  of: cable found (switch on USB tethering on ONE phone, tap for the settings) / another phone is attached to this phone
  (switch tethering on THAT phone) / tethering is on, waiting for an address / the USB network is ready. It uses the
  system's USB state, the devices attached to this phone, and the network interfaces, so it does not depend on one signal.
* **USB cable: show QR** (new button): like the hotspot code but it offers the cable address only, so the other phone cannot
  pick Wi-Fi by mistake. Scan it with **Join -> Scan QR**.
* USB networks are recognised by being "not Wi-Fi, not mobile data, not a tunnel" instead of by a short list of names
  (makers name them differently); a name that is not a known USB name counts only while something is plugged in, so a
  phone whose mobile data interface looks like Ethernet is not taken for a cable.

## What is new in 1.5.0 - hotspot / same Wi-Fi mode, and a report of where the speed goes

* **Connect over a network both phones are already on.** New button on the home screen: *Hotspot or same Wi-Fi: show QR*.
  Use it when one phone has its hotspot on and the other joined it, when both are on the same Wi-Fi, or when they are
  joined by a USB cable with tethering. No Wi-Fi Direct group is created (that could even drop the hotspot connection).
  The other phone uses the normal **Join -> Scan QR**: it recognises both kinds of code. After connecting it is the same
  link as always: both phones send and receive, turbo, verified records, resume.
* **The QR carries all addresses of the host** (its hotspot, its Wi-Fi, a cable) and a one-time token. The scanning phone
  connects to the one that lies in a network it is on as well, and sends its traffic through that network (Android would
  otherwise prefer mobile data when a hotspot has no internet).
* **A network anybody can join needs a strict door.** On Wi-Fi Direct the invitation vouches for the guest; on a hotspot
  or router nobody does. So a phone that hosts this way refuses every guest without the exact 16-character token, shows
  no warning for strangers, and the code is new for every session (`docs/LAN.md`).
* **Where does the speed go?** After a big file that used several connections, the session screen shows how fast each
  connection was ("main 18.2 · lane 1 21.0 · USB 64.3", MB/s). Use it on your two phones before tuning anything.
* Research notes (SMUFF, ACK reduction, BBR, zero-copy, lane scheduling) are in `docs/TURBO.md`: what was checked, what
  applies to this app and what does not.

## What is new in 1.4.1 - a damaged chunk no longer costs the whole file

* **Big files travel as verified records.** Every chunk (up to 512 KB) carries its own CRC-32, checked the moment it
  arrives, on the thread of the connection it came on (so the checking is spread over the lanes).
* **Fail fast, keep what is good.** Before 1.4.1 a flipped bit was found only at the very end, and the whole file was
  thrown away. Now the transfer stops at the damaged chunk, everything verified before it is kept, and the file
  **resumes from there** by itself (it is an interruption, like a dropped link). A lane that delivered damaged data is
  left out for two minutes. A 4 GB file with one bad chunk costs one chunk, not 4 GB.
* **Also with one connection.** Turbo on, but no extra lane (turbo with one connection, or lanes switched off for a
  while): the file still travels as verified records over the main connection.
* The whole-file CRC-32 at the end stays as the final check of what was actually written to disk.
* **Wire:** records have a 16-byte header (offset, length, CRC-32). 1.4.1 says so in its HELLO (`CAP_VERIFIED`) and uses
  lanes only with phones that say the same: a 1.4.0 preview build or a 1.3.x build gets one plain connection (checked
  between the real builds, in separate processes).
* **Why not BLAKE3 / a Merkle tree?** Looked at carefully, measured, and left out for now: see
  [`docs/TURBO.md`](docs/TURBO.md#why-not-blake3-merkle-tree--bao-verified-streaming) and `tools/hashbench`.

## What is new in 1.4.0 - Turbo: several connections at once, and the USB cable

* **Big files use several connections at once** ("lanes"). One TCP connection often leaves part of a Wi-Fi Direct
  link unused. A file of 16 MB or more (or the rest of it, when it resumes) is now spread over the main connection
  and up to three extra ones: the sender reads the file in order, each connection takes the next chunk whenever it
  is free, and the receiver puts the chunks back in order. A fast connection simply takes more chunks than a slow one.
  Checksum, resume, storage and the "only whole files appear" rule work exactly as before.
* **A USB cable makes it faster still.** When the two phones are joined by a cable and **USB tethering** is on (on
  either phone), the cable is one more network. Big files then send about half of their lanes over the cable. The
  app cannot switch tethering on by itself: while a cable is plugged in, the session screen shows a hint, and a tap
  opens the system tethering screen. Nothing is needed on the screen otherwise: it all happens when a big file starts.
* **Still no questions.** Once the phones are connected, either side can send anything, as before. A lane joins
  only with a one-time token that was sent over the already connected link, so a stranger on the same network cannot
  inject data, and the sender only ever dials local-network addresses.
* **Compatible with 1.3.x.** The protocol version is unchanged; the new fields sit at the end of existing frames,
  which old builds ignore. A 1.4 phone talking to a 1.3 phone simply stays on one connection (tested between the two
  real builds, in both directions). *Settings -> Turbo* switches it off.
* Details, the wire format and the limits of the USB part: [`docs/TURBO.md`](docs/TURBO.md).

## What is new in 1.3.2 - clean list edges, simpler home screen

* **No more washed-out band at the top and bottom of the session list.** 1.3.1 had a fading edge on the list; on a
  dark theme it drew a half-transparent band over the first and last rows (text looked cut or dim). It is removed,
  the list also has no overscroll glow, and `LayoutSafetyTest.listsHaveNoFadingEdge` forbids fading edges.
* Home screen: the version chip is gone (the version is shown in Settings), and **Search for phones instead** is a
  full-width outlined button instead of a plain text link.

## What is new in 1.3.1 - no more cut-off text, no more overlapping blocks

* **The session screen is one scroller.** Before, the status card, the banner, the tabs, the unfinished-files card,
  the hint card, both progress cards and the summary were stacked *above* the list, and the list got whatever height
  was left - with a large font or a small screen it was squeezed to nothing and blocks overlapped. Now all of that
  except the live progress cards is the **header of the list** (`llHeader`, put in front of the rows with a
  `ConcatAdapter` + `StaticViewAdapter`), so it scrolls together with the files. The progress cards (speed, stop) stay in
  view just above the bottom bar. On the connection tab the bottom bar is hidden, so the QR code has the whole screen.
* **Buttons grow instead of cutting their text**: all 18 buttons with a fixed `layout_height` are now `wrap_content` with
  a `minHeight` (this is why "Send a folder" / "Browse files" were cut off), single-line texts get an ellipsis, and
  the picker's two buttons are shorter ("Send folder", "All files").
* **`LayoutSafetyTest`** keeps it that way: it fails the build if a text view has a fixed height, a container with text
  has a fixed height, a single-line text has no ellipsis, or the session screen stacks blocks above its list again.
* Home screen: title **"Maximum speed file transfer"** with a one-line subtitle ("Over Wi-Fi Direct. No internet needed.").

## What is new in 1.3.0 - files stay, and every file knows its phone

**Files do not depend on the connection any more.** The session screen no longer flips back to the QR / search
screen when a connection ends:

* Picking files, the picker, the list and the *Add files* button work **without a connection**. Files picked
  while no phone is connected wait in the list ("Waiting") and are sent when a phone connects. Only the transfer
  itself needs the connection.
* While no phone is connected a two-tab switch (*Connection* | *Files (n)*) appears. A connecting phone opens the
  Files tab by itself; when the connection ends the screen **stays on the files**, with a hint card and a
  *Connect* button.

**A file belongs to a phone.** Before, every interrupted or failed file of the ledger was sent again to
whichever phone connected next - so the leftovers for friend A reached friend B. Now:

* Every phone sends a random per-installation id in its HELLO (`Hello.deviceId`, the last, optional field of the
  frame, so 1.1.0 / 1.2.0 phones still connect; they are told apart by name then). Two phones with the same name
  are two phones. `Settings.deviceId` makes the id once.
* Each ledger entry stores its owner (`OutgoingEntry.peerKey` / `peerName`; old lines without it still load).
  `Outbox.autoSend` (pure, unit-tested) decides what a connecting phone gets by itself: files waiting for any phone
  (picked offline), and that phone's own interrupted / queued files. Files of **another** phone stay in the
  *Unfinished* list, labelled "For <phone>", with a *Send to this phone* button; a snackbar tells the user that they
  were not sent. A tap sends them on purpose and makes them belong to the connected phone.

**Design: violet = send, green = receive.** The transfer list has a coloured strip (patti) on the left of each row,
a tinted card, an arrow badge on the file icon (up = send, down = receive) and status text in the same colour;
the progress cards, the Send button, the picker's selection and two summary pills (*Send n* / *Receive n*) use the
same colours, in light and dark mode (contrast checked).

## What is new in 1.2.0 - "What do you want to send?"

The **Send files** button of the session screen now opens a picker (`PickerActivity`) instead of the bare system
file dialog:

* **Tabs**: *Recent*, *Photos*, *Videos*, *Music*, *Documents*, *Apps*, *APK files*, *ZIP and archives*. Photos and
  videos are a thumbnail grid, everything else is a list with a coloured file-type icon. Each tab has section headers
  (Today / Yesterday / This week ...), a name search, and *Select all*. The selection is kept while the user changes
  tabs, so photos, a PDF and an APK can go in one batch. The bottom bar shows how many items and how many MB.
* **Send a folder**: the system folder picker; the whole tree is listed (`FolderWalker`) and sent. The receiver
  **recreates the folders** under `Downloads/WifiP2P/<folder name>/...`. Hidden entries (names starting with a dot)
  are skipped; empty folders are not sent (the protocol carries files only); the limit is 20,000 files per folder.
* **Apps**: the installed apps with a launcher icon. Selecting one sends its APK
  (`AppName_1.2.3.apk`); an app bundle (split APKs) goes into a folder named after the app. The APK is looked up
  through the PackageManager (`wifip2p-apk://<package>/<index>`), so an address can never point at an arbitrary file.
* **Browse files**: the old system file browser, for anything the tabs do not show.
* The transfer list shows a coloured icon per file type, a thumbnail for received photos and videos, and the folder
  of a file on the info line.

How folders travel: the file name in the `FILE` frame may now be a relative path (`Trip/day1/a.jpg`). The protocol
version is unchanged (still 2). A phone with 1.1.0 receives such a file as a plain `a.jpg` (the old name filter
keeps only the last part), so 1.1.0 and 1.2.0 still work together - but only 1.2.0 rebuilds the folders. On the
receiver `FileNames.sanitizePath` cleans every part, drops `.` and `..`, and limits depth (12) and length, so a
path can never leave `Downloads/WifiP2P`.

Other changes: `OutgoingLedger.putAll` (one write for thousands of files), resumed files keep their folder path,
the transfer list keeps up to 5,000 rows, new dependency **Glide** (thumbnails), new manifest entries
(`<queries>` for the app list, `READ_MEDIA_*` as a fallback when "All files access" was switched off).

## How it differs from the original demo

| Original demo | WifiP2P |
|---|---|
| Only images could be sent, one file at a time | Any file type, many files, and the Android **Share** sheet ("Send with WifiP2P") |
| Only the receiver could be the group owner; the sender had to search and invite | **QR code**: the host shows a code, the other phone scans it and joins at once - no search, no invitation dialog |
| Sending and receiving were two separate modes | **Both phones send and receive** at the same time (two independent connections per link) |
| File copied to the cache with a 1 KB buffer, then sent | Streamed straight from the source: no temp copy, 512 KB chunks |
| Disk and network worked strictly one after the other | **Pipelined I/O**: while the network sends chunk N the disk already reads N+1..N+6 (and the reverse when receiving) |
| A log line for every chunk | Progress is throttled to 10 updates per second; live speed and ETA per direction |
| Wi-Fi Direct group on the default band (usually 2.4 GHz) | Host requests a **5 GHz group** on Android 10+, with a compatibility switch for old phones |
| Phone could throttle the radio / CPU after the screen turned off | Foreground service + CPU wake lock + Wi-Fi lock, notification with a Stop button |
| Receiver had to press buttons for every file, 15 s accept timeout | Fully automatic; each channel heals itself after cancel, error or reconnect |
| `ObjectInputStream.readObject()` on network data, no size, no integrity check | Hand-written binary protocol: bounded lengths, file size announced up-front, **CRC-32 per file**, storage check before the batch starts |
| Received files hidden in the app cache | Saved to **Downloads/WifiP2P** (MediaStore on Android 10+), tap to open; partial files are always deleted |
| Path traversal possible through the received file name | File names are sanitised, duplicates get "(1)", "(2)"... |
| `serverSocket.reuseAddress` set after `bind()` (no effect) | Set before bind, plus bind retry |

## Look and feel

Version 1.1.0 redesigns the whole UI again (still without touching the transfer engine, Wi-Fi Direct controller or
protocol). The idea is "a beam between two phones": deep blue to bright azure, white cards, and one moving element.

* **Colour system** (`values/colors.xml`, `values-night/colors.xml`): beam blue as the brand colour, a cool cloud-white
  page, a header gradient (ink blue -> azure) and amber for "needs your action". Blue always means *sending*, mint
  always means *receiving*. Every Material 3 colour role is set, in light and in dark mode.
* **Typography**: Poppins (Regular / Medium / SemiBold). It has Latin and Devanagari glyphs, so English, Hindi and
  Hinglish look the same. The font is under the SIL Open Font License (`FONT-LICENSE-Poppins-OFL.txt`).
* **Home**: a full-bleed gradient header that reaches behind the status bar, with signal rings that pulse around a phone
  (the only continuous motion; it stops when the screen is not in front and when animations are switched off), two large
  tiles (*Show QR code* gradient / *Scan QR code* white) that say who shows and who scans, a ready-check card, History and tips.
* **Quick setup** (`SetupActivity`): three cards - nearby devices, **storage access**, notifications - each with a
  plain-language reason, an *Allowed / Required / Optional* label, a progress bar in the header and one Continue button
  that unlocks when the required steps are done. It closes by itself as soon as everything required is allowed.
* **Session**: status card, the QR code on a pure white plate inside a gradient ticket (every camera can read it, also in
  dark mode), progress cards with the **speed shown big** (blue = sending, mint = receiving), rounded file rows and
  Disconnect / Send files in a bar at the bottom, in thumb reach.
* **History**: a segmented control that always shows the selected tab; every row is a card with Resume / Clean / Open.
* **Scanner**: dark navy mask with a clear window and cyan corner brackets.
* **Settings**: grouped cards, storage access first; the 5 GHz option is a switch.
* **Launcher icon**: adaptive icon (gradient, signal rings, two-way arrows) with a monochrome layer for themed icons.

## Search (Wi-Fi Direct invitation)

*Search phones* does not use the QR code. The joining phone asks Wi-Fi Direct to connect to the host's device, and the
host has to accept the system dialog **"Invitation to connect"**. Because this goes through the phones' own Wi-Fi Direct
stack, some phones refuse it more often than the QR join (which connects straight to the network).

What the app does to make it as reliable as it can be:

* the joining phone removes any old group of its own before it asks,
* a request that Wi-Fi Direct refuses at once is repeated up to 3 times, each time after a fresh search and with a
  different hint where to look for the host's group (any band, only 5 GHz, only 2.4 GHz),

If it still fails on a pair of phones, the QR code always works.

## Connection reliability, resume and history

* **Heartbeats**: an idle or busy phone sends a small heartbeat every 3 s. Silence for 20 s means the other phone is gone,
  and the connection is closed instead of waiting minutes for the network stack.
* **Stable host**: the host keeps its listening socket while Android reports short "no group" moments; the Wi-Fi Direct
  group is rebuilt only when it stays gone. A rejoin never tears down a link that is already running.
* **Android 9 and older**: they cannot join from a QR code; the app searches for the phone named in the code and connects.
* **Automatic reconnect**: both channels reconnect with exponential backoff and jitter (0.4 s up to 4 s). After a QR join
  the app joins the same network again by itself; after a search it looks for the same device again.
* **Resume**: a file that stops early (a call, a Wi-Fi drop, a full disk) keeps its stored bytes on the receiving phone.
  When the phones meet again the sender continues from that byte. Each file is checked end to end with CRC-32 (the stored
  part is verified by CRC combination, so nothing is read twice).
* **Automatic continuation**: a file that was interrupted by a broken link continues by itself once the link is back.
  Files that failed for another reason (storage full, refused) wait for a manual *Resume* in the History screen.
* **Clean**: unfinished files can be removed on either phone with *Clean*.
* **Expiry**: unfinished transfers that were not touched for five days are removed when the app is opened.
  Nothing is cleaned up in the background.
* **History**: every finished file, sent or received, with state, time and size (last 500 entries).

Storage: every received file is written once, straight into **Downloads/WifiP2P** (MediaStore on Android 10 and newer, the Downloads folder on Android 9 and older). An unfinished file is a hidden pending entry there; when it is complete it gets its name and becomes visible. Nothing is copied, so a received file takes its size once. A file that arrives again is recognised and not saved twice.

Both phones must run the same version of the app (it is shown on the home screen). The protocol (`FILE_START` carries the resume offset and the stored part's CRC, `HEARTBEAT` frames) is not compatible with the first prototype's.

## Speed and duplicates

* **Storage access is compulsory** (since 1.1.0): received files are written straight into `Downloads/WifiP2P`. On
  Android 11 and newer this needs *All files access*, on Android 9-10 the normal storage permission. Without it Android
  would route every byte through MediaStore, which is much slower on many phones - and users would not know why the speed
  is low. So the app asks for it in the quick setup, explains why, and keeps *Show QR code*, *Scan QR code* and *Search
  phones* locked until it is allowed (also when files arrive through the Share sheet). The MediaStore path stays in the code
  only as a safety net for files that were started before the permission was switched off.
* **Duplicates**: a picked file gets an identity from its name, size and the bytes at both ends. The same file is
  recognised when it is sent again, and it is not sent or saved twice. Delete the file from Downloads to send it again.

## Wi-Fi band, language and settings

* **Band**: the host builds its group on 5 GHz when this phone and the setting allow it. The QR code says which band
  the group is on (5 GHz, 2.4 GHz, or automatic on Android 9 and older, where the app cannot choose). A phone without
  5 GHz refuses a 5 GHz code before it tries to join, and says so.
* **Fallbacks are never silent**: if 5 GHz fails, the host builds a 2.4 GHz group and says so on its screen. The
  *Low band QR (2.4 GHz)* button on the host screen does the same on purpose.
* **New QR, new token**: every group that is ready gets a new token, which is in the QR code and in the connection
  handshake. A phone that scanned an older code is refused.
* **Language**: English is the default. Settings offers English, Hindi and Hinglish (Hindi in Latin letters).

## Wi-Fi info

Settings has a *Wi-Fi info* button. It shows this phone's Wi-Fi network, band and channel, signal, link speed, Wi-Fi
standard, IP address, and whether 5 GHz and Wi-Fi Direct are supported. Android hides the network name unless the app
has the Location permission; the app does not ask for it, so the name is shown as hidden. Values Android does not give
are left out.

## Build

* **Android Studio**: open this folder, *Build > Build Bundle(s) / APK(s) > Build APK(s)*.
* **Command line**: `./gradlew assembleRelease` (signed with `key.jks`, output in `app/build/outputs/apk/release/`)
  or `./gradlew assembleDebug`.
* **Without Android Studio**: push the folder to GitHub, run the *Build APK* workflow (`.github/workflows/build-apk.yml`)
  and download the **WifiP2P** artifact from the run page: it is a zip with **WifiP2P.apk** inside.
  (A local `assembleRelease` still names the file `app-release.apk`; only the workflow renames it.)

Toolchain: AGP 9.0.0, Gradle 9.3.1, Kotlin 2.3.10, minSdk 23, compile/targetSdk 36. Version 1.3.2 (`versionCode` 6) removes the washed-out list edges and simplifies the home screen; 1.3.1 fixes cut-off text and overlapping blocks; 1.3.0 keeps files while disconnected and binds files to phones; 1.2.0 added the send picker
and folder sending; 1.1.0 was the redesign with compulsory storage access; 1.0.0 was the first release. Both can talk to each other (the wire protocol is unchanged). The package (`applicationId` and code namespace) is **`wifip2p.ui.app`**. Earlier test builds used
a different package, so they are a separate app: uninstall them, they are not updated by this one.
`key.jks` is the sample key of the original project - use your own keystore for a real release.

## How to use

1. **Phone A**: Home > *Show QR code*. The phone creates a fast Wi-Fi Direct network and shows the code.
2. **Phone B**: Home > *Scan QR code*, point the camera at phone A's code. Android asks once to join the network - confirm.
   The phones are connected. (Fallback without a camera: *Search phones* and tap the other phone, accept the invitation.)
3. On **either** phone: *Send files* (any number, any type). Or share files from Gallery / Files with
   *Send with WifiP2P* - they wait on the home screen and are sent as soon as the phones are connected.
4. Both phones see both directions live. Received files are in **Downloads/WifiP2P**. The app lists unfinished files and finished transfers in History.

Tips for maximum speed: stay within a few metres, keep both screens on, and use phones with Android 10+ on both sides
(5 GHz). If an old phone cannot connect to a 5 GHz group, switch the receiver to *compatibility mode* on its screen.
Real-world speed is set by the Wi-Fi Direct radio link, not by the app. In loopback tests on a PC the engine reached
about 1 GB/s (memory to memory) and several hundred MB/s (disk to disk) including CRC verification - far above what
Wi-Fi Direct delivers - so on a phone the radio, not the transfer engine, is the bottleneck. Actual phone speeds were
not measured here.

## Structure

```
transfer/   pure Kotlin engine (no Android classes): protocol, sender, receiver, pipelined copy, link runner,
            lanes (Lanes.kt: listener, planner, dialer interfaces) and striping (Stripe.kt: parallel writers, in-order reader)
usb/        the cable: finds the USB network (UsbNet, pure), binds lanes to it on Android (AndroidLaneDialer), cable hint
p2p/        Wi-Fi Direct controller (5 GHz group, discovery, connect, cleanup)
hub/        process-wide session state (StateFlow) - survives rotation, owns P2P + link
service/    foreground service: notification, wake lock, Wi-Fi lock
storage/    content-Uri file sources, Downloads sink (MediaStore / legacy), file opener
ui/         home, quick setup (permissions), one session screen for both roles, QR scanner (CameraX), adapters
res/        colours (light + dark), Poppins fonts, themes, type scale, widget styles, layouts
qr/         QR encoder/decoder on top of ZXing (pure JVM, unit-tested)
util/       permissions (nearby devices, storage access) and the setup flow, system checks, settings
```

### Link and wire protocol (v2)

A link consists of **two TCP connections**: one carries the files this phone sends, the other the files it receives.
The guest opens both and states the direction of each in its HELLO; the host answers with the complementary role.

Control messages are `[type:1][length:4][payload]` frames (big-endian, payload <= 64 KB).
File data is **not** framed: after a `FILE` frame the sender writes exactly `size` raw bytes, then `FILE_END` (CRC-32).

```
HELLO (guest role, name) -> HELLO (host role, name)
sending channel:  BATCH(count,total) -> BATCH_REPLY -> { FILE, raw bytes, FILE_END -> FILE_ACK }* -> BATCH_END
```

The receiver enforces the announced batch (count and total size), so a peer cannot bypass the storage check.
A second phone cannot take over a link while the first one is connected (connections from another address are refused).

### QR code payload

```
wifip2p://c?v=1&s=<Wi-Fi Direct network name>&p=<passphrase>&a=<host IP>&o=<port>&n=<phone name>
```

Only private (local-network) addresses are accepted, so a scanned code can never steer the app to the internet.

## Tests

`app/src/test` contains 284 JVM tests (`./gradlew test`) that run the real engine over TCP sockets on localhost:
bit-exact transfer in both directions and simultaneously, cancel in one direction while the other keeps running,
corruption detection (a flipped bit is caught and only that file fails), automatic reconnect, partial-file cleanup,
refused batches (no storage), unreadable files, stalled receiver watchdog, a second phone being refused,
hostile peers (protocol violations, path traversal), 300 small files. Lanes have their own tests: the in-order reader
(unequal and out-of-order records, a full window never deadlocks, every malformed record is refused), the parallel
writers (a fast lane takes more chunks, a broken lane is reported), the lane listener (wrong or spent tokens are
refused), and the whole link with lanes (both directions, resume after a cut, a flipped bit on a lane, a lane that
breaks, a phone without lanes, a cable that cannot be reached). The QR payload is tested end to end with the real
ZXing library (rotation, low resolution, camera row padding) and with hostile input.

## Known limits

* **Turbo is untested on real phones in this repository's history.** The engine is tested over localhost sockets (and
  between the real 1.3.2 and 1.4.0 builds in separate processes). How much faster a pair of phones gets depends on the
  phones: measure it, and switch Turbo off in Settings if a pair behaves worse.
* **The USB lane needs a network on the cable.** USB tethering must be on, and the phone that gets its address from the
  cable (the USB *host*) must treat USB Ethernet as a network, which newer Android versions do and older ones often do
  not. Without that, the cable is simply not used and everything stays on Wi-Fi. See `docs/TURBO.md`.
* Wi-Fi Direct behaviour differs between phone makers; the 5 GHz request falls back to the default group automatically.
* The progress notification needs the notification permission on Android 13+ (the transfer works without it).
* *All files access* (`MANAGE_EXTERNAL_STORAGE`) is a restricted permission on Google Play: it is only allowed for
  approved use cases (declaration form). For an APK that is installed directly (GitHub, file sharing) there is no such limit.
* Android 15+ limits data-sync foreground services to about 6 hours per session.
* Folder sending needs the system folder picker: Android 11+ does not let apps pick a storage root, `Download` itself
  or `Android/data`; pick a folder inside them instead.
* Split-APK apps are sent as several APK files in a folder: the other phone needs a split installer to install them.
* The picker reads the MediaStore index: a file that Android has not indexed yet (just copied, no media scan) can be
  missing in the tabs - use *Browse files* for it.
