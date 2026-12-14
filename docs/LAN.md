# Hotspot / same Wi-Fi mode (1.5.0)

## What it is

Wi-Fi Direct needs one phone to create a group. Often the phones are on a network already: one of them runs its hotspot,
or both are on the same Wi-Fi, or a USB cable with tethering joins them. This mode connects over that network.

1. Phone A: **Hotspot or same Wi-Fi: show QR**. It listens on the app's port and shows a QR code.
2. Phone B: **Join -> Scan QR** (the same button as always).
3. Connected. Same link as in Wi-Fi Direct: both directions, turbo (lanes), verified records, resume.

```
wifip2p://l?v=1&a=192.168.43.1,192.168.42.129&o=8765&n=Pixel&x=<16-char token>
```

* `a`: up to three addresses of the host, best first: its own hotspot, its Wi-Fi, a cable. Only local-network addresses
  are valid (10/8, 172.16/12, 192.168/16): a code can never steer the app to a host on the internet.
* The scanning phone picks the first address that lies in a network it is on as well (using the prefix length it
  gets from Android), connects to it, and binds this app's traffic to that network: Android may prefer mobile data when
  a hotspot has no internet, and a connection to 192.168.x.x would then never leave the phone.
* If no address matches, the phone says it is not on the same network.

## Security

* On Wi-Fi Direct the invitation (or the group password) keeps strangers out. On a hotspot or router **anybody on the
  network can reach the port**, so the token is the only door: 16 characters of a 31-letter alphabet (about 79 bits),
  new for every session, compared in constant time.
* A host in this mode is **strict**: a guest without the exact token is dropped, an *empty* token is not accepted (it is
  accepted in Wi-Fi Direct, where the invitation already vouched for the guest), and a stranger causes no message on the
  screen (it could otherwise be filled with warnings by anybody on the network).
* The token is set before the host starts listening (no gap), and the code is refused by the scanner when its token is
  missing or weak.
* Data is not encrypted by the app (same as before). On a hotspot with WPA2 the Wi-Fi encrypts it; on an open or shared
  network it does not. If that matters, use a phone hotspot with a password, or Wi-Fi Direct.

## What it does by itself

* While the code is shown, the host looks every 3 seconds at its addresses: a hotspot switched on later, or a changed
  address, produces a new code without leaving the screen. With no network at all it says what to do and waits.
* Wi-Fi Direct events are ignored in this mode (a group forming in the background must not start a second link).

## Speed: why a hotspot can be slower than Wi-Fi Direct

Both modes use the same engine. The difference is the radio. The app asks Wi-Fi Direct for a 5 GHz group; a phone hotspot is
on 2.4 GHz unless its settings say otherwise (some phones call it "extend compatibility" / "AP band"). In practice:

| link | typical file-transfer speed |
|---|---|
| 2.4 GHz (hotspot default) | 6-10 MB/s |
| 5 GHz | 25-40 MB/s |

The phone that joined the hotspot shows the band, link rate and a rough ceiling on the session screen, and **Test link
speed** measures the link without disk or checksum. To compare with another app, run both on the SAME network back to back.
If the link test says 35 MB/s and a real file says 8, report both numbers: that would point at the app.

## USB cable: what the screens say

| state | meaning | what to do |
|---|---|---|
| cable found | plugged in, no network yet | switch on USB tethering on ONE phone |
| another phone is attached | this phone is the USB host | switch tethering on THAT phone |
| tethering is on | this phone offers the network, no address seen yet | wait; the other phone needs USB Ethernet (Android 15) |
| USB network ready | an interface with an address exists | **USB cable: show QR** on one phone, **Join -> Scan QR** on the other |

Phone-to-phone over USB needs one phone as USB device with tethering on, the other as USB host that accepts a USB Ethernet
interface. If both are older than Android 15 the host phone often never gets an address, and then there is no USB network at
all: that is a limit of the phone, not of the app. (A byte stream over USB accessory mode would not need the network, but it
is usually only USB 2.0 speed; not done.)

## Limits

* **Both phones must be able to see each other.** Many routers and public/guest Wi-Fi networks isolate clients ("AP
  isolation"). Then the connection fails; the message says so and suggests a phone hotspot or the Wi-Fi Direct code.
  A phone's own hotspot does not isolate.
* The app cannot switch a hotspot on for you (that needs system privileges). A phone-created "local-only hotspot"
  (app-controlled name and password) is possible on Android 8+ and would remove that step: not done yet.
* A scanned code is valid for the session that showed it. After the host leaves the screen, scan again.
* **Not tested on real phones.** The code format, address choice, strict token and the link over real sockets are
  tested (`LanCodeTest`, `LanNetTest`, `LanLinkTest`); how Android reports the hotspot interface, and the network binding,
  differ between versions and makers and need your phones. The Android screens could not be compiled where this was
  written.
* The USB cable counts as one of the addresses: with tethering on and Android giving the host phone an address, this mode
  also works over the cable alone. This is untested on phones too.
