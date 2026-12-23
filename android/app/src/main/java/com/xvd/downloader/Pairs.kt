package com.xvd.downloader

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings.Global
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Calendar

/** 서로 승인한 폰 목록과 매일 동기화 시간. 열쇠가 들어 있어 백업되지 않는 폴더에 저장한다. */
object Pairs {
    class Peer(val id: String, val name: String, val key: ByteArray, val host: String)

    private var file: AtomicFile? = null
    private var myId = ""
    private var list = listOf<Peer>()
    private var auto = false
    private var minute = 22 * 60

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Synchronized
    fun init(c: Context) {
        if (file != null) return
        val f = AtomicFile(File(c.noBackupFilesDir, "pairs.json"))
        val o = runCatching { JSONObject(String(f.readFully())) }.getOrDefault(JSONObject())
        myId = o.optString("id")
        auto = o.optBoolean("auto")
        minute = o.optInt("minute", 22 * 60).coerceIn(0, 1439)
        val arr = o.optJSONArray("peers") ?: JSONArray()
        list = (0 until arr.length()).mapNotNull { i ->
            runCatching { arr.getJSONObject(i).let { Peer(it.getString("id"), it.getString("name"), unhex(it.getString("key")), it.optString("host")) } }.getOrNull()
        }
        file = f
        if (!validId(myId)) {
            myId = hex(ByteArray(8).also { SecureRandom().nextBytes(it) })
            save()
        }
    }

    private fun save() {
        val f = file ?: return
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("key", hex(it.key)).put("host", it.host)) }
        val o = f.startWrite()
        try {
            o.write(JSONObject().put("id", myId).put("auto", auto).put("minute", minute).put("peers", arr).toString().toByteArray())
            f.finishWrite(o)
        } catch (e: Exception) {
            f.failWrite(o)
        }
    }

    fun validId(s: String) = s.matches(Regex("[0-9a-f]{16}"))

    @Synchronized fun id() = myId
    @Synchronized fun all() = list
    @Synchronized fun find(id: String) = list.firstOrNull { it.id == id }
    @Synchronized fun put(p: Peer) { list = list.filter { it.id != p.id } + p; save() }
    @Synchronized fun remove(id: String) { list = list.filter { it.id != id }; if (list.isEmpty()) auto = false; save() }
    @Synchronized fun autoOn() = auto && list.isNotEmpty()
    @Synchronized fun minuteOfDay() = minute

    /** 자동으로 찾지 못할 때 써 볼 마지막 주소 */
    @Synchronized
    fun seenAt(id: String, host: String) {
        val p = find(id) ?: return
        if (p.host == host) return
        list = list.map { if (it.id == id) Peer(it.id, it.name, it.key, host) else it }
        save()
    }

    fun setAuto(c: Context, on: Boolean, min: Int) {
        synchronized(this) { auto = on; minute = min.coerceIn(0, 1439); save() }
        schedule(c)
    }

    fun timeText(min: Int = minuteOfDay()) = "%02d:%02d".format(min / 60, min % 60)

    fun deviceName(c: Context): String {
        val n = runCatching { Global.getString(c.contentResolver, "device_name") }.getOrNull().let { cleanName(it.orEmpty()) }
            .ifEmpty { Build.MODEL ?: "Android" }
        var s = n.take(30)
        while (s.toByteArray().size > 40) s = s.dropLast(1) // 서비스 이름 전체가 63바이트까지
        return s
    }

    fun cleanName(s: String) = s.filter { !it.isISOControl() }.trim().take(40)

    // ---------------- 매일 정한 시간 ----------------

    fun nextTime(now: Long, min: Int): Long = Calendar.getInstance().run {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, min / 60); set(Calendar.MINUTE, min % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= now) add(Calendar.DAY_OF_MONTH, 1)
        timeInMillis
    }

    fun schedule(c: Context) {
        init(c)
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            c, 7, Intent(c, SyncReceiver::class.java).setAction(SyncReceiver.ACTION_SYNC),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (!autoOn()) { am.cancel(pi); return }
        val at = nextTime(System.currentTimeMillis(), minuteOfDay())
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        else am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
    }
}

/** 정한 시간에 동기화를 시작하고, 재부팅·업데이트·시간 변경 뒤에는 예약을 다시 건다 */
class SyncReceiver : BroadcastReceiver() {
    companion object { const val ACTION_SYNC = "com.xvd.downloader.SYNC" }

    override fun onReceive(context: Context, intent: Intent) {
        Pairs.init(context)
        if (intent.action == ACTION_SYNC && Pairs.autoOn()) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java)) }
        }
        Pairs.schedule(context)
    }
}
