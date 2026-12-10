package app.seb3thehacker.gearslip.carplay

import app.gearslip.carplay.H264AnnexB
import java.io.IOException

/** Adapts MediaCodec config/access units to the working CarPlay video path. */
internal class CarPlayFrames(
    private val configuration: (ByteArray) -> Unit,
    private val frame: (ByteArray, Long) -> Unit,
    private val firstFrame: () -> Unit,
) {
    private val normalizer = H264AnnexB()
    private var sentConfig: ByteArray? = null
    private var haveIdr = false

    fun codecConfig(data: ByteArray) { normalizer.absorbConfig(data) }

    fun encoded(data: ByteArray, ptsUs: Long) {
        val unit = normalizer.accessUnit(data)
        val config = normalizer.configuration() ?: return
        if (sentConfig == null) {
            configuration(config)
            sentConfig = config
        } else if (!sentConfig!!.contentEquals(config)) {
            throw IOException("CarPlay encoder format changed; reconnect to the stereo")
        }
        if (!haveIdr && !H264AnnexB.containsType(unit, 5)) return
        frame(unit, ptsUs)
        if (!haveIdr) {
            haveIdr = true
            firstFrame()
        }
    }
}
