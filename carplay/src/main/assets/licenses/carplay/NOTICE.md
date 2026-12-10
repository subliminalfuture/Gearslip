# OrangeCar reference and receiver simulator

Source: https://github.com/sbuysse/orangecar

Pinned revision: `31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd`.

License: GPL-3.0; preserved in [orangecar-LICENSE](orangecar-LICENSE).

`orangecar_receiver_sim.py` is an unchanged copy of
`tools/bench/carplay_receiver_sim.py` at that revision. It is an independent
head-unit simulator used only for host tests. The reference targets a legacy
Jaguar receiver; its test results do not establish universal compatibility.

The Java protocol implementation translates the documented wire behavior in
`carplay/src/airplay/carplay_session.rs`, `carplay/src/airplay/rtsp.rs`, and
`carplay/src/stream/crypto.rs`. Adaptations use Java sockets and cryptography,
a minimal binary-plist codec and a video-only session. Pairing support is
attributed separately below. The app supplies its own H.264 test card.

OrangeCar credits `usenocturne/iap2-rs` (GPL-3.0) and
`omarroth/doubletake` (LGPL-3.0) for its underlying protocol work. No FairPlay
tables, upstream hardware setup scripts, dashboard
assets, or proprietary firmware libraries are included here.

# DroidCar wireless and HAP reference

Source: https://github.com/ezn24/DroidCar

Pinned revision: `1325ea70bff4a7027f425f157414e92d09fa63e6`.

License: GPL-3.0, preserved in [droidcar-LICENSE](droidcar-LICENSE).
The complete upstream attribution, including MIT-licensed sources, is retained
in [droidcar-NOTICE](droidcar-NOTICE).

The PoC translates relevant behavior from `iap2/`, `bt/`,
`net/WifiCarPlayConnector.kt`, `net/CarPlayCtrlAdvertiser.kt`, and
`airplay/{PairingClients,Srp6aClient,AirPlayCrypto,ControlCipher,AirPlayClient}.kt`
into Java. The pairing tests translate a simulated receiver from the upstream
tests. Adaptations use public Android APIs, manual Bluetooth identity input,
a selected paired peer, bounded parsers, enforced cryptographic proofs and
receiver pins, and the PoC's own rendering/encoder/session interfaces.
No Shizuku integration, hidden channel scans, vendor binaries, FairPlay tables
or proprietary key material are included.

# Bouncy Castle cryptography

`bcprov-jdk18on` version **1.87**, SHA-256
`12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa`,
is downloaded from Maven Central by the build tool and packaged as DEX code.
It provides the lightweight primitives used for HAP pairing/encryption.
Copyright and MIT license are preserved in
[bouncycastle-LICENSE](bouncycastle-LICENSE).

The combined derivative PoC source is provided under GPL-3.0; retained upstream
licenses/notices continue to apply to their respective components.
