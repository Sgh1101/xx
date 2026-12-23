package com.xvd.downloader

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/** 같은 Wi-Fi 에 나를 알리고, 다른 폰을 찾고, 들어오는 연결을 받는다. 콜백 onChange/onFail 은 UI 스레드 */
class Nearby(
    private val ctx: Context, private val io: ExecutorService,
    private val onChange: () -> Unit, private val onFail: () -> Unit, private val onIncoming: (Socket) -> Unit
) {
    companion object {
        const val PORT = 47653
        private const val SERVICE = "_xvdshare._tcp."
        private val NAME_RE = Regex("""^(.*) #([0-9a-f]{16})(?: \(\d+\))?$""")

        /** 이 폰의 Wi-Fi(또는 핫스팟) 주소 */
        fun myAddress(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("tun") }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()
    }

    class Found(val id: String, val name: String, val host: InetAddress, val port: Int)

    private val ui = Handler(Looper.getMainLooper())
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var server: ServerSocket? = null
    private var reg: NsdManager.RegistrationListener? = null
    private var disc: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    @Volatile var found: Map<String, Found> = emptyMap()
        private set
    val port: Int get() = server?.localPort ?: 0

    fun start(): Boolean {
        if (server != null) return true
        val s = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
        } catch (e: Exception) {
            try { ServerSocket(0) } catch (e2: Exception) { return false }
        }
        server = s
        io.execute {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: Exception) { break }
                try { io.execute { onIncoming(c) } } catch (e: Exception) { runCatching { c.close() } }
            }
        }
        runCatching {
            multicast = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createMulticastLock("xvdshare").apply { setReferenceCounted(false); acquire() }
        }
        val r = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { ui.post(onFail) }
            override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) = Unit
        }
        val d = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStartDiscoveryFailed(t: String, e: Int) { ui.post(onFail) }
            override fun onStopDiscoveryFailed(t: String, e: Int) = Unit
            override fun onServiceFound(i: NsdServiceInfo) {
                val id = NAME_RE.find(i.serviceName)?.groupValues?.get(2) ?: return
                if (id == Pairs.id()) return
                ui.post { if (server != null) { queue.add(i); resolveNext() } }
            }
            override fun onServiceLost(i: NsdServiceInfo) {
                val id = NAME_RE.find(i.serviceName)?.groupValues?.get(2) ?: return
                ui.post { found = found - id; onChange() }
            }
        }
        try {
            nsd.registerService(NsdServiceInfo().apply {
                serviceName = "${Pairs.deviceName(ctx)} #${Pairs.id()}"
                serviceType = SERVICE
                port = s.localPort
            }, NsdManager.PROTOCOL_DNS_SD, r)
            reg = r
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, d)
            disc = d
        } catch (e: Exception) {
            ui.post(onFail)
        }
        return true
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        reg?.let { l -> runCatching { nsd.unregisterService(l) } }
        disc?.let { l -> runCatching { nsd.stopServiceDiscovery(l) } }
        reg = null
        disc = null
        runCatching { multicast?.release() }
        multicast = null
        queue.clear()
        found = emptyMap()
    }

    /** 안드로이드는 주소 확인을 한 번에 하나씩만 할 수 있음 */
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val next = queue.removeFirstOrNull() ?: return
        val (name, id) = NAME_RE.find(next.serviceName)!!.destructured
        resolving = true
        fun done(f: Found?) = ui.post {
            resolving = false
            if (f != null && server != null) { found = found + (id to f); onChange() }
            resolveNext()
        }
        try {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) { done(null) }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    val host = (if (Build.VERSION.SDK_INT >= 34) i.hostAddresses.firstOrNull { it is Inet4Address } else null) ?: i.host
                    done(host?.let { Found(id, Pairs.cleanName(name), it, i.port) })
                }
            })
        } catch (e: Exception) {
            done(null)
        }
    }
}

/** 화면(ShareActivity)과 예약 동기화(SyncService)가 함께 쓰는 동작 */
object Sync {
    /** 한 번에 한 폰과만 주고받기 */
    val busy = AtomicBoolean(false)

    /** @param ids null 이면 받은 파일 전부 */
    fun items(ctx: Context, ids: List<String>?): List<Transfer.Item> = Downloads.snapshot()
        .filter { it.state == Downloads.State.DONE && (ids == null || it.id in ids) && Transfer.validName(it.name) }
        .distinctBy { it.name }
        .mapNotNull { t ->
            val uri = t.uri?.let { Uri.parse(it) } ?: return@mapNotNull null
            val size = Downloads.sizeOf(uri) // 지워진 파일은 빠짐
            if (size <= 0) null else Transfer.Item(t.name, size) {
                ParcelFileDescriptor.AutoCloseInputStream(
                    ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("파일을 열 수 없어요")
                )
            }
        }.take(Transfer.MAX_FILES)

    /** 인터넷이 안 되는 Wi-Fi 여도 모바일 데이터가 아니라 Wi-Fi 로 연결 */
    @Suppress("DEPRECATION")
    fun connect(ctx: Context, host: InetAddress, port: Int, onSocket: (Socket) -> Unit): Socket {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifi = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        val makers = listOfNotNull(wifi?.let { n -> { n.socketFactory.createSocket() } }, { Socket() })
        var last: Exception? = null
        for (make in makers) {
            var s: Socket? = null
            try {
                s = make()
                onSocket(s)
                s.connect(InetSocketAddress(host, port), 5_000)
                return s
            } catch (e: Exception) {
                runCatching { s?.close() }
                last = e
            }
        }
        throw last!!
    }

    /** 상대가 가진 것 중 내가 가진 적 없는 것만 받기 */
    private fun take(l: Link, on: (String, Int, Int, Long, Long) -> Unit): Int {
        val files = Transfer.readOffer(l)
        val need = files.indices.filter { !Downloads.wasSeen(files[it].name) && !Downloads.has(files[it].name) }
        return Transfer.receive(l, files, need, Downloads.partialDir(), Downloads::addReceived) { i, c, d, t -> on("받는 중", i, c, d, t) }
    }

    private fun give(l: Link, items: List<Transfer.Item>, on: (String, Int, Int, Long, Long) -> Unit): Int =
        Transfer.send(l, items) { i, c, d, t -> on("보내는 중", i, c, d, t) }

    /** 승인한 폰과 서로 없는 파일 주고받기 (연결을 건 쪽). @return 보낸 개수, 받은 개수 */
    fun start(ctx: Context, l: Link, on: (String, Int, Int, Long, Long) -> Unit): Pair<Int, Int> {
        Transfer.writeJson(l, JSONObject().put("op", "sync"))
        Transfer.readOk(l)
        val sent = give(l, items(ctx, null), on)
        l.sock.soTimeout = 75_000
        return sent to take(l, on)
    }

    /** 연결을 받은 쪽 */
    fun answer(ctx: Context, l: Link, on: (String, Int, Int, Long, Long) -> Unit): Pair<Int, Int> {
        Transfer.writeJson(l, JSONObject().put("ok", true))
        l.sock.soTimeout = 75_000 // 상대가 보낼 파일을 세는 시간
        val got = take(l, on)
        return give(l, items(ctx, null), on) to got
    }

    fun summary(sent: Int, got: Int) = if (sent + got == 0) "이미 똑같아요. 새로 옮길 파일이 없어요" else "받은 파일 ${got}개 · 보낸 파일 ${sent}개"
}
