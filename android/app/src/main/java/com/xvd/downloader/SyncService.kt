package com.xvd.downloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** 정한 시간에 10분 동안 승인한 폰을 찾아 서로 동기화한다. 승인하지 않은 폰의 연결은 받지 않는다. */
class SyncService : Service() {

    companion object {
        private const val CHANNEL = "sync"
        private const val ID = 1002
        private const val RESULT_ID = 1003
        private const val WINDOW = 10 * 60_000L
        const val ACTION_STOP = "com.xvd.downloader.SYNC_STOP"
    }

    private val io = Executors.newCachedThreadPool()
    private val ui = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val totals = intArrayOf(0, 0) // 보낸 개수, 받은 개수
    private var started = false
    @Volatile private var stopping = false
    @Volatile private var current: Socket? = null
    private var nearby: Nearby? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    @Volatile private var lastNote = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "자동 동기화", NotificationManager.IMPORTANCE_LOW))
        val n = note("연결된 폰을 찾는 중…", true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, n)
        if (intent?.action == ACTION_STOP) { stopping = true; closeCurrent(); stopSelf(); return START_NOT_STICKY }
        if (started) return START_NOT_STICKY
        started = true

        Downloads.init(this)
        Pairs.init(this)
        Pairs.all().mapTo(pending) { it.id }
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xvd:sync").apply { acquire(60 * 60_000L) }
        wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "xvd:sync").apply { acquire() }
        nearby = Nearby(this, io, {}, {}, ::onIncoming).also { it.start() }
        io.execute { loop() }
        return START_NOT_STICKY
    }

    private fun loop() {
        val begin = SystemClock.elapsedRealtime()
        while (!stopping && pending.isNotEmpty() && SystemClock.elapsedRealtime() - begin < WINDOW) {
            val waited = SystemClock.elapsedRealtime() - begin
            for (id in pending.toList()) {
                if (stopping) break
                val p = Pairs.find(id)
                if (p == null) { pending.remove(id); continue }
                // 둘이 동시에 걸지 않도록 번호가 작은 폰이 먼저. 45초가 지나면 누구든
                if (Pairs.id() > id && waited < 45_000) continue
                val f = nearby?.found?.get(id)
                // 자동으로 못 찾으면 마지막으로 만났던 주소로 (숫자 주소만 저장돼 있음)
                val host = f?.host ?: (if (p.host.isEmpty()) null else runCatching { InetAddress.getByName(p.host) }.getOrNull()) ?: continue
                // 상대에 닿은 뒤에만 '바쁨'으로 (찾는 동안에도 상대의 연결은 받을 수 있게)
                val s = try { Sync.connect(this, host, f?.port ?: Nearby.PORT) {} } catch (e: Exception) { continue }
                if (id !in pending || !Sync.busy.compareAndSet(false, true)) { runCatching { s.close() }; continue }
                current = s
                try {
                    s.use { done(id, Sync.start(this, Link.open(it, Pairs.id(), p), ::progress)) }
                } catch (e: Exception) { // 아직 준비가 안 됐거나 끊김 → 시간 안에 다시 시도
                } finally {
                    current = null
                    Sync.busy.set(false)
                }
            }
            if (pending.isNotEmpty()) Thread.sleep(5_000)
        }
        // 상대가 걸어 온 전송이 아직 진행 중이면 끝날 때까지 기다림
        while (!stopping && current != null) Thread.sleep(500)
        ui.post { if (!stopping) result(); stopSelf() }
    }

    private fun onIncoming(s: Socket) {
        s.use {
            val l = try { Link.accept(s, Pairs::find) } catch (e: Exception) { return }
            val p = l.peer
            try {
                val req = Transfer.readJson(l)
                if (nearby?.heard(l, req) == true) return
                val op = req.optString("op")
                if (p == null || op != "sync") { Transfer.refuse(l, "지금은 자동 동기화 중이에요"); return }
                if (stopping || !Sync.busy.compareAndSet(false, true)) { Transfer.refuse(l, "상대가 다른 파일을 주고받는 중이에요"); return }
            } catch (e: Exception) {
                return
            }
            current = s
            try {
                done(p.id, Sync.answer(this, l, ::progress))
            } catch (e: Exception) { // 시간 안에 다시 시도
            } finally {
                current = null
                Sync.busy.set(false)
            }
        }
    }

    private fun done(id: String, r: Pair<Int, Int>) {
        current?.inetAddress?.hostAddress?.let { Pairs.seenAt(id, it) }
        synchronized(totals) { totals[0] += r.first; totals[1] += r.second }
        pending.remove(id)
    }

    private fun progress(what: String, i: Int, count: Int, done: Long, total: Long) {
        val now = SystemClock.uptimeMillis()
        if (now - lastNote < 1000) return
        lastNote = now
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(ID, note("$what $i/$count · ${if (total > 0) done * 100 / total else 0}%", true))
    }

    private fun result() {
        val missing = pending.mapNotNull { Pairs.find(it)?.name }
        val text = when {
            missing.isEmpty() -> Sync.summary(totals[0], totals[1])
            totals.sum() > 0 -> Sync.summary(totals[0], totals[1]) + " · 못 끝낸 폰: " + missing.joinToString()
            else -> "${missing.joinToString()}: 동기화하지 못했어요. 두 폰이 같은 Wi-Fi인지 확인해 주세요"
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(RESULT_ID, note(text, false))
    }

    private fun note(text: String, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 3, Intent(this, ShareActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download)
            .setContentTitle("자동 동기화").setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(ongoing).setOnlyAlertOnce(true).setAutoCancel(!ongoing).setContentIntent(open)
        if (ongoing) b.addAction(0, "중지", PendingIntent.getService(this, 4, Intent(this, SyncService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE))
        return b.build()
    }

    private fun closeCurrent() { current?.let { s -> Thread { runCatching { s.close() } }.start() } }

    override fun onDestroy() {
        stopping = true
        closeCurrent()
        nearby?.stop()
        io.shutdown()
        runCatching { wake?.release() }
        runCatching { wifi?.release() }
        super.onDestroy()
    }
}
