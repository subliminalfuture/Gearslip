/* SPDX-License-Identifier: AGPL-3.0-only
 * Receiver wire behavior adapted from Open Headunit by its contributors,
 * revision 35647e238c65b53994e16442097642355ebc9803, AapControl.kt and
 * protocol/messages/{ServiceDiscoveryResponse,VideoFocusEvent,TouchReportEncoder}.kt.
 * See assets/licenses/android-auto-receiver/NOTICE.md for retained attribution.
 */
package app.seb3thehacker.gearslip.autocompat

import app.seb3thehacker.gearslip.Protobuf
import app.seb3thehacker.gearslip.Wire
import java.io.IOException

/** Minimal receiver: video, touch, night sensor and the required self-mode system-sound sink. */
internal class AutoReceiverProtocol(
    private val night: Boolean,
    private val onVideo: (ByteArray, Long, Boolean) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onExit: () -> Unit,
    private val onSystemAudio: (ByteArray) -> Unit = {},
) {
    data class Reply(val channel: Int, val type: Int, val body: ByteArray = byteArrayOf(), val control: Boolean = false)
    private var discovered = false
    private val opened = mutableSetOf<Int>()
    private var configured = false
    private var session: Int? = null
    private var inputBound = false
    private var videoCount = 0L
    private var audioConfigured = false
    private var audioSession: Int? = null

    fun receive(channel: Int, type: Int, body: ByteArray): List<Reply> {
        if (channel == 0) return control(type, body)
        if (type == 7) {
            checkDiscovery()
            val requested = integer(body, 2)
            val accepted = channel in CHANNELS && requested == channel
            if (accepted) opened += channel
            return listOf(Reply(channel, 8, v(1, if (accepted) 0 else -1), control = true))
        }
        if (type == 9) {
            opened -= channel
            if (channel == VIDEO) { session = null; configured = false }
            if (channel == INPUT) inputBound = false
            if (channel == SYSTEM_AUDIO) { audioSession = null; audioConfigured = false }
            return emptyList()
        }
        if (channel !in opened) throw IOException("Android Auto used unopened service $channel")
        return when (channel) {
            VIDEO -> video(type, body)
            SYSTEM_AUDIO -> systemAudio(type, body)
            INPUT -> if (type == 0x8002) {
                inputBound = true
                listOf(Reply(INPUT, 0x8003, v(1, 0)))
            } else emptyList()
            SENSOR -> if (type == 0x8001) {
                val sensor = integer(body, 1)
                if (sensor != 10) listOf(Reply(SENSOR, 0x8002, v(1, -1)))
                else listOf(Reply(SENSOR, 0x8002, v(1, 0)),
                    Reply(SENSOR, 0x8003, b(10, v(1, if (night) 1 else 0))))
            } else emptyList()
            else -> emptyList()
        }
    }

    private fun control(type: Int, body: ByteArray): List<Reply> = when (type) {
        5 -> {
            if (discovered) throw IOException("Repeated Android Auto service discovery")
            discovered = true
            onStatus("Android Auto requested discovery; offering video, touch and system sounds (phone microphone profile)")
            listOf(Reply(0, 6, discovery()))
        }
        7 -> listOf(Reply(0, 8, v(1, -1), control = true)) // Services open on their own channel.
        11 -> listOf(Reply(0, 12, v(1, Wire.varint(Wire.fields(body), 1) ?: 0)))
        13 -> listOf(Reply(0, 14, v(1, 2))) // NAV_FOCUS_PROJECTED
        15 -> { onStatus("Android Auto ended the preview: reason=${integer(body, 1)}"); onExit(); listOf(Reply(0, 16)) }
        18 -> {
            // This is a local AudioTrack only; no Android-wide audio focus is claimed.
            val request = Wire.varint(Wire.fields(body), 1)?.toInt() ?: 0
            listOf(Reply(0, 19, v(1, when (request) { 1 -> 1; 2 -> 2; 3 -> 7; else -> 3 }) + v(2, 0)))
        }
        12, 17, 19, 23 -> emptyList()
        else -> emptyList()
    }

    private fun systemAudio(type: Int, body: ByteArray): List<Reply> = when (type) {
        0x8000 -> {
            if (integer(body, 1) != 1) throw IOException("Android Auto selected an unadvertised system-audio codec")
            audioConfigured = true; audioSession = null
            listOf(Reply(SYSTEM_AUDIO, 0x8003, v(1, 2) + v(2, 4) + v(3, 0)))
        }
        0x8001 -> {
            if (!audioConfigured || integer(body, 2) != 0) throw IOException("Invalid Android Auto system-audio start/configuration")
            audioSession = integer(body, 1)
            emptyList()
        }
        0x8002 -> { audioSession = null; emptyList() }
        0 -> {
            val active = audioSession ?: throw IOException("Android Auto sent system audio before Start")
            if (body.size <= 8 || body.size > MAX_AUDIO_BYTES + 8 || (body.size - 8) % 2 != 0)
                throw IOException("Invalid Android Auto system-audio payload")
            onSystemAudio(body.copyOfRange(8, body.size))
            listOf(Reply(SYSTEM_AUDIO, 0x8004, v(1, active) + v(2, 1)))
        }
        // PCM has no codec-specific configuration to decode.
        1 -> throw IOException("Unexpected codec configuration for Android Auto PCM system audio")
        else -> emptyList()
    }

    private fun video(type: Int, body: ByteArray): List<Reply> = when (type) {
        0x8000 -> {
            if (integer(body, 1) != 3) throw IOException("Android Auto selected an unadvertised video codec")
            configured = true; session = null
            listOf(Reply(VIDEO, 0x8003, v(1, 2) + v(2, 4) + v(3, 0)), focus())
        }
        0x8001 -> {
            if (!configured || integer(body, 2) != 0) throw IOException("Invalid Android Auto video start/configuration")
            session = integer(body, 1)
            onStatus("Android Auto video started (800 × 480)")
            emptyList()
        }
        0x8002 -> { session = null; emptyList() }
        0x8007 -> {
            if (integer(body, 2) == 1) listOf(focus(unsolicited = false))
            else { onExit(); listOf(Reply(VIDEO, 0x8008, v(1, 2) + v(2, 0))) }
        }
        0, 1 -> {
            val active = session ?: throw IOException("Android Auto sent video before Start")
            val config = type == 1
            val offset = if (config) 0 else 8
            if (body.size <= offset || body.size > MAX_VIDEO_BYTES) throw IOException("Invalid Android Auto video payload")
            var timestamp = 0L
            if (!config) for (i in 0..7) timestamp = (timestamp shl 8) or (body[i].toLong() and 255)
            onVideo(body.copyOfRange(offset, body.size), timestamp, config)
            if (!config && ++videoCount == 1L) onStatus("Android Auto's first video frame received")
            if (config) emptyList() else listOf(Reply(VIDEO, 0x8004, v(1, active) + v(2, 1)))
        }
        else -> emptyList()
    }

    fun touch(timestampNs: Long, action: Int, actionIndex: Int, pointers: List<Pointer>): Reply? {
        if (!inputBound || action !in setOf(0, 1, 2, 3, 5, 6) || pointers.isEmpty() || pointers.size > 10
            || actionIndex !in pointers.indices || pointers.any { it.id !in 0..31 }
            || pointers.map { it.id }.toSet().size != pointers.size) return null
        val contacts = pointers.fold(byteArrayOf()) { result, p ->
            result + b(1, v(1, p.x.coerceIn(0, WIDTH - 1)) + v(2, p.y.coerceIn(0, HEIGHT - 1)) + v(3, p.id))
        }
        return Reply(INPUT, 0x8001, v(1, timestampNs) + b(3, contacts + v(2, actionIndex) + v(3, action)))
    }

    data class Pointer(val id: Int, val x: Int, val y: Int)
    private fun checkDiscovery() { if (!discovered) throw IOException("Channel opened before Android Auto discovery") }
    private fun integer(body: ByteArray, field: Int): Int =
        Wire.varint(Wire.fields(body), field)?.toInt() ?: throw IOException("Missing Android Auto field $field")
    private fun focus(unsolicited: Boolean = true) = Reply(VIDEO, 0x8008, v(1, 1) + v(2, if (unsolicited) 1 else 0))

    companion object {
        const val WIDTH = 800
        const val HEIGHT = 480
        const val SENSOR = 1
        const val VIDEO = 2
        const val INPUT = 3
        const val SYSTEM_AUDIO = 4
        const val MAX_AUDIO_BYTES = 64 * 1024
        const val MAX_VIDEO_BYTES = 4 * 1024 * 1024
        private val CHANNELS = setOf(SENSOR, VIDEO, INPUT, SYSTEM_AUDIO)
        private fun v(field: Int, value: Int) = v(field, value.toLong())
        private fun v(field: Int, value: Long) = Protobuf.varintField(field, value)
        private fun b(field: Int, value: ByteArray) = Protobuf.bytesField(field, value)
        private fun s(field: Int, value: String) = Protobuf.stringField(field, value)

        fun discovery(): ByteArray {
            val sensor = v(1, SENSOR) + b(2, b(1, v(1, 10))) // Night only; phone supplies its own location.
            val config = v(1, 1) + v(2, 2) + v(3, 0) + v(4, 0) + v(5, 160)
            val video = v(1, VIDEO) + b(3, v(1, 3) + b(4, config) + v(5, 1) + v(6, 0) + v(7, 0))
            val input = v(1, INPUT) + b(4, b(2, v(1, WIDTH) + v(2, HEIGHT)))
            // Reference self mode keeps SYSTEM PCM 16kHz/16-bit/mono, even with media/speech off.
            val audio = v(1, SYSTEM_AUDIO) + b(3, v(1, 1) + v(2, 2) + b(3, v(1, 16000) + v(2, 16) + v(3, 1)))
            // AA uses the phone microphone only for a motorcycle profile. Give this profile its
            // own identity so a previously stored car profile cannot override its vehicle type.
            val identity = s(1, "Gearslip") + s(2, "Local compatibility preview") + s(3, "2026") +
                s(4, "gearslip-local-preview-motorcycle-v1") + s(5, "Gearslip") + s(6, "Local receiver") +
                s(7, "experimental") + s(8, "1") + v(9, 3)
            return b(1, sensor) + b(1, video) + b(1, input) + b(1, audio) +
                s(2, "Gearslip") + s(3, "Local compatibility preview") + s(4, "2026") +
                s(5, "gearslip-local-preview-motorcycle-v1") + v(6, 1) + s(7, "Gearslip") + s(8, "Local receiver") +
                s(9, "experimental") + s(10, "1") + v(11, 0) + v(12, 1) + b(17, identity)
        }
    }
}
