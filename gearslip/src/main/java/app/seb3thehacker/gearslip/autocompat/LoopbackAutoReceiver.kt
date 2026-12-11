/* SPDX-License-Identifier: AGPL-3.0-only */
package app.seb3thehacker.gearslip.autocompat

import app.seb3thehacker.gearslip.Frames
import app.seb3thehacker.gearslip.PhoneTls
import app.seb3thehacker.gearslip.Protobuf
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Connects only to this phone's explicitly started Android Auto head-unit server. */
internal class LoopbackAutoReceiver(
    private val keyStore: KeyStore,
    private val password: CharArray,
    private val night: Boolean,
    private val listener: Listener,
    private val port: Int = 5277,
    private val versionTimeoutMs: Long = 15000,
    private val serverWaitMs: Long = 30000,
) : Closeable {
    init { require(port in 1..65535 && versionTimeoutMs in 50..60000 && serverWaitMs in 0..60000) }
    interface Listener {
        fun onStatus(message: String)
        fun onVideo(data: ByteArray, timestampUs: Long, config: Boolean)
        fun onSystemAudio(pcm: ByteArray) {}
        fun onError(error: Exception)
        fun onEnded()
    }
    private val closed = AtomicBoolean()
    private val started = AtomicBoolean()
    private val commands = ArrayBlockingQueue<(AutoReceiverProtocol) -> AutoReceiverProtocol.Reply?>(128)
    @Volatile private var socket: Socket? = null
    private var worker: Thread? = null

    fun start() {
        check(started.compareAndSet(false, true)) { "Receiver already started" }
        worker = Thread(::run, "gearslip-aa-receiver").apply { isDaemon = true; start() }
    }

    fun touch(timestampNs: Long, action: Int, index: Int, points: List<AutoReceiverProtocol.Pointer>) {
        if (closed.get()) return
        val snapshot = points.toList()
        val accepted = commands.offer { protocol -> protocol.touch(timestampNs, action, index, snapshot) }
        if (!accepted && action != 2) {
            // Never silently lose a release and leave Android Auto with a stuck finger.
            fail(IOException("Android Auto input queue is full; reconnect the preview"))
        }
    }

    private fun run() {
        var phase = "connecting to the local head-unit server"
        var rxBytes = 0L
        var rxFrames = 0L
        var txBytes = 0L
        var txFrames = 0L
        var lastMessage = "none"
        var diagnosticMessages = 0
        try {
            if (closed.get()) return
            listener.onStatus("Connecting to Android Auto on this phone")
            val connection = connectToServer()
            connection.tcpNoDelay = true
            connection.soTimeout = 100
            val input = connection.getInputStream()
            val socketOutput = connection.getOutputStream()
            val output = object : OutputStream() {
                override fun write(value: Int) { socketOutput.write(value); txBytes++ }
                override fun write(data: ByteArray, offset: Int, length: Int) {
                    socketOutput.write(data, offset, length); txBytes += length
                }
                override fun flush() = socketOutput.flush()
            }
            phase = "waiting for the Android Auto version reply"
            listener.onStatus("Local head-unit server socket connected; offering compatibility version 1.2")
            val parser = Frames.Parser()
            val assembler = Frames.Assembler()
            val tls = PhoneTls(keyStore, password, clientMode = true)
            var state = 0 // version, TLS, authenticated
            var receivedVideo = false
            var peerExit = false
            val protocol = AutoReceiverProtocol(night, { data, timestamp, config ->
                listener.onVideo(data, timestamp, config)
                if (!config) receivedVideo = true
            }, listener::onStatus, { peerExit = true }, listener::onSystemAudio)
            var deadline = now() + versionTimeoutMs
            var nextDiagnostic = now() + 5000
            fun send(channel: Int, type: Int, body: ByteArray = byteArrayOf(), encrypted: Boolean = true,
                     control: Boolean = false) {
                val message = byteArrayOf((type ushr 8).toByte(), type.toByte()) + body
                txFrames += Frames.writeMessage(output, channel, encrypted,
                    if (control) Frames.MESSAGE_CONTROL else Frames.MESSAGE_SPECIFIC, message, tls::encrypt)
                output.flush()
                if (encrypted && type !in setOf(0, 1, 0x8004) && diagnosticMessages++ < 64)
                    listener.onStatus("TX channel=$channel type=0x${type.toString(16).padStart(4, '0')} bytes=${body.size}")
            }
            fun authenticateIfReady() {
                if (state == 1 && tls.handshakeComplete) {
                    send(0, 4, Protobuf.varintField(1, 0), encrypted = false)
                    state = 2; phase = "waiting for Android Auto service discovery"
                    deadline = now() + 60000
                    listener.onStatus("Local Android Auto TLS ready; approve any Android Auto setup on the phone")
                }
            }
            // Known legacy receiver profile; do not infer a head-unit offer from our phone-side ceiling.
            // Send once: duplicate TCP version requests can wedge the developer head-unit server.
            send(0, 1, byteArrayOf(0, 1, 0, 2), encrypted = false)
            listener.onStatus("Version request sent; waiting for Android Auto's reply")
            val buffer = ByteArray(32768)
            while (!closed.get()) {
                if (!receivedVideo && now() >= deadline) {
                    if (state == 0) throw IOException("No complete Android Auto version reply within ${versionTimeoutMs / 1000.0}s. " +
                        "Stop and restart Android Auto's head unit server, then reconnect. " +
                        "If it persists, check Android Auto's initial setup and system permissions.")
                    throw IOException("Timed out $phase")
                }
                if (state == 0 && now() >= nextDiagnostic) {
                    listener.onStatus("Still waiting for version reply: rxBytes=$rxBytes, rxFrames=$rxFrames; one request sent")
                    nextDiagnostic = now() + 5000
                }
                if (state == 2) {
                    repeat(128) {
                        commands.poll()?.invoke(protocol)?.let { send(it.channel, it.type, it.body, control = it.control) }
                    }
                }
                val count = try { input.read(buffer) } catch (_: SocketTimeoutException) { continue }
                if (count < 0) throw EOFException("Android Auto closed its local connection")
                rxBytes += count
                parser.append(buffer, count)
                while (true) {
                    val frame = parser.next() ?: break
                    rxFrames++
                    if (frame.messageType == Frames.MESSAGE_CONTROL && frame.frameType != Frames.TYPE_BULK)
                        throw IOException("Fragmented Android Auto channel control message")
                    if (frame.encrypted && state != 2) throw IOException("Encrypted Android Auto message before TLS completed")
                    val plain = if (frame.encrypted) tls.decrypt(frame.payload) else frame.payload
                    // A complete TLS control/empty record need not contain an AAP message.
                    if (frame.encrypted && plain.isEmpty()) continue
                    val message = assembler.offer(frame, plain) ?: continue
                    if (message.size < 2) throw IOException("Short Android Auto message")
                    val type = ((message[0].toInt() and 255) shl 8) or (message[1].toInt() and 255)
                    val body = message.copyOfRange(2, message.size)
                    lastMessage = "channel=${frame.channel} type=0x${type.toString(16).padStart(4, '0')} bytes=${body.size} encrypted=${frame.encrypted}"
                    if (frame.encrypted && type !in setOf(0, 1) && diagnosticMessages++ < 64)
                        listener.onStatus("RX $lastMessage")
                    when {
                        state == 0 && frame.channel == 0 && type == 2 && !frame.encrypted -> {
                            if (body.size < 6 || u16(body, 0) < 1 || u16(body, 4) == 65535)
                                throw IOException("Android Auto rejected version negotiation")
                            listener.onStatus("Android Auto version reply ${u16(body, 0)}.${u16(body, 2)}, status=${u16(body, 4)}")
                            state = 1; phase = "negotiating local Android Auto TLS"; deadline = now() + 15000
                            listener.onStatus("Negotiating the local Android Auto session")
                            for (record in tls.pumpHandshake(null)) send(0, 3, record, encrypted = false)
                            authenticateIfReady()
                        }
                        state == 1 && frame.channel == 0 && type == 3 && !frame.encrypted -> {
                            for (record in tls.pumpHandshake(body)) send(0, 3, record, encrypted = false)
                            authenticateIfReady()
                        }
                        state == 2 && frame.channel == 0 && type == 4 && !frame.encrypted -> {
                            if (Protobuf.readInt32Field(body, 1) != 0) throw IOException("Android Auto rejected the receiver certificate")
                        }
                        state == 2 && frame.encrypted -> {
                            if (frame.channel == 0 && type == 5) phase = "waiting for Android Auto channels and video"
                            for (reply in protocol.receive(frame.channel, type, body))
                                send(reply.channel, reply.type, reply.body, control = reply.control)
                            if (peerExit) { listener.onEnded(); return }
                        }
                        else -> throw IOException("Unexpected Android Auto message during $phase")
                    }
                }
            }
        } catch (error: Exception) {
            if (!closed.get()) fail(IOException("$phase: ${error.message} " +
                "(rxBytes=$rxBytes, rxFrames=$rxFrames, txBytes=$txBytes, txFrames=$txFrames; last RX $lastMessage)", error))
        } finally { close() }
    }

    private fun fail(error: Exception) {
        if (closed.compareAndSet(false, true)) {
            runCatching { socket?.close() }
            commands.clear()
            listener.onError(error)
        }
    }

    /** Retry only refused TCP connects, before any version/TLS bytes have been sent.
     * Never probe a ready listener with a throwaway connection or replay a handshake. */
    private fun connectToServer(): Socket {
        val deadline = now() + serverWaitMs
        val address = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port)
        var announcedWait = false
        while (!closed.get()) {
            val connection = Socket()
            socket = connection
            try {
                if (closed.get()) throw IOException("Android Auto connection cancelled")
                connection.connect(address, 5000)
                return connection
            } catch (error: ConnectException) {
                runCatching { connection.close() }
                if (closed.get()) throw error
                val remaining = deadline - now()
                if (remaining <= 0) throw IOException(
                    "Android Auto's head-unit server is unavailable. Open Android Auto settings and choose " +
                        "Start head unit server, then connect again. Gearslip cannot enable Google's server itself.", error)
                if (!announcedWait) {
                    listener.onStatus("Waiting up to ${serverWaitMs / 1000}s for Android Auto's head-unit server. " +
                        "Start it in Android Auto settings; Stop cancels this wait.")
                    announcedWait = true
                }
                Thread.sleep(minOf(1000L, remaining))
            } catch (error: Exception) {
                runCatching { connection.close() }
                throw error
            }
        }
        throw IOException("Android Auto connection cancelled")
    }
    override fun close() {
        closed.set(true)
        runCatching { socket?.close() }
        commands.clear()
        if (worker != Thread.currentThread()) worker?.interrupt()
    }
    private fun now() = System.nanoTime() / 1_000_000
    private fun u16(data: ByteArray, offset: Int) = ((data[offset].toInt() and 255) shl 8) or (data[offset + 1].toInt() and 255)
}
