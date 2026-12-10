package app.seb3thehacker.gearslip.carplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.gearslip.carplay.CarPlaySession
import app.gearslip.carplay.WirelessCarPlay
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.HotPhone
import app.seb3thehacker.gearslip.Projection
import app.seb3thehacker.gearslip.SessionStatus
import app.seb3thehacker.gearslip.TouchPoint
import app.seb3thehacker.gearslip.VideoSource
import app.seb3thehacker.gearslip.car.CarSettings
import app.seb3thehacker.gearslip.car.VideoQuality
import app.seb3thehacker.gearslip.wireless.WirelessKeepAlive
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Wireless CarPlay owns transport; Gearslip owns the UI, encoder and input. */
class CarPlayBackend(
    context: Context,
    private val stereo: String,
    private val phoneAddress: String,
    private val projection: Projection,
    /** Main thread; null means stopped normally, otherwise retain the failure on Home. */
    private val ended: (Throwable) -> Unit,
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val stopped = AtomicBoolean()
    private val mediaGeneration = AtomicLong()
    private val preferences = CarPlayPreferences(app)
    @Volatile private var wireless: WirelessCarPlay? = null
    @Volatile private var media: CarPlaySession? = null
    @Volatile private var video: VideoSource? = null
    private var hotPhone: HotPhone? = null
    private var width = 0
    private var height = 0
    private val quality = CarSettings.videoQuality.value
    private val log = GearslipLog.tagged("CARPLAY")

    fun start() {
        WirelessKeepAlive.start(app)
        lifecycle.execute {
            if (stopped.get()) return@execute
            try {
                val setup = WirelessCarPlay(app, stereo, phoneAddress, object : WirelessCarPlay.Listener {
                    override fun onStatus(message: String) { status(message) }
                    override fun onError(message: String) { fail(IOException(message)) }
                    override fun onReady(receiver: WirelessCarPlay.Receiver) {
                        val ticket = mediaGeneration.get()
                        lifecycle.execute { if (!stopped.get() && mediaGeneration.get() == ticket) openMedia(receiver) }
                    }
                    override fun onNetworkLost() {
                        mediaGeneration.incrementAndGet()
                        main.post {
                            if (!stopped.get()) {
                                projection.onProjectionInterrupted()
                                SessionStatus.connecting("Stereo Wi-Fi lost; waiting for recovery", SessionStatus.Backend.CARPLAY)
                            }
                        }
                        lifecycle.execute { closeMedia() }
                    }
                })
                wireless = setup
                setup.start()
            } catch (error: Exception) { fail(error) }
        }
    }

    private fun openMedia(receiver: WirelessCarPlay.Receiver) {
        val generation = mediaGeneration.incrementAndGet()
        fun current() = !stopped.get() && mediaGeneration.get() == generation
        try {
            val identity = preferences.identity(stereo)
            val options = CarPlaySession.Options(
                if (receiver.legacy) CarPlaySession.Profile.LEGACY_NO_PAIRING else CarPlaySession.Profile.HAP,
                identity, receiver.publicKey, phoneAddress, receiver.network.socketFactory,
                { socket -> receiver.network.bindSocket(socket) },
            )
            val session = CarPlaySession(receiver.host, receiver.port, object : CarPlaySession.Listener {
                override fun onStatus(message: String) { if (current()) status(message) }
                override fun onTouch(action: Int, x: Float, y: Float) {
                    main.post {
                        if (current()) projection.onTouch(action, 0, listOf(TouchPoint(0, x * (width - 1).coerceAtLeast(0), y * (height - 1).coerceAtLeast(0))))
                    }
                }
                override fun onKeyFrameRequested() { if (current()) video?.requestSyncFrame() }
                override fun onError(error: IOException) { fail(error, generation) }
            }, options)
            media = session
            val spec = try { session.connect() } finally { preferences.save(stereo, identity) }
            if (!current()) return
            wireless?.releaseProcessRouting()
            width = spec.width
            height = spec.height
            val fps = spec.fps.coerceIn(1, 30)
            val frames = CarPlayFrames(session::sendConfig, session::sendFrame) {
                main.post { if (current()) SessionStatus.projecting() }
                log.i("Gearslip's first CarPlay video frame sent")
            }
            val encoder = VideoSource(
                width, height, fps, VideoSource.Mode.SURFACE, wireless = true,
                bitRateShare = if (quality == VideoQuality.LIGHT) 0.6f else 1f,
                onCodecConfig = frames::codecConfig,
                onFrame = { data, pts, _ -> frames.encoded(data, pts) },
                onStill = { main.post { if (current()) projection.onStill() } },
                onFailure = { fail(it, generation) },
                onOutputFormat = { format ->
                    for (key in listOf("csd-0", "csd-1")) {
                        format.getByteBuffer(key)?.duplicate()?.let { buffer ->
                            frames.codecConfig(ByteArray(buffer.remaining()).also { buffer.get(it) })
                        }
                    }
                },
            )
            video = encoder
            encoder.start()
            // A request can arrive before the encoder exists; always start with an IDR.
            encoder.requestSyncFrame()
            val surface = encoder.inputSurface ?: throw IOException("CarPlay encoder did not provide a surface")
            // CarPlay reports pixels; Gearslip's existing density preference still applies.
            val density = (160f * height / 480f).toInt().coerceIn(120, 320)
            main.post {
                if (current()) {
                    try { projection.onSurfaceReady(surface, width, height, density, fps) }
                    catch (error: Exception) { fail(IOException("Could not start the projected interface", error), generation) }
                    catch (error: LinkageError) { fail(IOException("Projected interface used an unavailable Android API", error), generation) }
                }
            }
            hotPhone = HotPhone(app) { video }.also { it.start(); it.apply() }
        } catch (error: Exception) { fail(error, generation) }
    }

    private fun status(message: String) {
        if (stopped.get()) return
        log.i(message)
        main.post {
            if (!stopped.get() && SessionStatus.state.value.phase != SessionStatus.Phase.PROJECTING)
                SessionStatus.connecting("CarPlay: $message", SessionStatus.Backend.CARPLAY)
        }
    }

    private fun fail(error: Throwable, generation: Long? = null) {
        fun current() = !stopped.get() && (generation == null || generation == mediaGeneration.get())
        if (!current()) return
        log.e("CarPlay connection ended", error)
        main.post { if (current()) ended(error) }
    }

    /** Serialized with the next CarPlay start so an old close cannot unbind its Wi-Fi. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        mediaGeneration.incrementAndGet()
        lifecycle.execute {
            closeMedia()
            wireless?.close()
            wireless = null
            WirelessKeepAlive.stop(app)
            main.post { CarPlayConnection.active.value = false }
        }
    }

    private fun closeMedia() {
        hotPhone?.stop(); hotPhone = null
        runCatching { media?.close() }
        video?.stop()
        media = null; video = null
    }

    companion object {
        private val lifecycle = Executors.newSingleThreadExecutor { task ->
            Thread(task, "gearslip-carplay").apply { isDaemon = true }
        }
    }
}
