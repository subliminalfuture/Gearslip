package app.seb3thehacker.gearslip.autocompat

import app.seb3thehacker.gearslip.Protobuf
import app.seb3thehacker.gearslip.ServiceDiscovery
import app.seb3thehacker.gearslip.Wire
import app.seb3thehacker.gearslip.protocol.InputProtocol
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class AutoReceiverProtocolTest {
    private fun receiver(video: (ByteArray, Long, Boolean) -> Unit = { _, _, _ -> }) =
        AutoReceiverProtocol(false, video, {}, {})
    private fun v(field: Int, value: Int) = Protobuf.varintField(field, value.toLong())
    private fun open(protocol: AutoReceiverProtocol, channel: Int) {
        protocol.receive(0, 5, byteArrayOf())
        protocol.receive(channel, 7, v(1, 0) + v(2, channel))
    }

    @Test fun `existing phone-side discovery parser accepts the advertised video and input`() {
        val response = AutoReceiverProtocol.discovery()
        val video = ServiceDiscovery.findVideoService(response)!!
        assertEquals(2, video.serviceId)
        assertEquals(3, video.codecType)
        assertEquals(800 to 480, video.configs.single().pixelSize())
        assertEquals(30, if (video.configs.single().frameRate == 2) 30 else 60)
        val input = ServiceDiscovery.findInputService(response)!!
        assertEquals(3, input.serviceId)
        val audio = ServiceDiscovery.findAudioServices(response).single()
        assertEquals(AutoReceiverProtocol.SYSTEM_AUDIO, audio.serviceId)
        assertEquals(1, audio.codecType)
        assertEquals(2, audio.streamType)
        val pcm = audio.configs.single()
        assertEquals(16000, pcm.sampleRate)
        assertEquals(16, pcm.bits)
        assertEquals(1, pcm.channels)
        assertNull(ServiceDiscovery.findMicService(response))
        assertNull(ServiceDiscovery.findBluetoothService(response))
        assertNull(ServiceDiscovery.findWifiProjectionService(response))
        val services = Wire.allBytes(Wire.fields(response), 1)
        assertEquals(setOf(1L, 2L, 3L, 4L), services.map { Wire.varint(Wire.fields(it), 1)!! }.toSet())
        val root = Wire.fields(response)
        val identity = Wire.fields(Wire.bytes(root, 17)!!)
        assertEquals(3L, Wire.varint(identity, 9)) // Motorcycle: phone microphone fallback.
        assertArrayEquals(Wire.bytes(root, 5), Wire.bytes(identity, 4))
        assertTrue(String(Wire.bytes(root, 5)!!).contains("motorcycle"))
    }

    @Test fun `system audio admits only negotiated PCM and acknowledges each timestamped payload once`() {
        val received = mutableListOf<ByteArray>()
        val p = AutoReceiverProtocol(false, { _, _, _ -> }, {}, {}, received::add)
        open(p, AutoReceiverProtocol.SYSTEM_AUDIO)
        assertThrows(IOException::class.java) { p.receive(4, 0, ByteArray(10)) }
        assertThrows(IOException::class.java) { p.receive(4, 0x8000, v(1, 2)) }
        val config = p.receive(4, 0x8000, v(1, 1)).single()
        assertEquals(0x8003, config.type)
        assertEquals(2, Protobuf.readInt32Field(config.body, 1))
        assertThrows(IOException::class.java) { p.receive(4, 0x8001, v(1, 12) + v(2, 1)) }
        p.receive(4, 0x8001, v(1, 12) + v(2, 0))
        assertThrows(IOException::class.java) { p.receive(4, 0, ByteArray(9)) }
        assertThrows(IOException::class.java) { p.receive(4, 0, ByteArray(AutoReceiverProtocol.MAX_AUDIO_BYTES + 10)) }
        val pcm = byteArrayOf(1, 2, 3, 4)
        val ack = p.receive(4, 0, ByteArray(8) + pcm).single()
        assertEquals(4, ack.channel)
        assertEquals(0x8004, ack.type)
        assertEquals(12, Protobuf.readInt32Field(ack.body, 1))
        assertEquals(1, Protobuf.readInt32Field(ack.body, 2))
        assertArrayEquals(pcm, received.single())
        p.receive(4, 0x8002, byteArrayOf())
        assertThrows(IOException::class.java) { p.receive(4, 0, ByteArray(10)) }
        p.receive(4, 9, byteArrayOf())
        assertThrows(IOException::class.java) { p.receive(4, 0x8001, v(1, 12) + v(2, 0)) }
    }

    @Test fun `peer exit reason is reported and focus responses support the system sound sink`() {
        val statuses = mutableListOf<String>()
        var exited = false
        val p = AutoReceiverProtocol(false, { _, _, _ -> }, statuses::add, { exited = true })
        for ((request, state) in listOf(1 to 1, 2 to 2, 3 to 7, 4 to 3))
            assertEquals(state, Protobuf.readInt32Field(p.receive(0, 18, v(1, request)).single().body, 1))
        assertEquals(3, Protobuf.readInt32Field(p.receive(0, 18, byteArrayOf()).single().body, 1))
        assertEquals(16, p.receive(0, 15, v(1, 1)).single().type)
        assertTrue(exited)
        assertTrue(statuses.single().contains("reason=1"))
    }

    @Test fun `reject services and media which were not negotiated`() {
        val p = receiver()
        assertThrows(IOException::class.java) { p.receive(2, 7, v(2, 2)) }
        p.receive(0, 5, byteArrayOf())
        val refused = p.receive(6, 7, v(2, 6)).single()
        assertEquals(-1, Protobuf.readInt32Field(refused.body, 1))
        assertThrows(IOException::class.java) { p.receive(2, 0x8000, v(1, 3)) }
        p.receive(2, 7, v(2, 2))
        assertThrows(IOException::class.java) { p.receive(2, 0x8000, v(1, 7)) }
        p.receive(2, 0x8000, v(1, 3))
        assertThrows(IOException::class.java) { p.receive(2, 0x8001, v(1, 42) + v(2, 1)) }
        assertThrows(IOException::class.java) { p.receive(2, 0, ByteArray(9)) }
    }

    @Test fun `video configuration has no timestamp or credit while data gets exactly one credit`() {
        val received = mutableListOf<Triple<ByteArray, Long, Boolean>>()
        val p = receiver { data, timestamp, config -> received += Triple(data, timestamp, config) }
        open(p, 2)
        val setup = p.receive(2, 0x8000, v(1, 3))
        assertEquals(listOf(0x8003, 0x8008), setup.map { it.type })
        p.receive(2, 0x8001, v(1, 42) + v(2, 0))
        val csd = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
        assertTrue(p.receive(2, 1, csd).isEmpty())
        assertArrayEquals(csd, received[0].first)
        assertTrue(received[0].third)
        val nal = byteArrayOf(0, 0, 0, 1, 0x65)
        val ack = p.receive(2, 0, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 9) + nal).single()
        assertEquals(0x8004, ack.type)
        assertEquals(42, Protobuf.readInt32Field(ack.body, 1))
        assertEquals(1, Protobuf.readInt32Field(ack.body, 2))
        assertEquals(9L, received[1].second)
        assertArrayEquals(nal, received[1].first)
        p.receive(2, 0x8002, byteArrayOf())
        assertThrows(IOException::class.java) { p.receive(2, 0, ByteArray(9)) }
    }

    @Test fun `touch requires binding and round trips through existing phone-side input parser`() {
        val p = receiver()
        val points = listOf(AutoReceiverProtocol.Pointer(7, -4, 900), AutoReceiverProtocol.Pointer(9, 400, 240))
        assertNull(p.touch(12, 5, 1, points))
        open(p, 3)
        p.receive(3, 0x8002, byteArrayOf())
        val event = p.touch(12, 5, 1, points)!!
        assertEquals(12L, Protobuf.readInt64Field(event.body, 1))
        val touch = InputProtocol.touch(Wire.bytes(Wire.fields(event.body), 3)!!, 800 to 480)!!
        assertEquals(5, touch.action)
        assertEquals(1, touch.actionIndex)
        assertEquals(listOf(7, 9), touch.points.map { it.id })
        assertEquals(0f, touch.points[0].x, 0f)
        assertEquals(479f, touch.points[0].y, 0f)
        assertNull(p.touch(13, 5, 2, points))
        assertNull(p.touch(13, 0, 0, listOf(points[0], points[0])))
        p.receive(3, 9, byteArrayOf())
        assertNull(p.touch(14, 1, 0, points))
    }

    @Test fun `ping response does not trigger an echo loop`() {
        val p = receiver()
        val ping = p.receive(0, 11, v(1, 99)).single()
        assertEquals(12, ping.type)
        assertEquals(99, Protobuf.readInt32Field(ping.body, 1))
        assertTrue(p.receive(0, 12, ping.body).isEmpty())
    }
}
