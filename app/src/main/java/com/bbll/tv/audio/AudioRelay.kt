package com.bbll.tv.audio

import android.content.Context
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 把播放器解码后的 PCM 通过 UDP 推到局域网里的接收端（Mac 上的 tv-audio），
 * 同时用接收端回报的“正在出声的采样位置”反推整条音频链路的延迟。
 *
 * 延迟 = 电视写入的采样数 − 接收端正在出声的采样数（两者同一条流、同一 session）。
 * 这样不需要对时，也自然把网络、接收端缓冲、蓝牙传输全算进去。
 *
 * 协议（大端）：
 *   头部 16 字节：magic(u16) version(u8) type(u8) session(u32) seq(u32) reserved(u32)
 *   AUDIO：u64 起始采样序号 + u32 采样率 + u8 声道 + u8 格式(1=PCM16LE) + u16 保留 + PCM
 *   PING ：u64 t0（电视单调时钟微秒）
 *   PONG ：u64 t0, u64 t1, u64 t2, u64 出声采样, u32 采样率,
 *          u32 输出延迟微秒, u32 预缓冲微秒, u8 状态(1=播放), u8×3 保留
 *   CONTROL：u8 命令（1=flush，2=pause，3=play）
 */
object AudioRelay {

    private const val TAG = "BBLL-RELAY"

    const val DISCOVERY_PORT = 54320
    const val AUDIO_PORT = 54321

    private const val MAGIC = 0xBB7A
    private const val VERSION = 1

    private const val TYPE_AUDIO = 1
    private const val TYPE_PING = 2
    private const val TYPE_PONG = 3
    private const val TYPE_CONTROL = 4

    private const val CMD_FLUSH = 1
    private const val CMD_PAUSE = 2
    private const val CMD_PLAY = 3

    private const val PING_INTERVAL_MS = 800L
    private const val CONNECT_TIMEOUT_MS = 3_000L
    private const val DEFAULT_LATENCY_US = 200_000L
    private const val MAX_LATENCY_US = 1_200_000L

    // ------------------------------------------------------------ 对外状态

    @Volatile
    var active = false
        private set

    /** 当前播放器用的 AudioSink，提供写入采样数。 */
    @Volatile
    var sink: RelayAudioSink? = null

    @Volatile
    private var receiverName = ""

    private val connected = AtomicBoolean(false)
    private val rttUs = AtomicLong(-1)
    private val latencyUs = AtomicLong(DEFAULT_LATENCY_US)
    private val receiverPlaying = AtomicBoolean(false)
    private val lastPongAt = AtomicLong(0)
    private val lastAudioErrorAt = AtomicLong(0)
    private val measured = AtomicBoolean(false)
    private val pongCount = AtomicInteger(0)
    private val pcmCount = AtomicInteger(0)

    private val session = AtomicInteger((System.nanoTime() and 0x7fffffff).toInt())

    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    private var target: InetSocketAddress? = null

    private var receiverThread: Thread? = null
    private var pingThread: Thread? = null

    @Volatile
    private var appContext: Context? = null
    private val sendLock = Any()

    data class Receiver(val ip: String, val name: String, val port: Int)

    // ------------------------------------------------------------ 生命周期

    /** 按已保存的接收端启动；一分钟内探测过就不重复探测。 */
    fun prepare(context: Context): Boolean {
        appContext = context.applicationContext
        if (active) return true
        if (!RelaySettings.enabled(context)) return false
        val ip = RelaySettings.receiverIp(context) ?: return false
        val port = RelaySettings.receiverPort(context)
        receiverName = RelaySettings.receiverName(context)
        latencyUs.set(RelaySettings.lastLatencyUs(context).takeIf { it > 0 } ?: DEFAULT_LATENCY_US)
        if (!start(ip, port)) {
            Log.w(TAG, "接收端没有响应：$ip:$port")
            return false
        }
        return true
    }

    /** 打开 socket、启动收发线程，并同步发一个 PING 等接收端回话。 */
    private fun start(ip: String, port: Int): Boolean {
        stop()
        return try {
            val address = InetAddress.getByName(ip)
            val sock = DatagramSocket()
            sock.soTimeout = 1000
            socket = sock
            target = InetSocketAddress(address, port)
            connected.set(false)
            lastPongAt.set(0)
            rttUs.set(-1)
            measured.set(false)
            active = true

            val latch = CountDownLatch(1)
            receiverThread = Thread({ receiveLoop(sock, latch) }, "bbll-relay-rx").apply {
                isDaemon = true
                start()
            }
            pingThread = Thread({ pingLoop(sock) }, "bbll-relay-ping").apply {
                isDaemon = true
                start()
            }
            sendPing(sock)
            val ok = latch.await(900, TimeUnit.MILLISECONDS)
            if (!ok) {
                stop()
                return false
            }
            Log.i(TAG, "接收端在线：$ip:$port，初始延迟 ${latencyUs.get() / 1000}ms")
            true
        } catch (e: Exception) {
            Log.w(TAG, "启动失败：${e.message}")
            stop()
            false
        }
    }

    fun stop() {
        val ctx = appContext
        if (ctx != null && active && measured.get() && latencyUs.get() > 0) {
            RelaySettings.setLastLatencyUs(ctx, latencyUs.get())
        }
        active = false
        runCatching { socket?.close() }
        socket = null
        target = null
        receiverThread?.interrupt()
        pingThread?.interrupt()
        receiverThread = null
        pingThread = null
        connected.set(false)
        receiverPlaying.set(false)
        sink = null
    }

    fun attachSink(s: RelayAudioSink) {
        sink = s
    }

    fun detachSink(s: RelayAudioSink) {
        if (sink === s) sink = null
    }

    // ------------------------------------------------------------ 延迟

    /** 预估的“电视写入 → 耳机出声”总延迟（含手动微调）。 */
    fun totalLatencyUs(context: Context): Long {
        val trim = RelaySettings.trimMs(context) * 1000L
        return (latencyUs.get() + trim).coerceIn(0, MAX_LATENCY_US)
    }

    fun status(context: Context): String {
        if (!active) return ""
        val name = receiverName.ifBlank { RelaySettings.receiverName(context) }
        return if (connected.get()) {
            "$name · 延迟 ${totalLatencyUs(context) / 1000}ms"
        } else {
            "等待接收端 $name…"
        }
    }

    fun lastLatencyMs(context: Context): Int = totalLatencyUs(context).toInt() / 1000

    private fun onPong(pong: Pong) {
        if (pong.session != session.get()) return
        val now = System.nanoTime() / 1000
        val rtt = (now - pong.t0).coerceAtLeast(0)
        rttUs.set(rtt)
        lastPongAt.set(now)
        val first = connected.compareAndSet(false, true)
        val wasPlaying = receiverPlaying.getAndSet(pong.playing)
        val justResumed = pong.playing && !wasPlaying

        if (first || latencyUs.get() <= 0) {
            // 还没开始测：用接收端自报的输出延迟 + 预缓冲 + 单程网络做初值
            val seed = rtt / 2 + pong.outLatencyUs + pong.prebufferUs
            if (seed in 20_000..MAX_LATENCY_US) latencyUs.set(seed)
        }

        val s = sink ?: return
        if (!pong.playing || pong.playedSamples < 0) return
        val rate = pong.sampleRate
        if (rate <= 0) return
        val written = s.writtenSamples
        val backlog = written - pong.playedSamples
        if (backlog <= 0) return
        val sampleUs = backlog * 1_000_000L / rate
        if (sampleUs !in 0..MAX_LATENCY_US) return

        val current = latencyUs.get()
        // 刚恢复出声（暂停/seek 后）直接采用测量值，否则慢速收敛避免画面丢帧
        // 明显变好（修剪缓冲）立刻跟；明显变差（网络积压）也要跟，否则声音会越拖越晚；
        // 小抖动才慢慢收敛，避免画面反复微调。
        val delta = kotlin.math.abs(sampleUs - current)
        val jump = sampleUs < current - 150_000 ||
            sampleUs > current + 250_000 ||
            (justResumed && delta > 100_000)
        val next = if (jump && sampleUs in 20_000..900_000) {
            sampleUs
        } else {
            val diff = (sampleUs - current).coerceIn(-40_000L, 40_000L)
            current + diff * 35 / 100
        }
        latencyUs.set(next.coerceIn(10_000L, MAX_LATENCY_US))
        measured.set(true)
        if (pongCount.incrementAndGet() % 8 == 0) {
            Log.d(
                TAG,
                "测速：写入 ${written} 出声 ${pong.playedSamples} " +
                    "本次 ${sampleUs / 1000}ms 平滑 ${latencyUs.get() / 1000}ms " +
                    "rtt ${rtt / 1000}ms 接收端输出 ${pong.outLatencyUs / 1000}ms",
            )
        }
    }

    // ------------------------------------------------------------ 发送

    private fun currentSession(): Int = session.get()

    /** 新的一段播放（起播 / seek / 换清晰度）：接收端会清空旧缓冲。 */
    fun newSession(): Int {
        val value = session.incrementAndGet()
        sendControl(CMD_FLUSH)
        return value
    }

    fun sendPcm(
        data: ByteArray,
        offset: Int,
        length: Int,
        sampleRate: Int,
        channels: Int,
        streamSample: Long,
    ) {
        val sock = socket ?: return
        val dest = target ?: return
        if (!active || length <= 0) return
        val payload = 16 + length
        val header = 16
        val buffer = ByteBuffer.allocate(header + payload).order(ByteOrder.BIG_ENDIAN)
        buffer.putShort(MAGIC.toShort())
        buffer.put(VERSION.toByte())
        buffer.put(TYPE_AUDIO.toByte())
        buffer.putInt(currentSession())
        buffer.putInt(0)
        buffer.putInt(0)
        buffer.putLong(streamSample)
        buffer.putInt(sampleRate)
        buffer.put(channels.toByte())
        buffer.put(1)
        buffer.putShort(0)
        buffer.put(data, offset, length)
        val sent = runCatching {
            synchronized(sendLock) { sock.send(DatagramPacket(buffer.array(), buffer.limit(), dest)) }
        }
        if (sent.isSuccess && pcmCount.incrementAndGet() % 100 == 1) {
            Log.d(TAG, "已发送 ${pcmCount.get()} 包 sample=$streamSample ${sampleRate}Hz")
        }
        sent.onFailure {
            val now = System.nanoTime() / 1000
            if (now - lastAudioErrorAt.get() > 5_000_000) {
                lastAudioErrorAt.set(now)
                Log.w(TAG, "发送失败：${it.message}")
            }
        }
    }

    fun sendControl(cmd: Int) {
        val sock = socket ?: return
        val dest = target ?: return
        val buffer = ByteBuffer.allocate(17).order(ByteOrder.BIG_ENDIAN)
        buffer.putShort(MAGIC.toShort())
        buffer.put(VERSION.toByte())
        buffer.put(TYPE_CONTROL.toByte())
        buffer.putInt(currentSession())
        buffer.putInt(0)
        buffer.putInt(0)
        buffer.put(cmd.toByte())
        runCatching {
            synchronized(sendLock) { sock.send(DatagramPacket(buffer.array(), buffer.limit(), dest)) }
        }
    }

    fun pausePlayback() = sendControl(CMD_PAUSE)
    fun resumePlayback() = sendControl(CMD_PLAY)

    private fun sendPing(sock: DatagramSocket) {
        val dest = target ?: return
        val buffer = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        buffer.putShort(MAGIC.toShort())
        buffer.put(VERSION.toByte())
        buffer.put(TYPE_PING.toByte())
        buffer.putInt(currentSession())
        buffer.putInt(0)
        buffer.putInt(0)
        buffer.putLong(System.nanoTime() / 1000)
        runCatching {
            synchronized(sendLock) { sock.send(DatagramPacket(buffer.array(), buffer.limit(), dest)) }
        }
    }

    // ------------------------------------------------------------ 收

    private data class Pong(
        val session: Int,
        val t0: Long,
        val sampleRate: Int,
        val playedSamples: Long,
        val outLatencyUs: Long,
        val prebufferUs: Long,
        val playing: Boolean,
    )

    private fun receiveLoop(sock: DatagramSocket, latch: CountDownLatch) {
        val buffer = ByteArray(2048)
        while (!sock.isClosed) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                sock.receive(packet)
                val bb = ByteBuffer.wrap(packet.data, 0, packet.length).order(ByteOrder.BIG_ENDIAN)
                if (packet.length < 16) continue
                val magic = bb.short.toInt() and 0xffff
                if (magic != MAGIC) continue
                val version = bb.get().toInt()
                if (version != VERSION) continue
                val type = bb.get().toInt()
                val session = bb.getInt()
                bb.getInt() // seq
                bb.getInt() // reserved
                when (type) {
                    TYPE_PONG -> {
                        if (packet.length < 16 + 48) continue
                        val t0 = bb.long
                        bb.long  // t1
                        bb.long  // t2
                        val played = bb.long
                        val rate = bb.int
                        val outLatency = (bb.int.toLong() and 0xffffffffL)
                        val prebuffer = (bb.int.toLong() and 0xffffffffL)
                        val state = bb.get().toInt()
                        onPong(
                            Pong(
                                session = session,
                                t0 = t0,
                                sampleRate = rate,
                                playedSamples = played,
                                outLatencyUs = outLatency,
                                prebufferUs = prebuffer,
                                playing = state == 1,
                            )
                        )
                        latch.countDown()
                    }
                }
            } catch (e: java.net.SocketTimeoutException) {
                // 超时只是让我们能检查 sock.isClosed
            } catch (e: Exception) {
                if (!sock.isClosed) Log.d(TAG, "接收异常：${e.message}")
            }
        }
    }

    private fun pingLoop(sock: DatagramSocket) {
        while (!sock.isClosed) {
            sendPing(sock)
            val online = System.nanoTime() / 1000 - lastPongAt.get() < CONNECT_TIMEOUT_MS * 1000
            connected.set(online)
            try {
                Thread.sleep(PING_INTERVAL_MS)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    // ------------------------------------------------------------ 发现

    /**
     * 在局域网里找运行中的接收端：广播探测，接收端用 “BBLL-AUDIO!端口|名字” 回复。
     * 同时补一次已保存 IP 的单播探测，避免某些路由屏蔽广播。
     */
    fun discover(context: Context, timeoutMs: Int = 1600): List<Receiver> {
        val found = LinkedHashMap<String, Receiver>()
        val sock = runCatching { DatagramSocket().apply { broadcast = true } }.getOrNull() ?: return emptyList()
        try {
            sock.soTimeout = 250
            val probe = "BBLL-AUDIO?".toByteArray(Charsets.UTF_8)
            val targets = HashSet<InetAddress>()
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { nif ->
                    if (!nif.isUp || nif.isLoopback) return@forEach
                    nif.interfaceAddresses.forEach { addr ->
                        addr.broadcast?.let { targets.add(it) }
                    }
                }
            }
            RelaySettings.receiverIp(context)?.let {
                runCatching { targets.add(InetAddress.getByName(it)) }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val buffer = ByteArray(512)
            while (System.currentTimeMillis() < deadline) {
                targets.forEach { address ->
                    runCatching {
                        sock.send(DatagramPacket(probe, probe.size, address, DISCOVERY_PORT))
                    }
                }
                val until = minOf(deadline, System.currentTimeMillis() + 300)
                while (System.currentTimeMillis() < until) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        sock.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        if (!text.startsWith("BBLL-AUDIO!")) continue
                        val body = text.removePrefix("BBLL-AUDIO!")
                        val port = body.substringBefore('|').toIntOrNull() ?: AUDIO_PORT
                        val name = body.substringAfter('|', "Mac").ifBlank { "Mac" }
                        val ip = packet.address.hostAddress ?: continue
                        found["$ip:$port"] = Receiver(ip, name, port)
                    } catch (e: java.net.SocketTimeoutException) {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "发现失败：${e.message}")
        } finally {
            runCatching { sock.close() }
        }
        return found.values.toList()
    }
}
