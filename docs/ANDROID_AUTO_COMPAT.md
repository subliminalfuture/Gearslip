# Experimental Android Auto compatibility preview

Gearslip can receive the phone's installed Google Android Auto into an owned
video view and forward touches back to it. Google's app provides the familiar
Android Auto interface, including its own navigation apps. Gearslip implements
the head-unit receiver and connects to Android Auto's manually started developer
server on `127.0.0.1:5277`. The connection from Gearslip to the physical AA or
CarPlay stereo is a separate session.

Handset testing has confirmed that the Android Auto view renders. The latest
full-screen/split layouts, pinch gestures, navigation/audio behavior, lifecycle
reliability and coexistence with the outer car session need further evaluation.
This is an experimental receiver, not an officially supported Google embedding
API. Users install Google apps separately; none are bundled or patched.

## Setup and first connection

1. Install the Gearslip build. Updates signed with the same key can preserve
   app data and the existing projection certificate. If no certificate is
   configured, set one up in Gearslip's Connection settings. The local receiver
   reuses that identity; no private key or vendor certificate is bundled.
2. Install and enable official Android Auto and its normal dependencies in the
   same Android user/profile. On GrapheneOS, follow its [Android Auto setup
   instructions](https://grapheneos.org/usage#android-auto).
3. On Gearslip Home, open **Android Auto preview (experimental)** and enable
   **Keep Android Auto enabled for this preview**. This changes Gearslip's setup
   guidance; it does not enable a disabled Android Auto package itself.
4. Open **Android Auto settings**, tap Version ten times to unlock developer
   settings, then choose **Start head unit server** in the menu. Complete
   Android Auto's first-run setup and permissions as needed.
5. Return to Gearslip and tap **Connect preview**. Test on the phone first with
   the stereo off, so an automatic outer car connection cannot affect the test.
6. Once that works, stop the phone preview, connect Gearslip to the stereo,
   open the same built-in app there and connect again. Run only one preview
   at a time.

No root, ADB, external bridge or app patch is required. Google's developer
server must be running whenever Gearslip connects. Its lifetime depends on the
installed AA version; this is not a one-time permanent enablement setting.
Stop the server in Android Auto when finished.

The opt-in keeps Gearslip's setup guide from asking users to disable Google AA.
Google AA may also try to claim the real car connection. When not using this
experiment, turn the opt-in off and follow Gearslip's normal setup guidance.

## Display and controls

Once video arrives, setup controls disappear. The **Controls** button in the
corner brings back setup, Stop, settings, layout selection and Return to Gearslip.
Errors use an overlay inside the existing screen, avoiding Dialog/Popup windows
that cannot be hosted by the projected display's window context.

On the projected display, **Controls > Screen layout** offers:

| Layout | Behavior |
| --- | --- |
| Full screen (default) | AA uses the available display; Gearslip's existing full-screen mechanism hides its navigation bar. An edge gesture reveals the bar and full-screen exit. |
| 2/3 AA + media | AA takes two-thirds of the width; Gearslip's existing media player takes the rest. |
| 1/2 AA + media | AA and the existing media player share the width equally. |

The layout choice is remembered. Start media in Gearslip to populate the panel;
this does not add a general-purpose split-app host. Opening another Gearslip
screen ends the preview. **Full screen** can be selected again after leaving
full-screen mode through the navigation bar.

The same TextureView stays in place when controls or layout change, preserving
its Surface rather than deliberately restarting projection. The AA stream is
fixed at 800×480/30fps and scaled with its aspect ratio preserved. Split mode
changes its display size, not Google's negotiated resolution or dashboard
layout. Touch coordinates map to the actual video rectangle.

## Reduce startup steps

Enable **Connect when this view opens** in the preview. Gearslip's existing
**Open on connect** setting can also select **Android Auto preview (experimental)**.
Together these open the receiver and attempt projection when the outer car
session starts, provided Google's server is available. Neither setting turns
on Google's server.

On the phone activity, returning from AA settings can trigger one connection
attempt when auto-connect is enabled. The projected Presentation has its own
continuously resumed lifecycle, so it does not promise the same activity-resume
callback. **Connect preview** remains available in both cases.

An attempt waits up to 30 seconds after refused localhost TCP connections.
Starting Google's server during that wait lets the connection proceed. Stop or
leaving the view cancels the wait. The first accepted socket carries the actual
session: there is no throwaway readiness probe, and exactly one GAL 1.2 version
request is sent per connection. Silent, rejected or failed handshakes are shown
for user recovery instead of retried automatically.

## Server persistence and reliability

Research reviewed on 2026-12-11 supports manual server activation as the current
route for self mode. Google documents a manually started foreground service
with a running notification. Open Headunit's current self-mode launcher uses
the same localhost endpoint and manual activation on AA 17.4+, where legacy
wireless startup triggers are restricted.

No verified public API was found in those sources for an ordinary Gearslip app
to start Google's server or guarantee that it stays alive. A foreground service
can still be stopped by the user. UI automation would require extra access and
depend on AA's settings UI; battery exemptions do not establish a permanent
server or automatic startup. These are not the default reliability strategy.

There are three separate states:

| State | Gearslip's role |
| --- | --- |
| Android Auto installed and enabled | Checks it; the compatibility opt-in changes Gearslip's setup guidance. |
| Android Auto developer settings unlocked | Explains setup; does not change Google's preferences. |
| Developer head-unit server running and responsive | Connects and waits briefly for startup; cannot guarantee its lifetime. |

Server persistence still needs the following handset checks. They have not
been measured as part of local validation:

| Check | Evidence to collect |
| --- | --- |
| Stop preview, then reconnect | Does the server respond without restarting it? |
| Leave and reopen Gearslip | Does auto-connect work? |
| End a car session and start another drive | Does the server remain available? |
| Lock/unlock the phone | Do Google's service and the video surface remain usable? |
| Reboot, stop AA's service/app, or update AA | Is manual startup needed, and does recovery explain the next action? |

## Troubleshooting

Share Gearslip log entries marked `AA compatibility`, along with phone, Android
and Android Auto versions. Review identifiers/network details before posting
logs publicly. Startup logs include the outer session phase, process network
binding, channel/message types and byte/frame counts. Message bodies, video,
touch coordinates, private keys and authentication payloads are not added to
these compatibility diagnostics. Existing outer-session logs are separate.

- **Server unavailable:** open AA settings and choose **Start head unit server**,
  then connect again. The settings button tries normal app preferences, known
  AA settings activities and finally app details.
- **Version timeout with `rxBytes=0`:** the socket connected but the peer sent
  nothing; TLS has not started. Stop and restart the AA server before another
  attempt. Do not clear app data, certificates or pairing identities for this
  pre-TLS symptom. A nonzero byte count with no frames identifies a partial
  or unrecognized reply instead.
- **Disconnect after TLS/discovery:** share the last RX message and setup stage.
  The receiver advertises SYSTEM PCM 16kHz/16-bit/mono and a distinct motorcycle
  profile, matching the reference's self mode when no head-unit microphone is
  offered. The profile is a compatibility declaration, not the real vehicle.
- **Pinch issues:** compare the phone preview with the car touchscreen. Pointer
  IDs/actions are forwarded; cancellation reaches and resets the outer gesture
  tracker, and the local view requests that parents do not intercept gestures.
  These changes do not establish that every device's multitouch works.
- **Session report says no failure:** the physical-car SessionReport is separate
  from preview errors. Local client TLS does not update that report.

## Scope and remaining limitations

- Localhost-only TCP; no LAN listener, remote-phone endpoint, Bluetooth pairing
  or external-device receiver mode.
- TLS 1.2, service/channel setup, H.264 video, touch, night-mode sensor, focus,
  ping and orderly peer shutdown. Phone GPS remains the navigation source.
- One SYSTEM PCM audio sink, played through a bounded local AudioTrack queue.
  No head-unit microphone or media/speech audio sinks are advertised. The
  compatibility profile allows AA to use the phone's own microphone.
- No integrated voice assistant, call handling or navigation-audio route to the
  stereo. AudioTrack playback and any audio produced directly by Google apps
  still need physical testing.
- Bounded input/decode/audio queues and generation guards for stale callbacks.
  No automatic reconnect loop after protocol/authentication/video failure or
  guaranteed screen-off/background lifecycle.
- Decoding AA and re-encoding Gearslip adds work; latency, heat, power use,
  protected surfaces and simultaneous sessions need device testing.
- Existing wireless CarPlay touch limitations remain separate from this local
  receiver's touch path. No map-only extraction or plugin video-surface API.

## Implementation and validation

The phone activity and projected built-in app share the screen/controller under
`gearslip/src/main/java/app/seb3thehacker/gearslip/autocompat/`. Framing and
protobuf parsing reuse Gearslip's existing classes. `PhoneTls` remains a server
by default and supports client mode for the local receiver.

```sh
./gradlew :gearslip:testDebugUnitTest :gearslip:assembleDebug
```

Local validation: 167 application unit tests pass and the optimized debug APK's
v2 signature verifies. Receiver tests cover discovery/admission, PCM and video
setup/credits, input binding, touch coordinates and ping/exit behavior. Localhost
integration tests negotiate real TLS with generated test identities, transfer
fragmented synthetic video and PCM, exchange touches and close cleanly. They
also cover silent/partial replies, one-request TCP behavior, a delayed server,
bounded missing-server failure, cancellation and EOF setup diagnostics.

These are JVM protocol tests, not Android codec, audio playback, Google-app or
visual layout tests. The earlier full-project lint baseline reported 146 errors
on existing source lines and none in the initial receiver files; lint was not
rerun for the layout iteration. APKs, reference downloads, logs and local
validation reports stay in the ignored `build/` directory.

The receiver adapts Open Headunit revision
`35647e238c65b53994e16442097642355ebc9803`. Its AGPL license and Michael Reid
notice are retained under `assets/licenses/android-auto-receiver/` and packaged
in the APK. Third-party contributions retain their licenses and are outside
Gearslip's separate commercial licensing offer.

## References

- [Google DHU and head-unit server setup](https://developer.android.com/training/cars/testing/dhu#connection)
- [Open Headunit wireless/self-mode options](https://github.com/andreknieriem/open-headunit/wiki/Wireless)
- [Open Headunit self-mode launcher](https://github.com/andreknieriem/open-headunit/blob/main/app/src/main/java/com/andrerinas/openheadunit/connection/self/launchers/SelfLauncherV17_4.kt)
- [Android foreground-service user stop behavior](https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping)
- [GrapheneOS Android Auto setup](https://grapheneos.org/usage#android-auto)
