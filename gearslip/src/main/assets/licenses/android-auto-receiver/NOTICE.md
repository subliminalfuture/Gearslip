# Android Auto compatibility receiver

Receiver protocol behavior is adapted from Open Headunit by its contributors:
https://github.com/andreknieriem/open-headunit
Revision: 35647e238c65b53994e16442097642355ebc9803
License: GNU Affero General Public License version 3.

Referenced files: app/src/main/proto/{control,media,input,sensors}.proto,
aap/{AapControl,HandshakeMessagePolicy,GalSessionProfile}.kt,
aap/protocol/AudioConfigs.kt and aap/protocol/messages/{ServiceDiscoveryResponse,
VideoFocusEvent,TouchReportEncoder}.kt under
app/src/main/java/com/andrerinas/openheadunit/.
Adaptations use Gearslip's existing protobuf/framing/TLS implementation,
a bounded localhost-only receiver, Android MediaCodec, local PCM system-sound
playback and a Gearslip-owned view.

Open Headunit revives Michael Reid's original headunit project:
https://github.com/mikereidis/headunit
The upstream license and Michael Reid copyright/license notice are retained here.
No upstream binaries, signing keys, Google Android Auto APK/code, native crypto
libraries or FFmpeg libraries are included by this integration.

Third-party contributions retain their licenses and are outside Gearslip's
separate commercial licensing offer.
