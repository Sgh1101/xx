package com.xvd.downloader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/**
 * 같은 Wi-Fi 의 두 폰이 파일을 주고받는 규칙 (암호화된 Link 위에서)
 * 보내는 쪽: 목록 → 받는 쪽: 수락 + 필요한 번호 → 보내는 쪽: 파일 내용, 받는 쪽: 파일마다 저장 확인
 */
object Transfer {
    private const val MAX_JSON = 256 * 1024
    const val MAX_FILES = 200
    private const val MAX_SIZE = 8L shl 30
    private val NAME_RE = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,150}\\.(mp4|jpg|jpeg|png|webp|gif)")

    /** 상대가 거절했거나 받을 수 없는 이유 */
    class Refused(msg: String) : IOException(msg)

    class Item(val name: String, val size: Long, val open: () -> InputStream)
    class Entry(val name: String, val size: Long)

    fun validName(name: String) = NAME_RE.matches(name)

    fun writeJson(l: Link, o: JSONObject) {
        val b = o.toString().toByteArray()
        l.out.writeInt(b.size)
        l.out.write(b)
        l.out.flush()
    }

    fun readJson(l: Link): JSONObject {
        val n = l.input.readInt()
        if (n !in 2..MAX_JSON) throw IOException("잘못된 요청이에요")
        val b = ByteArray(n)
        l.input.readFully(b)
        return try { JSONObject(String(b)) } catch (e: org.json.JSONException) { throw IOException("잘못된 요청이에요") }
    }

    fun refuse(l: Link, why: String) = writeJson(l, JSONObject().put("ok", false).put("why", why))

    /** ok 가 아니면 이유와 함께 Refused */
    fun readOk(l: Link): JSONObject {
        val r = readJson(l)
        if (!r.optBoolean("ok")) throw Refused(r.optString("why").take(100).ifBlank { "상대가 받지 않았어요" })
        return r
    }

    /** @return 실제로 보낸 개수 (상대가 이미 가진 파일은 빼고) */
    fun send(l: Link, items: List<Item>, onProgress: (Int, Int, Long, Long) -> Unit): Int {
        val out = l.out
        val files = JSONArray()
        items.forEach { files.put(JSONObject().put("name", it.name).put("size", it.size)) }
        writeJson(l, JSONObject().put("files", files))

        l.sock.soTimeout = 75_000 // 상대가 수락을 누를 때까지
        val reply = readOk(l)
        val arr = reply.optJSONArray("need") ?: JSONArray()
        val need = (0 until arr.length()).map { arr.optInt(it, -1) }
        if (need.any { it !in items.indices } || need.distinct().size != need.size) throw IOException("잘못된 응답이에요")

        l.sock.soTimeout = 300_000 // 큰 파일은 상대가 저장하는 데 시간이 걸림
        val total = need.sumOf { items[it].size }
        var done = 0L
        val buf = ByteArray(64 * 1024)
        need.forEachIndexed { k, idx ->
            val item = items[idx]
            item.open().use { src ->
                var left = item.size
                while (left > 0) {
                    val n = src.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n < 0) throw IOException("파일을 끝까지 읽지 못했어요")
                    out.write(buf, 0, n)
                    left -= n
                    done += n
                    onProgress(k + 1, need.size, done, total)
                }
            }
            out.flush()
            if (l.input.readByte().toInt() != 1) throw IOException("상대가 저장하지 못했어요")
        }
        return need.size
    }

    /** 상대가 보낸 목록 읽기. 이름과 크기는 믿지 않고 모두 검사한다. */
    fun readOffer(l: Link): List<Entry> {
        val arr = readJson(l).optJSONArray("files") ?: JSONArray()
        if (arr.length() > MAX_FILES) throw IOException("잘못된 요청이에요")
        val files = (0 until arr.length()).map {
            val f = arr.optJSONObject(it) ?: throw IOException("잘못된 요청이에요")
            Entry(f.optString("name"), f.optLong("size", -1))
        }
        if (files.any { !validName(it.name) || it.size !in 1..MAX_SIZE } || files.distinctBy { it.name }.size != files.size) {
            throw IOException("잘못된 요청이에요")
        }
        return files
    }

    /** 수락한 뒤 필요한 파일만 받기. 하나 받을 때마다 save 로 저장하고 확인을 보낸다. */
    fun receive(l: Link, files: List<Entry>, need: List<Int>, dir: File, save: (String, File) -> Unit, onProgress: (Int, Int, Long, Long) -> Unit): Int {
        val total = need.sumOf { files[it].size }
        val largest = need.maxOfOrNull { files[it].size } ?: 0L
        if (dir.usableSpace < total + largest) {
            refuse(l, "상대 폰의 저장 공간이 부족해요")
            throw IOException("저장 공간이 부족해요")
        }
        val out = l.out
        val inp = l.input
        l.sock.soTimeout = 30_000
        writeJson(l, JSONObject().put("ok", true).put("need", JSONArray(need)))
        var done = 0L
        val buf = ByteArray(64 * 1024)
        need.forEachIndexed { k, idx ->
            val f = files[idx]
            val tmp = File(dir, "recv-${UUID.randomUUID()}.part")
            try {
                tmp.outputStream().use { o ->
                    var left = f.size
                    while (left > 0) {
                        val n = inp.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                        if (n < 0) throw IOException("연결이 끊겼어요")
                        o.write(buf, 0, n)
                        left -= n
                        done += n
                        onProgress(k + 1, need.size, done, total)
                    }
                }
                save(f.name, tmp)
            } finally {
                tmp.delete()
            }
            out.writeByte(1)
            out.flush()
        }
        return need.size
    }
}
