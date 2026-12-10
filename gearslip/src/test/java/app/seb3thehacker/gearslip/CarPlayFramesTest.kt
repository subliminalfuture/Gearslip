package app.seb3thehacker.gearslip

import app.seb3thehacker.gearslip.carplay.CarPlayFrames
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CarPlayFramesTest {
    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1f, 0x80.toByte())
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xce.toByte(), 0x80.toByte())
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
    private val delta = byteArrayOf(0, 0, 0, 1, 0x41, 0x9a.toByte(), 0x80.toByte())

    @Test fun configurationPrecedesFirstIdrAndPreservesTimestamps() {
        val sent = mutableListOf<String>()
        var firstFrames = 0
        val bridge = CarPlayFrames({ sent += "config" }, { _, pts -> sent += "frame:$pts" }, { firstFrames++ })
        bridge.encoded(delta, 0)
        assertTrue(sent.isEmpty())
        bridge.codecConfig(sps)
        bridge.codecConfig(pps)
        bridge.encoded(delta, 100)
        assertEquals(listOf("config"), sent)
        bridge.encoded(idr, 200)
        bridge.encoded(delta, 300)
        assertEquals(listOf("config", "frame:200", "frame:300"), sent)
        assertEquals(1, firstFrames)
    }

    @Test fun inBandCodecParametersWorkWithoutSeparateConfigBuffer() {
        val configurations = mutableListOf<ByteArray>()
        val frames = mutableListOf<ByteArray>()
        val bridge = CarPlayFrames(configurations::add, { data, _ -> frames += data }, {})
        bridge.encoded(sps + pps + idr, 12)
        assertEquals(1, configurations.size)
        assertEquals(1, frames.size)
        assertTrue(app.gearslip.carplay.H264AnnexB.containsType(frames.single(), 5))
    }

    @Test fun aChangedEncoderFormatStopsBeforeSendingAnInvalidFrame() {
        var frames = 0
        val bridge = CarPlayFrames({}, { _, _ -> frames++ }, {})
        bridge.codecConfig(sps + pps)
        bridge.encoded(idr, 0)
        val changed = sps.clone().also { it[it.lastIndex] = 0x81.toByte() }
        bridge.codecConfig(changed + pps)
        assertThrows(IOException::class.java) { bridge.encoded(idr, 1) }
        assertEquals(1, frames)
    }

    @Test fun failedFirstFrameDoesNotReportProjecting() {
        var firstFrames = 0
        val bridge = CarPlayFrames({}, { _, _ -> throw IOException("disconnected") }, { firstFrames++ })
        bridge.codecConfig(sps + pps)
        assertThrows(IOException::class.java) { bridge.encoded(idr, 0) }
        assertEquals(0, firstFrames)
    }
}
