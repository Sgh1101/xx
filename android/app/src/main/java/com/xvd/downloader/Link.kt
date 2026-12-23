package com.xvd.downloader

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 두 폰 사이의 암호화된 연결 (AES-GCM).
 * - 처음 만난 폰: ECDH 로 열쇠를 만들고, 양쪽 화면의 확인 번호가 같으면 중간에 끼어든 사람이 없는 것
 * - 승인해 둔 폰: 저장한 열쇠를 가진 폰만 통과
 */
class Link private constructor(
    val sock: Socket, val key: ByteArray, val peer: Pairs.Peer?, client: Boolean, salt: ByteArray
) : AutoCloseable {

    companion object {
        private const val MAGIC = 0x58564432 // "XVD2"
        private const val FRAME = 32 * 1024
        private const val PUB_LEN = 91 // P-256 공개키(X.509)

        private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                parts.forEach { update(it) }
                doFinal()
            }

        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        private fun newKeys() = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }
        private fun read(inp: DataInputStream, n: Int) = ByteArray(n).also { inp.readFully(it) }

        private fun agree(mine: java.security.KeyPair, other: ByteArray, transcript: ByteArray): ByteArray = try {
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(other))
            val secret = KeyAgreement.getInstance("ECDH").run { init(mine.private); doPhase(pub, true); generateSecret() }
            hmac(secret, transcript)
        } catch (e: GeneralSecurityException) {
            throw IOException("보안 연결에 실패했어요", e)
        }

        /** 연결을 건 쪽. peer 가 있으면 승인해 둔 폰으로 연결 */
        fun open(sock: Socket, myId: String, peer: Pairs.Peer?): Link {
            sock.soTimeout = 10_000
            val out = DataOutputStream(sock.getOutputStream())
            val inp = DataInputStream(sock.getInputStream())
            out.writeInt(MAGIC)
            if (peer != null) {
                val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
                out.writeByte(1); out.write(myId.toByteArray()); out.write(nonce); out.flush()
                if (inp.readByte().toInt() != 1) throw Transfer.Refused("상대 폰에서 연결이 끊겨 있어요. 다시 연결해 주세요")
                return Link(sock, peer.key, peer, true, nonce + read(inp, 16))
            }
            val kp = newKeys()
            val pub = kp.public.encoded
            // 번호를 끼워 맞추지 못하도록 내 공개키의 해시를 먼저 약속
            out.writeByte(0); out.write(sha(pub)); out.flush()
            val other = read(inp, PUB_LEN)
            out.write(pub); out.flush()
            return Link(sock, agree(kp, other, pub + other), null, true, ByteArray(0))
        }

        /** 연결을 받은 쪽 */
        fun accept(sock: Socket, find: (String) -> Pairs.Peer?): Link {
            sock.soTimeout = 10_000
            val out = DataOutputStream(sock.getOutputStream())
            val inp = DataInputStream(sock.getInputStream())
            if (inp.readInt() != MAGIC) throw IOException("잘못된 요청이에요")
            when (inp.readByte().toInt()) {
                1 -> {
                    val id = String(read(inp, 16), Charsets.US_ASCII)
                    val nonce = read(inp, 16)
                    val peer = find(id)
                    if (peer == null) { out.writeByte(0); out.flush(); throw IOException("승인하지 않은 폰이에요") }
                    val mine = ByteArray(16).also { SecureRandom().nextBytes(it) }
                    out.writeByte(1); out.write(mine); out.flush()
                    return Link(sock, peer.key, peer, false, nonce + mine)
                }
                0 -> {
                    val commit = read(inp, 32)
                    val kp = newKeys()
                    val pub = kp.public.encoded
                    out.write(pub); out.flush()
                    val other = read(inp, PUB_LEN)
                    if (!MessageDigest.isEqual(sha(other), commit)) throw IOException("보안 연결에 실패했어요")
                    return Link(sock, agree(kp, other, other + pub), null, false, ByteArray(0))
                }
                else -> throw IOException("잘못된 요청이에요")
            }
        }
    }

    /** 양쪽 화면에 똑같이 보여야 하는 6자리 번호 */
    val code: String = hmac(key, "code".toByteArray()).let { h ->
        val n = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
        "%06d".format(n % 1_000_000)
    }

    /** 승인했을 때 저장할 열쇠 */
    val pairKey: ByteArray get() = hmac(key, "pair".toByteArray())

    private val c2s = SecretKeySpec(hmac(key, "c2s".toByteArray(), salt), "AES")
    private val s2c = SecretKeySpec(hmac(key, "s2c".toByteArray(), salt), "AES")
    private val rawOut = DataOutputStream(sock.getOutputStream().buffered(FRAME + 64))
    private val rawIn = DataInputStream(sock.getInputStream().buffered(FRAME + 64))

    private fun cipher(mode: Int, k: SecretKeySpec, n: Long): Cipher {
        val iv = ByteArray(12)
        for (i in 0 until 8) iv[4 + i] = (n ushr (56 - 8 * i)).toByte()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, k, GCMParameterSpec(128, iv)) }
    }

    val out = DataOutputStream(object : OutputStream() {
        private val k = if (client) c2s else s2c
        private val buf = ByteArray(FRAME)
        private var len = 0
        private var seq = 0L
        private fun frame() {
            if (len == 0) return
            val ct = cipher(Cipher.ENCRYPT_MODE, k, seq++).doFinal(buf, 0, len)
            rawOut.writeInt(ct.size); rawOut.write(ct)
            len = 0
        }
        override fun write(b: Int) { buf[len++] = b.toByte(); if (len == FRAME) frame() }
        override fun write(b: ByteArray, off: Int, n: Int) {
            var o = off
            var left = n
            while (left > 0) {
                val c = minOf(left, FRAME - len)
                System.arraycopy(b, o, buf, len, c)
                len += c; o += c; left -= c
                if (len == FRAME) frame()
            }
        }
        override fun flush() { frame(); rawOut.flush() }
    })

    val input = DataInputStream(object : InputStream() {
        private val k = if (client) s2c else c2s
        private var buf = ByteArray(0)
        private var pos = 0
        private var seq = 0L
        private fun fill(): Boolean {
            if (pos < buf.size) return true
            val n = try { rawIn.readInt() } catch (e: EOFException) { return false }
            if (n !in 17..FRAME + 16) throw IOException("잘못된 데이터예요")
            val ct = ByteArray(n)
            rawIn.readFully(ct)
            buf = try { cipher(Cipher.DECRYPT_MODE, k, seq++).doFinal(ct) } catch (e: GeneralSecurityException) { throw IOException("보안 확인에 실패했어요", e) }
            pos = 0
            return true
        }
        override fun read(): Int = if (fill()) buf[pos++].toInt() and 0xff else -1
        override fun read(b: ByteArray, off: Int, n: Int): Int {
            if (n == 0) return 0
            if (!fill()) return -1
            val c = minOf(n, buf.size - pos)
            System.arraycopy(buf, pos, b, off, c)
            pos += c
            return c
        }
    })

    override fun close() { runCatching { sock.close() } }
}
