/* SPDX-License-Identifier: AGPL-3.0-only */
package app.seb3thehacker.gearslip.autocompat

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One bounded decode worker, rendering into a Gearslip-owned TextureView. */
internal class AutoVideoDecoder(private val surface: Surface, private val onError: (Exception) -> Unit) : Closeable {
    private data class Sample(val data: ByteArray, val timestamp: Long, val config: Boolean)
    private val queue = ArrayBlockingQueue<Sample>(8)
    private val closed = AtomicBoolean()
    private var queuedBytes = 0
    private val worker = Thread(::run, "gearslip-aa-video").apply { isDaemon = true; start() }

    @Synchronized fun offer(data: ByteArray, timestamp: Long, config: Boolean) {
        if (closed.get()) return
        if (data.size > 8 * 1024 * 1024 - queuedBytes || !queue.offer(Sample(data, timestamp, config)))
            throw IOException("Android Auto decoder cannot keep up; reconnect the preview")
        queuedBytes += data.size
    }

    private fun run() {
        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createDecoderByType("video/avc")
            val format = MediaFormat.createVideoFormat("video/avc", AutoReceiverProtocol.WIDTH, AutoReceiverProtocol.HEIGHT)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AutoReceiverProtocol.MAX_VIDEO_BYTES)
            codec.configure(format, surface, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var pending: Sample? = null
            while (!closed.get()) {
                if (pending == null) {
                    pending = queue.poll(5, TimeUnit.MILLISECONDS)
                    pending?.let { synchronized(this) { queuedBytes -= it.data.size } }
                }
                pending?.let { sample ->
                    val index = codec.dequeueInputBuffer(5000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: throw IOException("Decoder input buffer missing")
                        if (sample.data.size > buffer.capacity()) throw IOException("Android Auto frame exceeds decoder capacity")
                        buffer.clear(); buffer.put(sample.data)
                        codec.queueInputBuffer(index, 0, sample.data.size, sample.timestamp,
                            if (sample.config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
                        pending = null
                    }
                }
                while (!closed.get()) {
                    val index = codec.dequeueOutputBuffer(info, 0)
                    if (index >= 0) codec.releaseOutputBuffer(index, true)
                    else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val actual = codec.outputFormat
                        if (actual.getInteger(MediaFormat.KEY_WIDTH) != AutoReceiverProtocol.WIDTH ||
                            actual.getInteger(MediaFormat.KEY_HEIGHT) != AutoReceiverProtocol.HEIGHT)
                            throw IOException("Android Auto changed the negotiated video dimensions")
                        continue
                    }
                    else break
                }
            }
        } catch (error: Exception) { if (!closed.get()) onError(error) }
        finally { runCatching { codec?.stop() }; runCatching { codec?.release() } }
    }
    override fun close() {
        closed.set(true)
        queue.clear()
        worker.interrupt()
        // Surface belongs to the view; the worker releases only its codec.
    }
}
