package com.pavliha.camview

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Finds cameras three ways:
 *  1. ONVIF WS-Discovery multicast on every IPv4 interface (works on Wi-Fi),
 *  2. the same probe sent unicast to every host of a wired (tethered) subnet,
 *  3. a TCP check of port 554 on every host of a wired subnet (finds non-ONVIF RTSP cameras too).
 * Android does not route an app's multicast onto a tethered Ethernet port, hence 2 and 3.
 */
object OnvifDiscovery {
    data class Camera(val host: String, val model: String?)

    private const val TAG = "CamView"
    private const val PROBE = """<?xml version="1.0" encoding="UTF-8"?><e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl"><e:Header><w:MessageID>uuid:{uuid}</w:MessageID><w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header><e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>"""

    fun probe(context: Context, timeoutMs: Long = 2500): List<Camera> {
        val found = ConcurrentHashMap<String, Camera>()
        val wired = wiredSubnets()

        // 3. RTSP port scan on wired subnets, in parallel with the probes below.
        val pool = Executors.newFixedThreadPool(64)
        for ((local, hosts) in wired) {
            for (h in hosts) {
                pool.execute {
                    try {
                        Socket().use { s ->
                            s.bind(InetSocketAddress(local, 0))
                            s.connect(InetSocketAddress(h, 554), 400)
                            found.putIfAbsent(h.hostAddress!!, Camera(h.hostAddress!!, null))
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        pool.shutdown()

        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("camview")?.apply { setReferenceCounted(false); acquire() }
        val sockets = mutableListOf<DatagramSocket>()
        try {
            val msg = PROBE.replace("{uuid}", UUID.randomUUID().toString()).toByteArray()
            val group = InetAddress.getByName("239.255.255.250")

            // 1. multicast on every interface
            for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
                if (!runCatching { ni.isUp && !ni.isLoopback }.getOrDefault(false)) continue
                for (addr in ni.inetAddresses.toList().filterIsInstance<Inet4Address>()) {
                    try {
                        val s = MulticastSocket(InetSocketAddress(addr, 0))
                        s.networkInterface = ni
                        s.timeToLive = 2
                        s.soTimeout = 50
                        s.send(DatagramPacket(msg, msg.size, group, 3702))
                        sockets += s
                    } catch (e: Exception) {
                        Log.d(TAG, "multicast probe on ${ni.name} failed: ${e.message}")
                    }
                }
            }
            // 2. unicast probe to each wired host
            for ((local, hosts) in wired) {
                try {
                    val s = DatagramSocket(InetSocketAddress(local, 0))
                    s.soTimeout = 50
                    for (h in hosts) runCatching { s.send(DatagramPacket(msg, msg.size, h, 3702)) }
                    sockets += s
                } catch (e: Exception) {
                    Log.d(TAG, "unicast probe from $local failed: ${e.message}")
                }
            }

            val buf = ByteArray(16384)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                for (s in sockets) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        s.receive(pkt)
                        val text = String(buf, 0, pkt.length)
                        val host = Regex("XAddrs>\\s*https?://([^/:\\s<]+)").find(text)?.groupValues?.get(1)
                            ?: pkt.address.hostAddress ?: continue
                        val model = Regex("onvif://www\\.onvif\\.org/hardware/([^\\s<]+)").find(text)?.groupValues?.get(1)
                        found[host] = Camera(host, model) // ONVIF answer wins over a bare port hit
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
            pool.awaitTermination(1, TimeUnit.SECONDS)
        } finally {
            sockets.forEach { runCatching { it.close() } }
            lock?.release()
            pool.shutdownNow()
        }
        // Cameras on the cable first.
        val wiredPrefixes = wired.map { it.first.hostAddress!!.substringBeforeLast('.') + "." }
        return found.values.sortedByDescending { c -> wiredPrefixes.any { c.host.startsWith(it) } }
    }

    /** (local address, other hosts) for each wired interface with a /24-or-smaller IPv4 subnet. */
    private fun wiredSubnets(): List<Pair<Inet4Address, List<InetAddress>>> =
        Tethering.wiredInterfaces().flatMap { ni ->
            ni.interfaceAddresses.mapNotNull { ia ->
                val local = ia.address as? Inet4Address ?: return@mapNotNull null
                val prefix = ia.networkPrefixLength.toInt()
                if (prefix < 24 || prefix > 30) return@mapNotNull null
                val ip = local.address.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
                val size = 1L shl (32 - prefix)
                val net = ip and (0xffffffffL xor (size - 1))
                val hosts = (1 until size - 1).map { net + it }.filter { it != ip }.map { v ->
                    InetAddress.getByAddress(byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()))
                }
                local to hosts
            }
        }
}
