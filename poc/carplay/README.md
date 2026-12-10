# Standalone wireless CarPlay PoC

This separate Android app renders an animated **Hello CarPlay** card, encodes
it as H.264, and sends it to a wireless CarPlay receiver. Receiver touch events
update a counter and crosshair in the encoded image. Gearslip now uses the same protocol sources in the shared `carplay/` module;
see [the integration guide](../../docs/CARPLAY.md).

No proprietary firmware libraries, root access, flashing or vendor services
are required or packaged. The source and build tools use public Android APIs
and the open-source references attributed below.

## Try it on a head unit

Use **0.2-wireless**, replacing the earlier network-only APK. Android 10 or
newer, Bluetooth and Wi-Fi are required. Use the stereo's wireless CarPlay mode.

1. Turn on Bluetooth, Wi-Fi, and Android Location services. Pair the stereo in
   Android Bluetooth settings. Return to the PoC and tap **Refresh stereos**.
2. Select the paired stereo. Enter **this phone's Bluetooth address**, found
   under Android Settings → About phone → Status (the exact menu varies by
   phone). Enter the phone's address, not the stereo's address or Wi-Fi address.
   Android normally hides this value from ordinary apps; the PoC needs it to
   match Bluetooth and Wi-Fi identities during CarPlay discovery.
3. Tap **Connect**, grant Nearby devices and precise Location permissions if
   requested, and tap **Connect** again after granting them.
4. On the stereo's CarPlay pairing screen, select this phone. Approve Android's
   prompt to connect to the stereo's Wi-Fi network, if shown after iAP2 setup.
   No IP address or port needs
   to be entered, and the stereo's network does not need Internet access.
5. Success means a green **ENCODED VIDEO / Hello CarPlay** image appears on the
   stereo and its frame counter advances. The phone's blue preview alone does
   not prove projection. Touch should update the counter and crosshair, but is
   currently nonworking on the tested receiver.
6. If it stops, tap **Copy connection log** and save the text. The log records
   connection stages and errors without intentionally including Wi-Fi passwords
   or pairing private keys. Review network addresses and identifiers before
   posting a log publicly.
   Tap **Stop** before retrying. Some stereos cache Bluetooth service records;
   if the stereo never calls the app, forgetting/re-pairing while the app is
   advertising may be necessary.

System permission and network dialogs can pause the activity without stopping
setup. **Stop** or destroying the activity releases its Bluetooth sockets,
Wi-Fi request, network binding and discovery services. This is not a background
service. Pairing identity and receiver key pins are stored in app-private
preferences, with Android backup disabled. Clearing app data resets them.

## Implemented and unproven boundaries

The app provides:

- Selected-peer Bluetooth RFCOMM services and iAP2 synchronization, identification,
  accessory certificate/challenge exchange, Wi-Fi credentials and endpoint messages.
- Android's app-scoped Wi-Fi request with system consent; CarPlay control service
  advertisement, receiver discovery and control invitation handling.
- Explicit legacy or HAP media profiles. HAP includes SRP pair-setup, Ed25519 and
  X25519 pair-verify, persisted receiver key pins, encrypted control/events, and
  authenticated encrypted video. Unknown receiver features prefer HAP; a failed
  pairing attempt does not silently fall back to unpaired media.
- A self-rendered H.264 test card, receiver touch input, timing replies, feedback,
  keyframe requests and teardown. No audio or steering-wheel mapping yet.

**Video projection has been reported working on a Linux-based aftermarket
receiver. Touch is currently nonworking on that receiver.** Automated checks
use simulated peers and do not establish universal compatibility. Gearslip
video has also been tested on that receiver; connection reliability remains
experimental. A receiver's CarPlay requirements matter more than its underlying OS.

The iAP2 exchange does **not** cryptographically verify the accessory's Apple
certificate chain or challenge signature; the status log says so explicitly.
HAP signatures and proofs are checked. MFiSAP/FairPlay authentication and the
virtual iAP2 tunnel are not implemented. Receivers requiring these, a different
Wi-Fi security mode, or a different Bluetooth handoff sequence
may need further work. Wired USB gadget configuration is outside this PoC.

## Build

From the repository root, with Java 21, Python 3 and Google's Linux build tools:

```sh
python3 poc/carplay/tools/build.py --fetch
```

`--fetch` downloads missing pinned SDK archives and Bouncy Castle 1.87 into
ignored `build/carplay-poc/`; checksums are verified. Subsequent builds work
without network access:

```sh
python3 poc/carplay/tools/build.py
```

On this NixOS workstation:

```sh
nix-shell poc/carplay/shell.nix --run 'python3 poc/carplay/tools/build.py'
```

Outputs are `build/carplay-poc/CarPlayPoC.apk` and `build-manifest.json`.
The APK is locally signed, supports Android 10+, and contains no native libraries.
The manifest records source/artifact hashes, pinned build inputs and test limits.
The existing development signing key is reused so the APK can update version 0.1.

## Local verification

The tests use in-memory streams and localhost sockets only. Java 21, Python 3,
FFmpeg with libx264, OpenSSL and the prepared Bouncy Castle jar are needed.
`OPENSSL` can select an existing executable outside PATH.

```sh
python3 -m unittest discover -s poc/carplay/tests -p 'test_*.py' -v
```

Coverage includes:

- iAP2 framing, fragmentation, link ACK/window/retry behavior, sequence wrap,
  peer restart, identification/auth exchange and Wi-Fi/endpoint handoff using
  the same pure Java classes packaged in the app.
- HAP setup/verify with simulated cryptographic peers; invalid proofs, signatures,
  changed receiver keys and altered encrypted records; reconnect identity,
  encrypted RTSP stream upgrade, nonce direction and video header authentication.
- A full localhost HAP session: encrypted control and events, negotiated video,
  three decrypted synthetic frames, touch/keyframe requests, UDP timing, feedback
  and teardown; a corrupt receiver signature prevents SETUP or a legacy downgrade.
- Binary plist, RTSP framing, bounded receiver metadata, timing, HID touch,
  H.264 normalization, YUV planes and video cipher vectors.
- An independently written OrangeCar legacy receiver: 40 frames sent, independently
  decrypted with OpenSSL, compared NAL-for-NAL to an FFmpeg fixture, and decoded
  with FFmpeg; touch/keyframe events, feedback/keepalive and graceful teardown.

The OrangeCar receiver source is unchanged. The harness supplies a touch
fixture and records its screen socket; it does not claim to run upstream's
telephony/audio tests. Results remain under `build/carplay-poc/protocol-tests/`,
including `session-proof.json`, logs and recovered `received.h264`.
The latest local suite passed 627 Java checks and the independent
40-frame FFmpeg round trip. The HAP session test also covers an in-flight
feedback request during graceful shutdown. These local protocol checks do not
exercise Android's Bluetooth or Wi-Fi stack.

## Protocol references

Wireless setup and HAP are translated from
[DroidCar](https://github.com/ezn24/DroidCar/tree/1325ea70bff4a7027f425f157414e92d09fa63e6),
revision `1325ea70bff4a7027f425f157414e92d09fa63e6`.
Legacy session ordering, key derivation and the independent receiver come from
[OrangeCar](https://github.com/sbuysse/orangecar/tree/31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd),
revision `31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd`.
These references do not establish identical authentication behavior across
receivers.

Source attribution, licenses and retained upstream notices are in
[third_party/NOTICE.md](third_party/NOTICE.md) and packaged in the APK.
Gearslip supplies its encoder output and routes decoded input through the
second backend. Its current validation and limitations are documented in
[the integration guide](../../docs/CARPLAY.md).
