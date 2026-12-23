package id.meowku.meowkit.data

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.UUID
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cookie guest (sesi impor template) yang tetap ada antar-permintaan.
 * Implementasi Android memakai SharedPreferences (lihat TemplateApi),
 * sedangkan jalur tanpa Context (mis. loader job) cukup memakai
 * memori proses di [TvProtocol].
 */
interface TvCookieStore {
    fun load(): String?
    fun save(cookie: String)
}

/** Hasil satu permintaan API templateviral: kode HTTP, JSON (bila ada), pesan error. */
class TvResponse(
    val code: Int,
    val json: JSONObject?,
    val error: String?
) {
    val isOk: Boolean get() = code in 200..299
}

/**
 * Klien protokol v2 templateviral.web.id (per 23 Des 2026).
 *
 * Server memakai JSON terenkripsi HPKE mode_base:
 * - KEM DHKEM(P-256, HKDF-SHA256) (id 0x0010), KDF HKDF-SHA256,
 *   AEAD AES-256-GCM (id 0x0001/0x0002), info "TemplateViral private JSON v2".
 * - Handshake: GET /api/watermark/key memasang cookie guest
 *   `__Host-tv-page` dan mengembalikan public id kunci server
 *   (`base64url(x).base64url(y)`, P-256 uncompressed).
 * - Setiap permintaan membawa header `x-tv-proto: 2`, `x-tv-reply`
 *   (public id kunci sementara klien), `x-tv-request` (UUID), dan
 *   `x-tv-compress: gzip`; body POST dienkripsi ke kunci server dan
 *   dikirim sebagai `application/octet-stream` dengan `x-tv-key`.
 * - AAD request = `"{reqId}|{METHOD}|{path+query}|{replyPublicId}"`,
 *   AAD respons = AAD request + `"|{statusCode}"`. Respons berisi
 *   65 byte kunci ephemeral server diikuti ciphertext+tag.
 * - Body bisa di-gzip (magic 1f 8b) sebelum dienkripsi.
 *
 * Semua unduhan aset (/am/..., /media/..., /font/...) sekarang wajib
 * membawa `?s={assetSig}` dari GET /api/t/{id}/job (tanpa itu 403).
 */
object TvProtocol {

    const val BASE = "https://templateviral.web.id"
    private const val UA = "MeowkitApp/0.6.12 (Android)"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    private val HPKE_V1 = "HPKE-v1".toByteArray(Charsets.UTF_8)
    private val SUITE_KEM =
        "KEM".toByteArray(Charsets.UTF_8) + byteArrayOf(0x00, 0x10)
    private val SUITE_HPKE =
        "HPKE".toByteArray(Charsets.UTF_8) +
            byteArrayOf(0x00, 0x10, 0x00, 0x01, 0x00, 0x02)
    private val TV_INFO = "TemplateViral private JSON v2".toByteArray(Charsets.UTF_8)
    private val ZERO_SALT = ByteArray(32)

    private var replyKey: PrivateKey? = null
    private var replyPublicId: String? = null
    private var replyPublicRaw: ByteArray? = null
    private var serverKeyId: String? = null
    private var serverKeyRaw: ByteArray? = null
    private var memoryCookie: String? = null

    private val ecParams: ECParameterSpec by lazy {
        val ap = AlgorithmParameters.getInstance("EC")
        ap.init(ECGenParameterSpec("secp256r1"))
        ap.getParameterSpec(ECParameterSpec::class.java)
    }

    fun get(store: TvCookieStore?, path: String): TvResponse =
        request(store, "GET", path, null)

    fun post(store: TvCookieStore?, path: String, body: JSONObject): TvResponse =
        request(store, "POST", path, body)

    /**
     * Satu permintaan JSON ke API templateviral (protokol v2).
     * [store] boleh null: cookie hanya bertahan di memori proses.
     * Melempar exception hanya untuk gangguan jaringan/persepsi data;
     * status HTTP non-2xx dikembalikan lewat [TvResponse.code].
     */
    @Synchronized
    fun request(
        store: TvCookieStore?,
        method: String,
        path: String,
        body: JSONObject? = null
    ): TvResponse {
        ensureReplyKey()
        var cookie = memoryCookie ?: store?.load()
        if (cookie.isNullOrBlank()) {
            cookie = refreshServerKey(cookie)
        }
        val reqId = UUID.randomUUID().toString()
        val aadBase = "$reqId|$method|$path|$replyPublicId"
        var attempt = 0
        while (true) {
            attempt++
            var payload: ByteArray? = null
            if (body != null) {
                if (serverKeyRaw == null || serverKeyId == null) {
                    cookie = refreshServerKey(cookie)
                }
                payload = hpkeSeal(
                    serverKeyRaw!!,
                    aadBase.toByteArray(Charsets.UTF_8),
                    body.toString().toByteArray(Charsets.UTF_8)
                )
            }
            val conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = method
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", "$BASE/")
                setRequestProperty("Origin", BASE)
                setRequestProperty("Accept", "application/json")
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                setRequestProperty("x-tv-proto", "2")
                setRequestProperty("x-tv-reply", replyPublicId)
                setRequestProperty("x-tv-request", reqId)
                setRequestProperty("x-tv-compress", "gzip")
                if (payload != null) {
                    doOutput = true
                    setRequestProperty("x-tv-key", serverKeyId)
                    setRequestProperty("Content-Type", "application/octet-stream")
                }
            }
            try {
                if (payload != null) conn.outputStream.use { it.write(payload) }
                val code = conn.responseCode
                cookie = mergeCookie(cookie, conn)
                memoryCookie = cookie
                if (!cookie.isNullOrBlank()) store?.save(cookie)
                val keyHdr = conn.getHeaderField("x-tv-key")
                if (!keyHdr.isNullOrBlank() && keyHdr != serverKeyId) {
                    runCatching {
                        serverKeyRaw = publicIdToRaw(keyHdr)
                        serverKeyId = keyHdr
                    }
                }
                val ctype = (conn.contentType ?: "")
                    .substringBefore(';').trim().lowercase()
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val raw = stream?.use { it.readBytes() } ?: ByteArray(0)
                if (ctype != "application/octet-stream") {
                    val text = String(raw, Charsets.UTF_8)
                    val json = runCatching { JSONObject(text) }.getOrNull()
                    if ((code == 409 || code == 403) && attempt < 3) {
                        // Kunci server mungkin sudah diganti: ambil ulang lalu coba lagi.
                        serverKeyId = null
                        serverKeyRaw = null
                        cookie = refreshServerKey(cookie)
                        continue
                    }
                    val err = if (code in 200..299) null else (
                        json?.optString("error")?.takeIf { it.isNotBlank() }
                            ?: text.trim().ifBlank { "HTTP $code" }
                        )
                    return TvResponse(code, json, err)
                }
                if (raw.size <= 65) {
                    throw IllegalStateException("Respons template tidak lengkap (HTTP $code)")
                }
                val encPub = raw.copyOfRange(0, 65)
                val ct = raw.copyOfRange(65, raw.size)
                val priv = replyKey
                    ?: throw IllegalStateException("Kunci klien belum siap")
                val pubRaw = replyPublicRaw
                    ?: throw IllegalStateException("Kunci klien belum siap")
                val plain = hpkeOpen(
                    encPub,
                    "$aadBase|$code".toByteArray(Charsets.UTF_8),
                    ct,
                    priv,
                    pubRaw
                )
                val bytes = if (plain.size > 2 &&
                    plain[0] == 0x1f.toByte() && plain[1] == 0x8b.toByte()
                ) {
                    GZIPInputStream(plain.inputStream()).use { it.readBytes() }
                } else {
                    plain
                }
                val json = JSONObject(String(bytes, Charsets.UTF_8))
                val err = if (code in 200..299) null else (
                    json.optString("error").takeIf { it.isNotBlank() }
                        ?: "HTTP $code"
                    )
                return TvResponse(code, json, err)
            } finally {
                conn.disconnect()
            }
        }
    }

    // ------------------------------------------------------------ handshake

    /** Ambil kunci publik server + cookie guest baru. Return cookie gabungan. */
    private fun refreshServerKey(cookie: String?): String {
        val conn = (URL("$BASE/api/watermark/key").openConnection()
            as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Referer", "$BASE/")
            setRequestProperty("x-tv-proto", "2")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Kunci templateviral gagal diambil (HTTP $code)")
            }
            val merged = mergeCookie(cookie, conn)
            memoryCookie = merged
            val publicId = conn.inputStream
                .use { it.bufferedReader().readText() }.trim()
            serverKeyRaw = publicIdToRaw(publicId)
            serverKeyId = publicId
            return merged ?: ""
        } finally {
            conn.disconnect()
        }
    }

    private fun mergeCookie(existing: String?, conn: HttpURLConnection): String? {
        val setCookies = conn.headerFields.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
        if (setCookies.isEmpty()) return existing
        val map = LinkedHashMap<String, String>()
        existing?.split(";")?.forEach { part ->
            val trimmed = part.trim()
            if (trimmed.isNotEmpty() && trimmed.contains('=')) {
                map[trimmed.substringBefore('=')] = trimmed
            }
        }
        for (raw in setCookies) {
            val first = raw.substringBefore(';').trim()
            if (!first.contains('=')) continue
            map[first.substringBefore('=')] = first
        }
        return map.values.joinToString("; ")
    }

    // ------------------------------------------------------------ HPKE

    private fun ensureReplyKey() {
        if (replyKey != null && replyPublicId != null) return
        val (priv, raw) = newKeyPairRaw()
        replyKey = priv
        replyPublicRaw = raw
        replyPublicId = b64Url(raw.copyOfRange(1, 33)) + "." +
            b64Url(raw.copyOfRange(33, 65))
    }

    /** Buat kunci P-256 baru: (private, public uncompressed 65 byte). */
    internal fun newKeyPairRaw(): Pair<PrivateKey, ByteArray> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        return kp.private to rawPublicKey(kp.public as ECPublicKey)
    }

    private fun rawPublicKey(pub: ECPublicKey): ByteArray =
        concat(
            byteArrayOf(0x04),
            fixed32(pub.w.affineX),
            fixed32(pub.w.affineY)
        )

    private fun fixed32(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    private fun publicIdToRaw(publicId: String): ByteArray {
        val parts = publicId.trim().split(".")
        if (parts.size != 2) {
            throw IllegalStateException("Format kunci publik server tidak dikenali")
        }
        val x = b64UrlDecode(parts[0])
        val y = b64UrlDecode(parts[1])
        if (x.size != 32 || y.size != 32) {
            throw IllegalStateException("Ukuran kunci publik server tidak dikenali")
        }
        return concat(byteArrayOf(0x04), x, y)
    }

    private fun ecdh(priv: PrivateKey, peerRaw: ByteArray): ByteArray {
        if (peerRaw.size != 65 || peerRaw[0] != 0x04.toByte()) {
            throw IllegalStateException("Kunci publik ephemeral tidak valid")
        }
        val x = BigInteger(1, peerRaw.copyOfRange(1, 33))
        val y = BigInteger(1, peerRaw.copyOfRange(33, 65))
        val pub = KeyFactory.getInstance("EC")
            .generatePublic(ECPublicKeySpec(ECPoint(x, y), ecParams))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(pub, true)
        return ka.generateSecret()
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray =
        hmacSha256(if (salt.isNotEmpty()) salt else ZERO_SALT, ikm)

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, len: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var prev = ByteArray(0)
        var counter = 1
        while (out.size() < len) {
            prev = hmacSha256(prk, concat(prev, info, byteArrayOf(counter.toByte())))
            out.write(prev)
            counter++
        }
        return out.toByteArray().copyOf(len)
    }

    private fun labeledExtract(
        suite: ByteArray,
        salt: ByteArray,
        label: String,
        ikm: ByteArray
    ): ByteArray = hkdfExtract(
        salt,
        concat(HPKE_V1, suite, label.toByteArray(Charsets.UTF_8), ikm)
    )

    private fun labeledExpand(
        suite: ByteArray,
        prk: ByteArray,
        label: String,
        info: ByteArray,
        len: Int
    ): ByteArray {
        val l = byteArrayOf((len shr 8).toByte(), (len and 0xff).toByte())
        return hkdfExpand(
            prk,
            concat(l, HPKE_V1, suite, label.toByteArray(Charsets.UTF_8), info),
            len
        )
    }

    private fun deriveKemSecret(dh: ByteArray, kemContext: ByteArray): ByteArray {
        val prk = labeledExtract(SUITE_KEM, ByteArray(0), "eae_prk", dh)
        return labeledExpand(SUITE_KEM, prk, "shared_secret", kemContext, 32)
    }

    private fun keySchedule(sharedSecret: ByteArray): Pair<ByteArray, ByteArray> {
        val pskIdHash =
            labeledExtract(SUITE_HPKE, ByteArray(0), "psk_id_hash", ByteArray(0))
        val infoHash = labeledExtract(SUITE_HPKE, ByteArray(0), "info_hash", TV_INFO)
        val ksCtx = concat(byteArrayOf(0x00), pskIdHash, infoHash)
        val secret = labeledExtract(SUITE_HPKE, sharedSecret, "secret", ByteArray(0))
        val key = labeledExpand(SUITE_HPKE, secret, "key", ksCtx, 32)
        val baseNonce = labeledExpand(SUITE_HPKE, secret, "base_nonce", ksCtx, 12)
        return key to baseNonce
    }

    internal fun hpkeSeal(
        serverPubRaw: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray
    ): ByteArray {
        val (ephPriv, encPub) = newKeyPairRaw()
        val dh = ecdh(ephPriv, serverPubRaw)
        val kemContext = concat(encPub, serverPubRaw)
        val sharedSecret = deriveKemSecret(dh, kemContext)
        val (key, baseNonce) = keySchedule(sharedSecret)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, baseNonce)
        )
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext)
        return concat(encPub, ct)
    }

    internal fun hpkeOpen(
        encPub: ByteArray,
        aad: ByteArray,
        ciphertextWithTag: ByteArray,
        recipientKey: PrivateKey,
        recipientPubRaw: ByteArray
    ): ByteArray {
        val dh = ecdh(recipientKey, encPub)
        val kemContext = concat(encPub, recipientPubRaw)
        val sharedSecret = deriveKemSecret(dh, kemContext)
        val (key, baseNonce) = keySchedule(sharedSecret)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, baseNonce)
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithTag)
    }

    // ------------------------------------------------------------ util

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return out.toByteArray()
    }

    private const val B64_URL =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private fun b64Url(bytes: ByteArray): String {
        val sb = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i + 2 < bytes.size) {
            val n = ((bytes[i].toInt() and 0xff) shl 16) or
                ((bytes[i + 1].toInt() and 0xff) shl 8) or
                (bytes[i + 2].toInt() and 0xff)
            sb.append(B64_URL[(n ushr 18) and 63])
                .append(B64_URL[(n ushr 12) and 63])
                .append(B64_URL[(n ushr 6) and 63])
                .append(B64_URL[n and 63])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val n = (bytes[i].toInt() and 0xff) shl 16
                sb.append(B64_URL[(n ushr 18) and 63])
                    .append(B64_URL[(n ushr 12) and 63])
            }
            2 -> {
                val n = ((bytes[i].toInt() and 0xff) shl 16) or
                    ((bytes[i + 1].toInt() and 0xff) shl 8)
                sb.append(B64_URL[(n ushr 18) and 63])
                    .append(B64_URL[(n ushr 12) and 63])
                    .append(B64_URL[(n ushr 6) and 63])
            }
        }
        return sb.toString()
    }

    private fun b64UrlDecode(s: String): ByteArray {
        val out = ByteArrayOutputStream()
        var buf = 0
        var bits = 0
        for (c in s) {
            if (c == '=') break
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '-' -> 62
                '_' -> 63
                else -> -1
            }
            if (v < 0) continue
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf ushr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }
}
