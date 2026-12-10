# Experimental wireless CarPlay backend

Gearslip can project its interface through wireless CarPlay using the shared
`carplay/` protocol library. The standalone PoC uses the same library with a
self-rendered test card. Android Auto remains available through its existing
wired and wireless paths.

Video projection has been reported working on a Linux-based aftermarket
receiver, with improved connection stability after the handshake update.
Touch does not currently work on that receiver. Connection reliability and
compatibility with other receivers remain experimental.

## Connect

1. Stop the standalone CarPlay PoC before opening Gearslip: only one app should
   advertise the phone's CarPlay services at a time.
2. Complete Gearslip's setup. For a CarPlay stereo, skip the Android Auto
   certificate page; CarPlay does not require that certificate.
3. Enable Bluetooth, Wi-Fi and Location. Pair the stereo in Android Settings.
4. On Gearslip Home, choose **Connect with CarPlay**, grant the requested Nearby
   devices, precise Location and network permissions, then select the stereo.
5. Enter the phone's actual Bluetooth address from Settings → About phone →
   Status. This matches the identity advertised over Wi-Fi to Bluetooth;
   ordinary apps cannot read it automatically. The address is saved locally.
6. Select this phone on the stereo's wireless CarPlay screen and approve
   Android's request to join its Wi-Fi, if prompted. This request follows the
   Bluetooth/iAP2 credential exchange; it cannot appear if that exchange fails.
   Gearslip's usual dashboard should appear after media setup.
7. Use **Disconnect** on the phone to close the connection. **Exit to car** also
   closes it when receiver input is available. Wait for cleanup before selecting
   another backend.

If the stereo remembers the PoC but rejects Gearslip pairing, remove this phone
from the stereo's saved CarPlay devices and pair it again. The two apps have
separate pairing identities.

Music, guidance and calls use Android's normal audio output, generally the
stereo's Bluetooth audio connection. Audio transport over CarPlay, steering
wheel buttons, rotary controls, cluster data, wired CarPlay and CarPlay
auto-connect are not implemented. A stereo that disables Bluetooth audio during
CarPlay will need audio transport support before sound can work through this
backend.

## Diagnostics and stored data

Connection progress and failures go to Gearslip's normal logs. Share them from
its Logs screen; no device debugging connection is required. After a crash,
reopen Gearslip and choose **Logs → Earlier** to share the crashed run's ending,
including any **FATAL uncaught** or **Android ended this run** entry. Include the
phone model and Android version when reporting a failure.

Wi-Fi passwords and pairing private/session keys are not intentionally logged
or uploaded. Logs can contain network addresses, receiver identifiers and other
connection details; review them before posting publicly. Controller identity,
phone Bluetooth address and receiver key pins stay in app-private preferences.
Android backup is disabled. Clearing app data resets those preferences and
removes diagnostic history.

## Implementation and limitations

- `carplay/`: shared Java protocol library, compiled by both apps and host tests.
- `CarPlayBackend.kt`: Bluetooth/Wi-Fi setup, media session, MediaCodec encoder,
  thermal monitoring, input conversion and cleanup.
- `CarPlayFrames.kt`: codec normalization, SPS/PPS ordering and first-IDR gating.
- `CarPlayPreferences.kt`: controller identity and receiver pins per stereo.
- `CarPlayButton.kt`: explicit selection; Android Auto auto-connect and cable
  intents cannot interrupt an active or closing CarPlay session.

On Android 13+, discovery is scoped to the stereo's local-only network. Older
Android releases use a temporary process binding during discovery, released
after media setup. Media TCP and UDP sockets use the stereo network explicitly.
Other Internet requests use Android's default route, typically cellular. The
stereo network does not need Internet validation.

The backend retains its local-only Wi-Fi request after Bluetooth handoff and
allows 45 seconds for a lost network to recover. Recovery replaces media
sessions and session keys, retaining the UI display when geometry matches.
Persistent controller identities and receiver pins survive transient failures.

Bluetooth synchronization uses a bounded 20-second deadline and byte-identical
SYN retransmissions. A stereo-initiated connection can replace an outbound
connection still awaiting synchronization. Logs distinguish connection direction
and received byte/marker/frame counts. Discovery callbacks arriving after
shutdown are ignored, and screen startup failures become session errors.

The receiver chooses display dimensions; frame rate is capped at 30. Gearslip's
density and Light video bitrate preferences apply. Thermal monitoring can
reduce bitrate. CarPlay-specific display margins, native screen focus and
Android Auto sensor/cluster protocols are not mapped to CarPlay.

The input path implements HID input-enable commands, full-duplex event handling
and single-contact absolute HID decoding. Relative mouse axes are unsupported.
Simulated input tests pass, but touch remains nonworking on the tested stereo.

Legacy and HAP media profiles are supported. HAP cryptographic proofs and
signatures are checked, and receiver keys are pinned. The accessory
certificate/challenge exchange does not verify Apple's certificate chain or
signature. MFiSAP/FairPlay and a virtual iAP2 tunnel are not implemented.
Failures do not silently downgrade HAP pairing to legacy unpaired media.

## Build and verify

```sh
./gradlew :gearslip:assembleDebug :gearslip:testDebugUnitTest
python3 poc/carplay/tools/build.py --fetch --prepare-only
python3 -m unittest discover -s poc/carplay/tests -p 'test_*.py' -v
```

The Gearslip APK is `build/Gearslip-debug.apk`. The standalone app builds
separately; see [its guide](../poc/carplay/README.md). Host tests use in-memory
streams and localhost receivers. They cover iAP2 bootstrap, HAP crypto,
network-routing hooks, encrypted control/events/video, timing, input and
teardown. An independent receiver test decrypts and decodes 40 video frames
with OpenSSL and FFmpeg. These tests do not exercise Android's Bluetooth/Wi-Fi
stack or establish receiver compatibility.

The last local application validation passed all 147 Gearslip unit tests and
627 shared protocol/callback checks. The optimized APK and its v2 signature
were verified. Full-project lint on the preceding build reported 148 errors on
existing source lines, with no CarPlay errors; that is not a passing lint run.

Source attribution and licenses are packaged under `assets/licenses/carplay/`.
The protocol derives from pinned GPL-3 OrangeCar and DroidCar sources. Bouncy
Castle 1.87 supplies lightweight cryptography without registering a security
provider or changing Android Auto's TLS setup. Third-party code retains its
licenses and is outside Gearslip's separate commercial licensing offer.
