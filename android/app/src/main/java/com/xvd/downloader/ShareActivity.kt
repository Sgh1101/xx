package com.xvd.downloader

import android.app.TimePickerDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 같은 Wi-Fi 에서 이 화면을 연 폰끼리 보내고, 서로 승인해 두면 동기화한다. */
class ShareActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IDS = "ids" // 보낼 항목. 없으면 받은 파일 전부
    }

    private val io = Executors.newCachedThreadPool()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var myName: String
    private lateinit var nearby: Nearby
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    private lateinit var btnStop: View
    private lateinit var swAuto: SwitchCompat
    private val ids by lazy { intent.getStringArrayListExtra(EXTRA_IDS) }

    private var visible = false
    private var working = false
    @Volatile private var current: Socket? = null
    @Volatile private var stoppedByUser = false
    @Volatile private var lastProgress = 0L
    private var askDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // 화면이 꺼지면 Wi-Fi 가 느려지거나 끊김
        Downloads.init(this)
        Pairs.init(this)
        myName = Pairs.deviceName(this)
        nearby = Nearby(this, io, ::render, {
            setStatus("주변 폰을 자동으로 찾지 못해요. ‘주소로 연결’을 써 보세요", true)
        }, ::onIncoming)
        status = findViewById(R.id.shareStatus)
        bar = findViewById(R.id.shareProgress)
        btnStop = findViewById(R.id.btnShareStop)
        swAuto = findViewById(R.id.swAutoSync)
        findViewById<View>(R.id.btnShareBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnManual).setOnClickListener { askAddress() }
        findViewById<View>(R.id.btnAutoTime).setOnClickListener { pickTime() }
        swAuto.setOnClickListener { setAuto(swAuto.isChecked, Pairs.minuteOfDay()) }
        btnStop.setOnClickListener {
            stoppedByUser = true
            closeQuietly(current)
        }
        render()
        countItems()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        if (!nearby.start()) setStatus("받을 준비를 하지 못했어요. 앱을 다시 켜 주세요", true)
        val addr = Nearby.myAddress()
        findViewById<TextView>(R.id.shareMe).text = "내 폰: $myName\n" +
            if (addr == null) "Wi-Fi에 연결돼 있지 않아요" else "주소: $addr" + if (nearby.port == Nearby.PORT) "" else ":${nearby.port}"
        render()
    }

    override fun onStop() {
        visible = false
        askDialog?.cancel() // 화면을 떠나면 거절로 처리
        nearby.stop()
        super.onStop()
    }

    override fun onDestroy() {
        closeQuietly(current)
        io.shutdown()
        super.onDestroy()
    }

    private fun countItems() = io.execute {
        val items = Sync.items(this, ids)
        val mb = items.sumOf { it.size } / 1_048_576.0
        ui.post {
            findViewById<TextView>(R.id.shareWhat).text =
                if (items.isEmpty()) "보낼 파일이 없어요. 받기만 할 수 있어요"
                else "보낼 파일 ${items.size}개 · %.1fMB\n상대에게 이미 있는 파일은 건너뛰어요".format(mb)
        }
    }

    // ---------------- 목록 ----------------

    private fun row(parent: LinearLayout, name: String, sub: String): View =
        LayoutInflater.from(this).inflate(R.layout.item_peer, parent, false).also {
            it.findViewById<TextView>(R.id.peerName).text = name
            it.findViewById<TextView>(R.id.peerAddr).text = sub
            parent.addView(it)
        }

    private fun render() {
        val pairs = Pairs.all()
        val found = nearby.found
        findViewById<View>(R.id.pairBox).visibility = if (pairs.isEmpty()) View.GONE else View.VISIBLE
        val pairList = findViewById<LinearLayout>(R.id.pairList).apply { removeAllViews() }
        pairs.forEach { p ->
            val f = found[p.id]
            val r = row(pairList, p.name, if (f != null) "가까이 있어요" else "안 보여요 · 상대도 이 화면을 열어 주세요")
            r.findViewById<TextView>(R.id.peerPair).apply {
                text = "끊기"
                setTextColor(ContextCompat.getColor(context, R.color.muted))
                setOnClickListener { askUnpair(p) }
            }
            r.findViewById<TextView>(R.id.peerSend).apply {
                text = if (ids == null) "동기화" else "보내기"
                isEnabled = f != null
                alpha = if (f != null) 1f else 0.4f
                setOnClickListener { if (f != null) { if (ids == null) syncWith(p, f) else sendTo(f, p) } }
            }
        }
        val others = found.values.filter { f -> pairs.none { it.id == f.id } }
        val list = findViewById<LinearLayout>(R.id.peerList).apply { removeAllViews() }
        others.forEach { f ->
            val r = row(list, f.name, f.host.hostAddress.orEmpty())
            r.findViewById<View>(R.id.peerPair).setOnClickListener { pairWith(f) }
            r.findViewById<View>(R.id.peerSend).setOnClickListener { sendTo(f, null) }
        }
        findViewById<View>(R.id.peerEmpty).visibility = if (others.isEmpty()) View.VISIBLE else View.GONE
        swAuto.isChecked = Pairs.autoOn()
        findViewById<TextView>(R.id.btnAutoTime).text = Pairs.timeText()
    }

    private fun askUnpair(p: Pairs.Peer) {
        AlertDialog.Builder(this).setMessage("${p.name}와(과) 연결을 끊을까요?\n더 이상 자동으로 주고받지 않아요. 받은 파일은 남아요.")
            .setPositiveButton("끊기") { _, _ -> Pairs.remove(p.id); Pairs.schedule(this); render() }
            .setNegativeButton("취소", null).show()
    }

    /** 공유기가 폰끼리 찾는 걸 막을 때를 위한 방법 */
    private fun askAddress() {
        val edit = EditText(this).apply {
            hint = "예: 192.168.0.5"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(Nearby.myAddress()?.substringBeforeLast('.')?.plus(".").orEmpty())
            setSelection(text.length)
        }
        val box = FrameLayout(this).apply {
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, 0, p, 0)
            addView(edit)
        }
        fun go(then: (Nearby.Found) -> Unit) {
            val m = Regex("""^(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5}))?$""").find(edit.text.toString().trim())
            val port = m?.groupValues?.get(2)?.ifEmpty { null }?.toInt() ?: Nearby.PORT
            val host = m?.groupValues?.get(1)?.takeIf { a -> a.split('.').all { it.toInt() <= 255 } }
                ?.let { InetAddress.getByName(it) } // 숫자 주소라 네트워크를 쓰지 않음
            if (host == null || !host.isSiteLocalAddress || port !in 1..65535) setStatus("주소가 올바르지 않아요", true)
            else then(Nearby.Found("", host.hostAddress.orEmpty(), host, port))
        }
        AlertDialog.Builder(this).setTitle("주소로 연결").setMessage("상대 폰의 이 화면에 보이는 주소를 적어 주세요.").setView(box)
            .setNegativeButton("취소", null)
            .setNeutralButton("연결") { _, _ -> go { pairWith(it) } }
            .setPositiveButton("보내기") { _, _ -> go { sendTo(it, null) } }
            .show()
    }

    // ---------------- 매일 자동 동기화 ----------------

    private fun pickTime() {
        val m = Pairs.minuteOfDay()
        TimePickerDialog(this, { _, h, min -> setAuto(true, h * 60 + min) }, m / 60, m % 60, true).show()
    }

    private fun setAuto(on: Boolean, minute: Int) {
        Pairs.setAuto(this, on, minute)
        render()
        if (!on) { setStatus("자동 동기화를 껐어요"); return }
        val t = Pairs.timeText()
        val near = Pairs.all().mapNotNull { p -> nearby.found[p.id]?.let { p to it } }
        setStatus("매일 ${t}에 동기화해요. 상대 폰도 같은 시간으로 켜 주세요")
        if (near.isEmpty()) return
        // 가까이 있으면 상대에게도 같은 시간으로 켤지 물어봄
        run("상대 폰에 물어보는 중…") {
            val ok = near.filter { (p, f) ->
                Sync.connect(this, f.host, f.port) { current = it }.use { s ->
                    val l = Link.open(s, Pairs.id(), p)
                    Transfer.writeJson(l, JSONObject().put("op", "schedule").put("minute", minute))
                    s.soTimeout = 75_000
                    runCatching { Transfer.readOk(l) }.isSuccess
                }
            }
            if (ok.size == near.size) "매일 ${t}에 두 폰이 자동으로 동기화해요"
            else throw Transfer.Refused("상대 폰에서는 켜지 않았어요. 양쪽 다 켜야 동기화돼요")
        }
    }

    // ---------------- 거는 쪽 ----------------

    /** 한 번에 하나씩, 진행 막대와 중지 버튼을 보이며 실행 */
    private fun run(msg: String, work: () -> String) {
        if (!Sync.busy.compareAndSet(false, true)) { setStatus("이미 주고받는 중이에요", true); return }
        stoppedByUser = false
        begin(msg)
        io.execute { finishWork(runCatching(work)) }
    }

    private fun <T> withLink(f: Nearby.Found, p: Pairs.Peer?, block: (Link) -> T): T =
        Sync.connect(this, f.host, f.port) { current = it }.use { s ->
            if (stoppedByUser) throw IOException("중지")
            val r = block(Link.open(s, Pairs.id(), p))
            if (p != null) s.inetAddress?.hostAddress?.let { Pairs.seenAt(p.id, it) }
            r
        }

    private fun syncWith(p: Pairs.Peer, f: Nearby.Found) = run("${p.name}와(과) 동기화하는 중…") {
        withLink(f, p) { l -> Sync.start(this, l, ::progress).let { (s, g) -> Sync.summary(s, g) } }
    }

    private fun sendTo(f: Nearby.Found, p: Pairs.Peer?) = run("${f.name}에 연결하는 중…") {
        val items = Sync.items(this, ids)
        if (items.isEmpty()) throw Transfer.Refused("보낼 파일이 없어요")
        withLink(f, p) { l ->
            if (p == null) ui.post { setStatus("${f.name}에서 ‘받기’를 누르면 시작돼요\n확인 번호 ${l.code}") }
            Transfer.writeJson(l, JSONObject().put("op", "send").put("from", myName))
            val n = Transfer.send(l, items) { i, c, d, t -> progress("보내는 중", i, c, d, t) }
            val skip = items.size - n
            if (n == 0) "상대에게 이미 다 있어요" else "${n}개를 보냈어요" + if (skip > 0) " (${skip}개는 이미 있음)" else ""
        }
    }

    private fun pairWith(f: Nearby.Found) = run("${f.name}에 연결하는 중…") {
        withLink(f, null) { l ->
            Transfer.writeJson(l, JSONObject().put("op", "pair").put("from", myName).put("id", Pairs.id()))
            confirmPair(l, Transfer.readJson(l))
        }
    }

    // ---------------- 받는 쪽 ----------------

    private fun onIncoming(s: Socket) {
        val l: Link
        val req: JSONObject
        try {
            l = Link.accept(s, Pairs::find)
            req = Transfer.readJson(l)
        } catch (e: Exception) { // 앱이 아닌 다른 접속이면 조용히 끊음
            closeQuietly(s)
            return
        }
        if (nearby.heard(l, req)) { closeQuietly(s); return }
        if (!Sync.busy.compareAndSet(false, true)) {
            runCatching { Transfer.refuse(l, "상대가 다른 파일을 주고받는 중이에요") }
            closeQuietly(s)
            return
        }
        stoppedByUser = false
        current = s
        val p = l.peer
        finishWork(runCatching {
            s.use {
                when (req.optString("op")) {
                    "send" -> takeSent(l, p?.name ?: Pairs.cleanName(req.optString("from")).ifEmpty { "이름 없는 폰" })
                    "pair" -> {
                        if (p != null) throw IOException("잘못된 요청이에요")
                        Transfer.writeJson(l, JSONObject().put("ok", true).put("from", myName).put("id", Pairs.id()))
                        confirmPair(l, req)
                    }
                    "sync" -> {
                        if (p == null) throw IOException("잘못된 요청이에요")
                        ui.post { begin("${p.name}와(과) 동기화하는 중…") }
                        Sync.answer(this, l, ::progress).let { (a, b) -> Sync.summary(a, b) }
                    }
                    "schedule" -> {
                        if (p == null) throw IOException("잘못된 요청이에요")
                        val min = req.optInt("minute", -1)
                        if (min !in 0..1439) throw IOException("잘못된 요청이에요")
                        val t = Pairs.timeText(min)
                        if (!ask("매일 자동 동기화", "${p.name}에서 매일 ${t}에 자동으로 동기화하자고 해요.\n서로 없는 파일을 주고받아요. 이 폰에서도 켤까요?", "켜기")) {
                            Transfer.refuse(l, "상대가 켜지 않았어요")
                            throw Transfer.Refused("자동 동기화를 켜지 않았어요")
                        }
                        Pairs.setAuto(this, true, min)
                        Transfer.writeJson(l, JSONObject().put("ok", true))
                        "매일 ${t}에 두 폰이 자동으로 동기화해요"
                    }
                    else -> throw IOException("잘못된 요청이에요")
                }.also { if (p != null) s.inetAddress?.hostAddress?.let { h -> Pairs.seenAt(p.id, h) } }
            }
        })
    }

    private fun takeSent(l: Link, from: String): String {
        val files = Transfer.readOffer(l)
        val need = files.indices.filter { !Downloads.has(files[it].name) }
        val mb = need.sumOf { files[it].size } / 1_048_576.0
        if (l.peer == null && !ask(
                "${from}에서 보내요",
                "파일 ${files.size}개 중 새 파일 ${need.size}개 (%.1fMB)\n\n확인 번호 ${l.code}\n보내는 폰에 같은 번호가 보이면 받으세요.".format(mb), "받기"
            )
        ) {
            Transfer.refuse(l, "상대가 받지 않았어요")
            throw Transfer.Refused("받지 않았어요")
        }
        ui.post { begin("받을 준비 중…") }
        val n = Transfer.receive(l, files, need, Downloads.partialDir(), Downloads::addReceived) { i, c, d, t -> progress("받는 중", i, c, d, t) }
        return if (n == 0) "이미 다 가지고 있어요" else "${n}개를 받았어요. 기록 탭에서 볼 수 있어요"
    }

    // ---------------- 서로 승인 ----------------

    /** 두 폰에 같은 번호를 띄우고, 양쪽 다 승인해야 저장 */
    private fun confirmPair(l: Link, other: JSONObject): String {
        if (other.has("ok") && !other.optBoolean("ok")) throw Transfer.Refused(other.optString("why").take(100).ifBlank { "상대가 받지 않았어요" })
        val id = other.optString("id")
        if (!Pairs.validId(id) || id == Pairs.id()) throw IOException("잘못된 요청이에요")
        val name = Pairs.cleanName(other.optString("from")).ifEmpty { "이름 없는 폰" }
        val mine = ask(
            "${name}와(과) 연결할까요?",
            "확인 번호 ${l.code}\n상대 폰에도 같은 번호가 보이면 승인하세요.\n\n승인하면 다음부터 묻지 않고 받은 영상·사진을 서로 주고받아요.", "승인"
        )
        Transfer.writeJson(l, JSONObject().put("ok", mine))
        if (!mine) throw Transfer.Refused("연결하지 않았어요")
        ui.post { setStatus("상대 폰에서 승인하기를 기다리는 중…") }
        l.sock.soTimeout = 75_000
        if (!Transfer.readJson(l).optBoolean("ok")) throw Transfer.Refused("상대가 승인하지 않았어요")
        Pairs.put(Pairs.Peer(id, name, l.pairKey, l.sock.inetAddress?.hostAddress.orEmpty()))
        return "${name}와(과) 연결했어요. 이제 ‘동기화’만 누르면 돼요"
    }

    /** 물어보고 기다림. 60초 동안 답이 없으면 거절 */
    private fun ask(title: String, msg: String, yes: String): Boolean {
        val answer = ArrayBlockingQueue<Boolean>(1)
        ui.post {
            if (!visible) { answer.offer(false); return@post }
            askDialog = AlertDialog.Builder(this).setTitle(title).setMessage(msg)
                .setPositiveButton(yes) { _, _ -> answer.offer(true) }
                .setNegativeButton("거절") { _, _ -> answer.offer(false) }
                .setOnCancelListener { answer.offer(false) }
                .show()
        }
        val ok = answer.poll(60, TimeUnit.SECONDS) ?: false
        ui.post { askDialog?.dismiss(); askDialog = null }
        return ok
    }

    // ---------------- 상태 표시 ----------------

    private fun begin(msg: String) {
        working = true
        setStatus(msg)
        bar.progress = 0
        bar.visibility = View.VISIBLE
        btnStop.visibility = View.VISIBLE
    }

    private fun progress(what: String, i: Int, count: Int, done: Long, total: Long) {
        val now = SystemClock.uptimeMillis()
        if (done < total && now - lastProgress < 200) return
        lastProgress = now
        ui.post {
            if (!working) return@post
            setStatus("$what $i/$count  ·  %.1f / %.1fMB".format(done / 1_048_576.0, total / 1_048_576.0))
            bar.progress = if (total > 0) (done * 1000 / total).toInt() else 0
        }
    }

    private fun finishWork(r: Result<String>) {
        current = null
        Sync.busy.set(false)
        val byUser = stoppedByUser
        ui.post {
            working = false
            bar.visibility = View.GONE
            btnStop.visibility = View.GONE
            render()
            r.onSuccess { setStatus("✓ $it") }.onFailure { e ->
                setStatus(
                    when {
                        byUser -> "중지했어요. 이미 넘어간 파일은 남아 있어요"
                        e is Transfer.Refused -> e.message.orEmpty()
                        errno(e) == OsConstants.ECONNREFUSED -> "상대 폰까지는 닿았는데 받을 준비가 안 돼 있어요. 상대 폰에서 이 화면을 다시 열고, 열어 둔 채로 눌러 주세요"
                        e is ConnectException || e is NoRouteToHostException -> "상대 폰에 닿지 않아요. 공유기가 폰끼리의 통신을 막는 것 같아요. 한쪽 폰의 핫스팟에 다른 폰을 연결해 보세요" +
                            (errno(e)?.let { "\n(${OsConstants.errnoName(it)})" } ?: "")
                        e is SocketTimeoutException -> "응답이 없어요. 상대 폰에 이 화면이 열려 있는데도 이러면, 한쪽 폰의 핫스팟에 다른 폰을 연결해 보세요"
                        else -> "끊겼어요. 다시 하면 남은 파일만 넘어가요"
                    }, true
                )
            }
            if (!isDestroyed) countItems()
        }
    }

    private fun errno(e: Throwable): Int? =
        generateSequence(e) { it.cause }.take(5).filterIsInstance<ErrnoException>().firstOrNull()?.errno

    private fun setStatus(msg: String, error: Boolean = false) {
        status.visibility = View.VISIBLE
        status.text = msg
        status.gravity = Gravity.CENTER
        status.setTextColor(ContextCompat.getColor(this, if (error) R.color.danger else R.color.text))
    }

    private fun closeQuietly(s: Socket?) { if (s != null) Thread { runCatching { s.close() } }.start() }
}
