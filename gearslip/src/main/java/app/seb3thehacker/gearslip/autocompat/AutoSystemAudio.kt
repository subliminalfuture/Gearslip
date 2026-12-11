/* SPDX-License-Identifier: AGPL-3.0-only */
package app.seb3thehacker.gearslip.autocompat

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Local system sounds only; media, navigation speech and microphone are not routed here. */
internal class AutoSystemAudio(private val onError: (Exception) -> Unit) : Closeable {
    private val queue = ArrayBlockingQueue<ByteArray>(32)
    private val closed = AtomicBoolean()
    private var queuedBytes = 0
    private val worker = Thread(::run, "gearslip-aa-system-audio").apply { isDaemon = true; start() }

    @Synchronized fun offer(pcm: ByteArray) {
        if (closed.get()) return
        if (pcm.isEmpty() || pcm.size > AutoReceiverProtocol.MAX_AUDIO_BYTES || pcm.size % 2 != 0)
            throw IOException("Invalid Android Auto PCM system audio")
        if (pcm.size > 256 * 1024 - queuedBytes || !queue.offer(pcm))
            throw IOException("Android Auto system-audio playback cannot keep up")
        queuedBytes += pcm.size
    }

    private fun run() {
        var track: AudioTrack? = null
        try {
            while (!closed.get()) {
                val pcm = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                synchronized(this) { queuedBytes -= pcm.size }
                val output = track ?: createTrack().also { track = it; it.play() }
                var offset = 0
                while (!closed.get() && offset < pcm.size) {
                    val written = output.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    if (written < 0) throw IOException("Android Auto system-audio write failed ($written)")
                    if (written == 0) Thread.sleep(5) else offset += written
                }
            }
        } catch (error: Exception) {
            if (!closed.get()) onError(error)
        } finally {
            runCatching { track?.stop() }
            runCatching { track?.release() }
        }
    }

    private fun createTrack(): AudioTrack {
        val minimum = AudioTrack.getMinBufferSize(16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) throw IOException("Phone does not support Android Auto system-audio PCM")
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, 6400))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IOException("Could not initialize Android Auto system-audio playback")
        }
        return track
    }

    override fun close() {
        closed.set(true)
        synchronized(this) { queue.clear(); queuedBytes = 0 }
        worker.interrupt()
    }
}
