package app.seb3thehacker.gearslip.autocompat

import app.seb3thehacker.gearslip.Frames
import app.seb3thehacker.gearslip.PhoneTls
import app.seb3thehacker.gearslip.Protobuf
import app.seb3thehacker.gearslip.SelfSignedCert
import app.seb3thehacker.gearslip.ServiceDiscovery
import app.seb3thehacker.gearslip.Wire
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

/** Actual localhost sockets and TLS 1.2, with a simulated phone and generated test-only identities. */
class LoopbackAutoReceiverTest {
    private data class Message(val channel: Int, val type: Int, val body: ByteArray, val control: Boolean)
    private class Peer(val socket: Socket, val tls: PhoneTls) {
        private val parser = Frames.Parser()
        private val assembler = Frames.Assembler()
        fun read(): Message {
            val buffer = ByteArray(8192)
            while (true) {
                val frame = parser.next()
                if (frame == null) {
                    val count = socket.getInputStream().read(buffer)
                    if (count < 0) throw IOException("Receiver ended its stream")
                    parser.append(buffer, count); continue
                }
                val bytes = if (frame.encrypted) tls.decrypt(frame.payload) else frame.payload
                val payload = assembler.offer(frame, bytes) ?: continue
                val type = ((payload[0].toInt() and 255) shl 8) or (payload[1].toInt() and 255)
                return Message(frame.channel, type, payload.copyOfRange(2, payload.size), frame.messageType == Frames.MESSAGE_CONTROL)
            }
        }
        fun send(channel: Int, type: Int, body: ByteArray, encrypted: Boolean = true, control: Boolean = false) {
            Frames.writeMessage(socket.getOutputStream(), channel, encrypted,
                if (control) Frames.MESSAGE_CONTROL else Frames.MESSAGE_SPECIFIC,
                byteArrayOf((type ushr 8).toByte(), type.toByte()) + body, tls::encrypt)
            socket.getOutputStream().flush()
        }
        fun negotiate() {
            val version = read()
            assertEquals(1, version.type)
            assertArrayEquals(byteArrayOf(0, 1, 0, 2), version.body)
            send(0, 2, byteArrayOf(0, 1, 0, 7, 0, 0), encrypted = false)
            while (!tls.handshakeComplete) {
                val incoming = read()
                assertEquals(3, incoming.type)
                for (record in tls.pumpHandshake(incoming.body)) send(0, 3, record, encrypted = false)
            }
            val auth = read()
            assertEquals(4, auth.type)
            assertEquals(0, Protobuf.readInt32Field(auth.body, 1))
        }
    }
    private fun v(field: Int, value: Int) = Protobuf.varintField(field, value.toLong())

    @Test(timeout = 10000) fun `waits for a starting server then sends one version request on the real session`() {
        val identity = SelfSignedCert.generate("Generated server startup test")
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val port = ServerSocket(0, 1, address).use { it.localPort }
        val waiting = CountDownLatch(1)
        val failure = ArrayBlockingQueue<Exception>(1)
        val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false,
            object : LoopbackAutoReceiver.Listener {
                override fun onStatus(message: String) { if (message.startsWith("Waiting up to")) waiting.countDown() }
                override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) { error("No video") }
                override fun onError(error: Exception) { failure.offer(error) }
                override fun onEnded() {}
            }, port, serverWaitMs = 4000)
        try {
            receiver.start()
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            ServerSocket(port, 1, address).use { server ->
                server.soTimeout = 4000
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val bytes = ByteArray(10)
                    java.io.DataInputStream(socket.getInputStream()).readFully(bytes)
                    assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 1, 0, 2), bytes)
                    // No throwaway readiness probe: this first accepted socket carries negotiation.
                }
                assertTrue(failure.poll(2, TimeUnit.SECONDS)!!.message.orEmpty().contains("txBytes=10, txFrames=1"))
                server.soTimeout = 250
                assertThrows(java.net.SocketTimeoutException::class.java) { server.accept().close() }
            }
        } finally { receiver.close() }
    }

    @Test(timeout = 10000) fun `missing server gets bounded actionable failure without transmitting a handshake`() {
        val identity = SelfSignedCert.generate("Generated absent server test")
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val port = ServerSocket(0, 1, address).use { it.localPort }
        val failure = ArrayBlockingQueue<Exception>(1)
        val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false,
            object : LoopbackAutoReceiver.Listener {
                override fun onStatus(message: String) {}
                override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) { error("Absent server") }
                override fun onError(error: Exception) { failure.offer(error) }
                override fun onEnded() {}
            }, port, serverWaitMs = 100)
        try {
            receiver.start()
            val error = failure.poll(3, TimeUnit.SECONDS)!!
            assertTrue(error.message.orEmpty().contains("Start head unit server"))
            assertTrue(error.message.orEmpty().contains("txBytes=0, txFrames=0"))
        } finally { receiver.close() }
    }

    @Test(timeout = 10000) fun `stop during server wait prevents any later connection or failure callback`() {
        val identity = SelfSignedCert.generate("Generated cancelled server wait test")
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val port = ServerSocket(0, 1, address).use { it.localPort }
        val waiting = CountDownLatch(1)
        val failure = ArrayBlockingQueue<Exception>(1)
        val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false,
            object : LoopbackAutoReceiver.Listener {
                override fun onStatus(message: String) { if (message.startsWith("Waiting up to")) waiting.countDown() }
                override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) { error("Cancelled") }
                override fun onError(error: Exception) { failure.offer(error) }
                override fun onEnded() {}
            }, port)
        try {
            receiver.start()
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            receiver.close()
            ServerSocket(port, 1, address).use { server ->
                server.soTimeout = 300
                assertThrows(java.net.SocketTimeoutException::class.java) { server.accept().close() }
            }
            assertTrue(failure.isEmpty())
        } finally { receiver.close() }
    }

    @Test(timeout = 10000) fun `silent TCP server gets exactly one compatibility request and an explicit timeout`() {
        val identity = SelfSignedCert.generate("Generated silent peer test identity")
        val failure = ArrayBlockingQueue<Exception>(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            server.soTimeout = 3000
            val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false,
                object : LoopbackAutoReceiver.Listener {
                    override fun onStatus(message: String) { events += message }
                    override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) { error("Silent peer cannot send video") }
                    override fun onError(error: Exception) { failure.offer(error) }
                    override fun onEnded() {}
                }, server.localPort, versionTimeoutMs = 300)
            try {
                receiver.start()
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val request = ByteArray(10)
                    java.io.DataInputStream(socket.getInputStream()).readFully(request)
                    // Golden wire fixture, independently of Frames.Parser on the receiving side.
                    assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 1, 0, 2), request)
                    assertEquals("No version retries on the same TCP connection", -1, socket.getInputStream().read())
                }
                val error = failure.poll(2, TimeUnit.SECONDS)!!
                assertTrue(error.message.orEmpty().contains("No complete Android Auto version reply"))
                assertTrue(error.message.orEmpty().contains("rxBytes=0, rxFrames=0, txBytes=10, txFrames=1"))
                assertTrue(events.any { it.contains("socket connected") })
                assertTrue(events.any { it.contains("Version request sent") })
            } finally { receiver.close() }
        }
    }

    @Test(timeout = 10000) fun `partial version reply is retained and distinguished from a silent peer`() {
        val identity = SelfSignedCert.generate("Generated partial peer test identity")
        val failure = ArrayBlockingQueue<Exception>(1)
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            server.soTimeout = 3000
            val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false,
                object : LoopbackAutoReceiver.Listener {
                    override fun onStatus(message: String) {}
                    override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) { error("No complete version") }
                    override fun onError(error: Exception) { failure.offer(error) }
                    override fun onEnded() {}
                }, server.localPort, versionTimeoutMs = 300)
            try {
                receiver.start()
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    java.io.DataInputStream(socket.getInputStream()).readFully(ByteArray(10))
                    socket.getOutputStream().write(byteArrayOf(0, 3, 0, 8, 0, 2, 0))
                    socket.getOutputStream().flush()
                    assertEquals(-1, socket.getInputStream().read())
                }
                assertTrue(failure.poll(2, TimeUnit.SECONDS)!!.message.orEmpty().contains("rxBytes=7, rxFrames=0"))
            } finally { receiver.close() }
        }
    }

    @Test(timeout = 20000) fun `loopback negotiates real TLS and relays fragmented video and touch then stops cleanly`() {
        val identity = SelfSignedCert.generate("Generated protocol test identity")
        val phoneIdentity = SelfSignedCert.generate("Generated simulated phone identity")
        val failure = AtomicReference<Throwable?>()
        val frames = ArrayBlockingQueue<ByteArray>(4)
        val audio = ArrayBlockingQueue<ByteArray>(4)
        val receiverReady = CountDownLatch(1)
        val peerDone = CountDownLatch(1)
        val video = ByteArray(50_000) { (it * 17).toByte() } // Synthetic payload, not a decoder proof.
        val config = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
        val listener = object : LoopbackAutoReceiver.Listener {
            override fun onStatus(message: String) {}
            override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) { frames.add(data) }
            override fun onSystemAudio(pcm: ByteArray) { audio.add(pcm) }
            override fun onError(error: Exception) { failure.compareAndSet(null, error) }
            override fun onEnded() { peerDone.countDown() }
        }
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false, listener, server.localPort)
            val peerThread = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 6000
                        val tls = PhoneTls(phoneIdentity.keyStore, SelfSignedCert.PASSWORD)
                        val peer = Peer(socket, tls)
                        peer.negotiate()
                        peer.send(0, 5, Protobuf.stringField(4, "Fixture") + Protobuf.stringField(5, "Test"))
                        val discovery = peer.read()
                        assertEquals(6, discovery.type)
                        assertEquals(800 to 480, ServiceDiscovery.findVideoService(discovery.body)!!.configs.single().pixelSize())
                        // A self-mode phone needs a SYSTEM endpoint and an explicit motorcycle
                        // identity before it can omit the head-unit microphone.
                        val sound = ServiceDiscovery.findAudioServices(discovery.body).single()
                        assertEquals(2, sound.streamType)
                        assertEquals(16000, sound.configs.single().sampleRate)
                        val info = Wire.fields(Wire.bytes(Wire.fields(discovery.body), 17)!!)
                        assertEquals(3L, Wire.varint(info, 9))
                        for (channel in listOf(2, 3, sound.serviceId)) {
                            peer.send(channel, 7, v(1, 0) + v(2, channel), control = true)
                            val opened = peer.read()
                            assertEquals(channel, opened.channel); assertEquals(8, opened.type); assertTrue(opened.control)
                        }
                        peer.send(sound.serviceId, 0x8000, v(1, 1))
                        assertEquals(0x8003, peer.read().type)
                        peer.send(sound.serviceId, 0x8001, v(1, 21) + v(2, 0))
                        peer.send(sound.serviceId, 0, ByteArray(8) + byteArrayOf(1, 2, 3, 4))
                        val soundAck = peer.read()
                        assertEquals(sound.serviceId, soundAck.channel)
                        assertEquals(0x8004, soundAck.type)
                        assertEquals(21, Protobuf.readInt32Field(soundAck.body, 1))
                        peer.send(3, 0x8002, byteArrayOf())
                        assertEquals(0x8003, peer.read().type)
                        peer.send(2, 0x8000, v(1, 3))
                        assertEquals(0x8003, peer.read().type)
                        assertEquals(0x8008, peer.read().type)
                        peer.send(2, 0x8001, v(1, 42) + v(2, 0))
                        peer.send(2, 1, config)
                        peer.send(2, 0, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 9) + video)
                        val ack = peer.read()
                        assertEquals(0x8004, ack.type); assertEquals(42, Protobuf.readInt32Field(ack.body, 1))
                        receiverReady.countDown()
                        for (action in listOf(0, 1)) {
                            val touch = peer.read()
                            assertEquals(3, touch.channel); assertEquals(0x8001, touch.type)
                            val nested = Wire.fields(Wire.bytes(Wire.fields(touch.body), 3)!!)
                            assertEquals(action.toLong(), Wire.varint(nested, 3))
                        }
                        peer.send(0, 15, v(1, 1))
                        assertEquals(16, peer.read().type)
                        assertEquals(-1, socket.getInputStream().read())
                    }
                } catch (error: Throwable) { failure.compareAndSet(null, error); receiverReady.countDown() }
                finally { peerDone.countDown() }
            }.apply { isDaemon = true; start() }
            try {
                receiver.start()
                assertTrue("Negotiation finished", receiverReady.await(10, TimeUnit.SECONDS))
                failure.get()?.let { throw AssertionError("Phone peer failed", it) }
                receiver.touch(1, 0, 0, listOf(AutoReceiverProtocol.Pointer(0, 400, 240)))
                receiver.touch(2, 1, 0, listOf(AutoReceiverProtocol.Pointer(0, 400, 240)))
                assertArrayEquals(config, frames.poll(2, TimeUnit.SECONDS))
                assertArrayEquals(video, frames.poll(2, TimeUnit.SECONDS))
                assertArrayEquals(byteArrayOf(1, 2, 3, 4), audio.poll(2, TimeUnit.SECONDS))
                peerThread.join(8000)
                assertFalse("Peer retired", peerThread.isAlive)
                failure.get()?.let { throw AssertionError("Loopback session failed", it) }
            } finally { receiver.close() }
        }
    }

    @Test(timeout = 15000) fun `EOF after service discovery names the last message and setup stage`() {
        val identity = SelfSignedCert.generate("Generated post-discovery EOF test")
        val failure = ArrayBlockingQueue<Exception>(1)
        val peerFailure = AtomicReference<Throwable?>()
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false,
                object : LoopbackAutoReceiver.Listener {
                    override fun onStatus(message: String) {}
                    override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) { error("Video after EOF") }
                    override fun onError(error: Exception) { failure.offer(error) }
                    override fun onEnded() {}
                }, server.localPort)
            val peerThread = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val peer = Peer(socket, PhoneTls(identity.keyStore, SelfSignedCert.PASSWORD))
                        peer.negotiate()
                        peer.send(0, 5, byteArrayOf())
                        assertEquals(6, peer.read().type)
                    }
                } catch (error: Throwable) { peerFailure.set(error) }
            }.apply { isDaemon = true; start() }
            try {
                receiver.start()
                val error = failure.poll(8, TimeUnit.SECONDS)!!
                assertTrue(error.message.orEmpty().contains("waiting for Android Auto channels and video"))
                assertTrue(error.message.orEmpty().contains("last RX channel=0 type=0x0005 bytes=0 encrypted=true"))
                peerThread.join(5000)
                assertFalse(peerThread.isAlive)
                peerFailure.get()?.let { throw AssertionError("EOF peer failed", it) }
            } finally { receiver.close() }
        }
    }

    @Test(timeout = 15000) fun `certificate rejection ends the session before discovery or video`() {
        val identity = SelfSignedCert.generate("Generated rejection test identity")
        val rejected = ArrayBlockingQueue<Exception>(1)
        val peerFailure = AtomicReference<Throwable?>()
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false,
                object : LoopbackAutoReceiver.Listener {
                    override fun onStatus(message: String) {}
                    override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) { error("Video after rejected authentication") }
                    override fun onError(error: Exception) { rejected.offer(error) }
                    override fun onEnded() {}
                }, server.localPort)
            val peer = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        Peer(socket, PhoneTls(identity.keyStore, SelfSignedCert.PASSWORD)).apply {
                            negotiate()
                            send(0, 4, v(1, -3), encrypted = false)
                        }
                        assertEquals(-1, socket.getInputStream().read())
                    }
                } catch (error: Throwable) { peerFailure.set(error) }
            }.apply { isDaemon = true; start() }
            try {
                receiver.start()
                assertTrue(rejected.poll(7, TimeUnit.SECONDS)?.message.orEmpty().contains("certificate"))
                peer.join(6000)
                assertFalse(peer.isAlive)
                peerFailure.get()?.let { throw AssertionError("Rejection peer failed", it) }
            } finally { receiver.close() }
        }
    }

    @Test(timeout = 10000) fun `close during startup releases the local socket without reporting a crash`() {
        val identity = SelfSignedCert.generate("Generated cancellation test identity")
        val failure = AtomicReference<Exception?>()
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            server.soTimeout = 3000
            val receiver = LoopbackAutoReceiver(identity.keyStore, SelfSignedCert.PASSWORD, false,
                object : LoopbackAutoReceiver.Listener {
                    override fun onStatus(message: String) {}
                    override fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean) {}
                    override fun onError(error: Exception) { failure.set(error) }
                    override fun onEnded() {}
                }, server.localPort)
            receiver.start()
            server.accept().use { socket ->
                socket.soTimeout = 3000
                // Drain the version request before interrupting the pending version/TLS stage.
                val bytes = ByteArray(10)
                var count = 0
                while (count < bytes.size) count += socket.getInputStream().read(bytes, count, bytes.size - count)
                receiver.close()
                assertEquals(-1, socket.getInputStream().read())
            }
            assertNull(failure.get())
        }
    }
}
