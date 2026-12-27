package org.e11camera.edge

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 无状态 HMAC token：签发与控制 API token、视频访问 token。
 *
 * secret 来自 CredentialsStore；改密轮换 secret 会使所有已签发 token 失效。
 * token 跨应用重启有效（secret 持久化）。
 */
class TokenManager(private val credentials: CredentialsStore) {
    companion object {
        const val API_TOKEN_TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val VIDEO_TOKEN_TTL_MS = 7L * 24 * 60 * 60 * 1000
    }

    /** 签发控制 API token。 */
    fun issueApiToken(): String = issue("api", API_TOKEN_TTL_MS)

    /** 签发视频访问 token（用于 HLS / WebRTC / RTSP 的 password 字段）。 */
    fun issueVideoToken(): String = issue("video", VIDEO_TOKEN_TTL_MS)

    fun validateApiToken(token: String): Boolean = validate("api", token)

    fun validateVideoToken(token: String): Boolean = validate("video", token)

    private fun issue(kind: String, ttlMs: Long): String {
        val secret = credentials.get().secret
        val expiry = System.currentTimeMillis() + ttlMs
        val payload = "$kind:$expiry"
        val b64Payload = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
        val sig = hmac(secret, b64Payload)
        val b64Sig = Base64.getUrlEncoder().withoutPadding().encodeToString(sig)
        return "$b64Payload.$b64Sig"
    }

    private fun validate(kind: String, token: String): Boolean {
        if (token.isBlank()) return false
        val parts = token.split(".")
        if (parts.size != 2) return false
        val secret = credentials.get().secret
        val expected = hmac(secret, parts[0])
        val supplied = try {
            Base64.getUrlDecoder().decode(parts[1])
        } catch (e: Exception) {
            return false
        }
        if (!MessageDigest.isEqual(expected, supplied)) return false
        val payload = try {
            String(Base64.getUrlDecoder().decode(parts[0]), Charsets.UTF_8)
        } catch (e: Exception) {
            return false
        }
        val idx = payload.indexOf(':')
        if (idx < 0) return false
        if (payload.substring(0, idx) != kind) return false
        val expiry = payload.substring(idx + 1).toLongOrNull() ?: return false
        return System.currentTimeMillis() < expiry
    }

    private fun hmac(secret: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }
}
