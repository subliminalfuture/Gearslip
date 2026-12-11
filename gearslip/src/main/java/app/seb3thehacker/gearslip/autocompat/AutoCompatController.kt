package app.seb3thehacker.gearslip.autocompat

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.seb3thehacker.gearslip.CertProvider
import app.seb3thehacker.gearslip.GearslipLog
import app.seb3thehacker.gearslip.R
import app.seb3thehacker.gearslip.SessionStatus
import app.seb3thehacker.gearslip.host.AndroidAuto
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Main-thread owner. Generation checks keep an old session from updating its replacement. */
internal class AutoCompatController(context: Context) : Closeable {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val startup = Executors.newSingleThreadExecutor { r -> Thread(r, "gearslip-aa-start").apply { isDaemon = true } }
    private var generation = 0
    private var closed = false
    private var surface: Surface? = null
    private var receiver: LoopbackAutoReceiver? = null
    private var decoder: AutoVideoDecoder? = null
    private var systemAudio: AutoSystemAudio? = null
    private var incomingVideo: AtomicBoolean? = null
    var busy by mutableStateOf(false)
        private set
    var frameVisible by mutableStateOf(false)
        private set
    var surfaceReady by mutableStateOf(false)
        private set
    private val feedback = AutoCompatFeedback(app.getString(R.string.auto_compat_idle))
    val status get() = feedback.status
    val failure get() = feedback.failure
    fun dismissFailure() = feedback.dismissFailure()

    fun attachSurface(value: Surface) { surface = value; surfaceReady = true }
    fun detachSurface(value: Surface) {
        if (surface === value) {
            if (busy && !closed) {
                val message = app.getString(R.string.auto_compat_surface_lost)
                GearslipLog.w("AA compatibility: $message; last stage: $status")
                feedback.failed(message)
            }
            stop(); surface = null; surfaceReady = false
        }
    }
    fun rendered(value: Surface) {
        if (surface === value && busy && incomingVideo?.get() == true) frameVisible = true
    }

    fun connect(night: Boolean) {
        if (closed || busy) return
        val target = surface ?: run { feedback.failed(app.getString(R.string.auto_compat_no_surface)); return }
        val pkg = AndroidAuto.installedPackage(app)
        if (pkg == null || !AndroidAuto.isActive(app, pkg)) {
            feedback.failed(app.getString(R.string.auto_compat_missing_app)); return
        }
        if (!AutoCompatSettings.enabled(app)) { feedback.failed(app.getString(R.string.auto_compat_opt_in)); return }
        val ticket = ++generation
        busy = true; frameVisible = false
        feedback.begin(app.getString(R.string.auto_compat_starting))
        val version = runCatching { app.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: "unknown"
        GearslipLog.i("AA compatibility attempt $ticket: Android Auto $version; Android API ${Build.VERSION.SDK_INT}; ${Build.MANUFACTURER} ${Build.MODEL}")
        val outer = SessionStatus.state.value
        val bound = app.getSystemService(ConnectivityManager::class.java)?.boundNetworkForProcess
        GearslipLog.i("AA compatibility: outer session=${outer.backend}/${outer.phase}; process network binding=${bound ?: "none"}")
        startup.execute {
            try {
                val identity = CertProvider.loadSupplied(app)
                    ?: throw IOException(app.getString(R.string.auto_compat_missing_cert))
                main.post {
                    if (closed || ticket != generation || surface !== target) return@post
                    try {
                        val video = AutoVideoDecoder(target) { error -> failed(ticket, error) }
                        decoder = video
                        val videoReceived = AtomicBoolean()
                        incomingVideo = videoReceived
                        val audio = AutoSystemAudio { error -> failed(ticket, error) }
                        systemAudio = audio
                        receiver = LoopbackAutoReceiver(identity.keyStore, identity.password, night,
                            object : LoopbackAutoReceiver.Listener {
                                override fun onStatus(message: String) {
                                    GearslipLog.i("AA compatibility: $message")
                                    main.post { if (!closed && ticket == generation) feedback.progress(message) }
                                }
                                override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) {
                                    if (!config) videoReceived.set(true)
                                    video.offer(data, timestampUs, config)
                                }
                                override fun onSystemAudio(pcm: ByteArray) { audio.offer(pcm) }
                                override fun onError(error: Exception) { failed(ticket, error) }
                                override fun onEnded() {
                                    main.post { if (!closed && ticket == generation) stop(app.getString(R.string.auto_compat_ended)) }
                                }
                            }).also { it.start() }
                    } catch (error: Exception) { failed(ticket, error) }
                }
            } catch (error: Exception) { failed(ticket, error) }
        }
    }

    private fun failed(ticket: Int, error: Exception) {
        main.post {
            if (!closed && ticket == generation) {
                GearslipLog.e("AA compatibility failed", error)
                feedback.failed(error.message ?: app.getString(R.string.auto_compat_failed))
                stop()
            }
        }
    }

    fun touch(action: Int, index: Int, points: List<AutoReceiverProtocol.Pointer>) {
        receiver?.touch(System.nanoTime(), action, index, points)
    }
    fun stop(message: String = app.getString(R.string.auto_compat_idle)) {
        generation++
        receiver?.close(); receiver = null
        decoder?.close(); decoder = null
        systemAudio?.close(); systemAudio = null
        incomingVideo = null
        busy = false; frameVisible = false; feedback.stopped(message)
    }
    override fun close() {
        if (closed) return
        closed = true; stop(); surface = null; surfaceReady = false; startup.shutdownNow()
    }
}
