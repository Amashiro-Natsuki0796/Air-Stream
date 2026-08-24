package io.airstrem.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/** Dual-path DNS-SD discovery for Android Wi-Fi stacks where NSD may be unreliable. */
class AirPlayDiscovery(private val context: Context) {
    private val nsdManager = context.getSystemService(NsdManager::class.java)
    private val discoveries = mutableListOf<NsdManager.DiscoveryListener>()
    private val devices = ConcurrentHashMap<String, AirPlayDevice>()
    private val pending = HashMap<String, PendingService>()
    private val addresses = HashMap<String, InetAddress>()
    private var socket: MulticastSocket? = null
    private var rawThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var running = false
    @Volatile private var onDevicesChanged: ((List<AirPlayDevice>) -> Unit)? = null
    @Volatile private var onStatus: ((String) -> Unit)? = null

    private data class PendingService(
        var name: String,
        var type: String,
        var target: String = "",
        var port: Int = 0,
        val txt: MutableMap<String, String> = linkedMapOf(),
    )

    fun start(onDevicesChanged: (List<AirPlayDevice>) -> Unit, onStatus: (String) -> Unit) {
        stop()
        this.onDevicesChanged = onDevicesChanged
        this.onStatus = onStatus
        devices.clear()
        pending.clear()
        addresses.clear()
        running = true
        acquireMulticastLock()
        discoverNsd(AirPlayDevice.AIRPLAY_SERVICE)
        discoverNsd(AirPlayDevice.RAOP_SERVICE)
        rawThread = Thread({ rawLoop() }, "AirStremMdns").also { it.start() }
        onStatus("Searching the local network")
    }

    fun stop() {
        running = false
        discoveries.forEach { runCatching { nsdManager.stopServiceDiscovery(it) } }
        discoveries.clear()
        runCatching { socket?.close() }
        socket = null
        rawThread?.interrupt()
        rawThread = null
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    private fun acquireMulticastLock() {
        multicastLock = context.applicationContext.getSystemService(WifiManager::class.java)
            .createMulticastLock("AirStremMdns").apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun discoverNsd(type: String) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                runCatching {
                    nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            val host = if (Build.VERSION.SDK_INT >= 34) {
                                serviceInfo.hostAddresses?.firstOrNull { it is Inet4Address }
                                    ?: serviceInfo.hostAddresses?.firstOrNull()
                            } else {
                                @Suppress("DEPRECATION") serviceInfo.host
                            } ?: return
                            putDevice(serviceInfo.serviceName, host, serviceInfo.port, type)
                        }
                    })
                }.onFailure { onStatus?.invoke("NSD fallback active") }
            }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                onStatus?.invoke("NSD fallback active ($errorCode)")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveries += listener
        runCatching { nsdManager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { onStatus?.invoke("NSD fallback active") }
    }

    private fun rawLoop() {
        try {
            val group = InetAddress.getByName(MDNS_GROUP)
            val raw = MulticastSocket(5353).apply {
                reuseAddress = true
                soTimeout = 1000
                networkInterface = bestInterface()
                joinGroup(group)
            }
            socket = raw
            var lastQuery = 0L
            while (running) {
                val now = System.currentTimeMillis()
                if (now - lastQuery > 4000) {
                    query(raw, AirPlayDevice.AIRPLAY_SERVICE)
                    query(raw, AirPlayDevice.RAOP_SERVICE)
                    lastQuery = now
                }
                try {
                    val packet = DatagramPacket(ByteArray(16384), 16384)
                    raw.receive(packet)
                    parseDns(packet.data, packet.length)
                } catch (_: java.net.SocketTimeoutException) {
                }
            }
        } catch (error: Exception) {
            if (running) onStatus?.invoke("Raw mDNS unavailable: ${error.message ?: "socket error"}")
        }
    }

    private fun bestInterface(): NetworkInterface? {
        val all = NetworkInterface.getNetworkInterfaces() ?: return null
        while (all.hasMoreElements()) {
            val item = all.nextElement()
            if (item.isUp && !item.isLoopback && item.inetAddresses.asSequence().any { it is Inet4Address }) return item
        }
        return null
    }

    private fun query(socket: MulticastSocket, service: String) {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        out.write(encodeName(service))
        out.write(byteArrayOf(0, 12, 0, 1))
        val data = out.toByteArray()
        socket.send(DatagramPacket(data, data.size, InetAddress.getByName(MDNS_GROUP), 5353))
    }

    private fun parseDns(data: ByteArray, length: Int) {
        if (length < 12) return
        var offset = 12
        repeat(u16(data, 4)) {
            val q = readName(data, offset) ?: return
            offset = q.second + 4
        }
        val records = u16(data, 6) + u16(data, 8) + u16(data, 10)
        repeat(records) {
            val name = readName(data, offset) ?: return
            offset = name.second
            if (offset + 10 > length) return
            val type = u16(data, offset)
            offset += 2 + 2 + 4
            val size = u16(data, offset)
            offset += 2
            if (offset + size > length) return
            val start = offset
            when (type) {
                1 -> if (size == 4) addresses[name.first] = InetAddress.getByAddress(data.copyOfRange(start, start + 4))
                12 -> {
                    val target = readName(data, start)?.first ?: ""
                    val serviceType = when {
                        name.first.endsWith(AirPlayDevice.AIRPLAY_SERVICE) -> AirPlayDevice.AIRPLAY_SERVICE
                        name.first.endsWith(AirPlayDevice.RAOP_SERVICE) -> AirPlayDevice.RAOP_SERVICE
                        else -> ""
                    }
                    if (serviceType.isNotEmpty()) pending[target] = PendingService(target, serviceType)
                }
                16 -> parseTxt(data, start, size, pending[name.first])
                33 -> if (size >= 6) {
                    val service = pending.getOrPut(name.first) { PendingService(name.first, "") }
                    service.port = u16(data, start + 4)
                    service.target = readName(data, start + 6)?.first ?: ""
                }
            }
            offset = start + size
        }
        pending.values.forEach { service ->
            val host = addresses[service.target] ?: return@forEach
            if (service.port > 0) putDevice(service.name, host, service.port, service.type)
        }
    }

    private fun parseTxt(data: ByteArray, start: Int, size: Int, service: PendingService?) {
        if (service == null) return
        var offset = start
        val end = start + size
        while (offset < end) {
            val n = data[offset++].toInt() and 0xFF
            if (offset + n > end) return
            val text = String(data, offset, n, Charsets.UTF_8)
            val split = text.indexOf('=')
            if (split > 0) service.txt[text.substring(0, split).lowercase()] = text.substring(split + 1)
            offset += n
        }
    }

    private fun putDevice(name: String, host: InetAddress, port: Int, type: String) {
        val id = "${host.hostAddress}:$port"
        val old = devices[id]
        devices[id] = AirPlayDevice(id, name.removeSuffix(".$type"), host, port, old?.serviceTypes.orEmpty() + type)
        onDevicesChanged?.invoke(devices.values.sortedBy { it.name.lowercase() })
    }

    private fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        name.trimEnd('.').split('.').forEach {
            val bytes = it.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun readName(data: ByteArray, start: Int): Pair<String, Int>? {
        val labels = ArrayList<String>()
        var cursor = start
        var next = start
        var jumped = false
        repeat(32) {
            if (cursor >= data.size) return null
            val value = data[cursor].toInt() and 0xFF
            if (value == 0) {
                if (!jumped) next = cursor + 1
                return labels.joinToString(".") to next
            }
            if ((value and 0xC0) == 0xC0) {
                if (cursor + 1 >= data.size) return null
                if (!jumped) next = cursor + 2
                cursor = ((value and 0x3F) shl 8) or (data[cursor + 1].toInt() and 0xFF)
                jumped = true
            } else {
                if (cursor + value + 1 > data.size) return null
                labels += String(data, cursor + 1, value, Charsets.UTF_8)
                cursor += value + 1
                if (!jumped) next = cursor
            }
        }
        return null
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private companion object {
        const val MDNS_GROUP = "224.0.0.251"
    }
}