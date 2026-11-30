package com.bbll.tv.net

import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Discovers `dyt serve` instances on the same LAN.
 *
 * The Mac side broadcasts a UDP beacon on port 41234 every 2 seconds:
 *   {"app":"dyt-serve","v":1,"name":"<host>","url":"http://192.168.x.x:8765"}
 *
 * Discovery is passive (no probe), so it waits up to [timeoutMs] for a beacon.
 */
object LanDiscovery {

    const val PORT = 41234
    private const val TAG = "LanDiscovery"

    data class Server(val name: String, val url: String)

    fun discover(timeoutMs: Long = 4000): List<Server> {
        val found = LinkedHashMap<String, Server>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
                soTimeout = 500
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val text = String(packet.data, 0, packet.length)
                runCatching {
                    val obj = JSONObject(text)
                    if (obj.optString("app") != "dyt-serve") return@runCatching
                    val url = obj.optString("url").trim().trimEnd('/')
                    if (url.isEmpty()) return@runCatching
                    found[url] = Server(obj.optString("name", "dyt-serve"), url)
                }.onFailure { Log.w(TAG, "bad beacon: $text") }
            }
        } catch (e: Exception) {
            Log.w(TAG, "discovery failed", e)
        } finally {
            socket?.close()
        }
        return found.values.toList()
    }
}
