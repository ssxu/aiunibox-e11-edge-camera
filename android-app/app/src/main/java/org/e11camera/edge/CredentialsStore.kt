package org.e11camera.edge

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 设备凭证存储：用户名 + 加盐哈希密码 + 签发 token 的密钥。
 *
 * 文件缺失时使用默认 admin/admin，首次读取时落盘。改密会轮换 secret，
 * 使所有已签发的 API / 视频 token 立即失效。
 */
class CredentialsStore(
    private val file: File
) {
    companion object {
        const val DEFAULT_USERNAME = "admin"
        const val DEFAULT_PASSWORD = "admin"
        private const val TAG = "CredentialsStore"
        private const val PBKDF2_ITERATIONS = 10_000
        private const val KEY_LENGTH = 256
    }

    data class Credentials(
        val username: String,
        val salt: ByteArray,
        val hash: ByteArray,
        val secret: ByteArray
    )

    @Volatile
    private var cached: Credentials? = null

    @Synchronized
    fun get(): Credentials {
        cached?.let { return it }
        val loaded = load() ?: default()
        cached = loaded
        return loaded
    }

    /** 校验用户名密码。 */
    @Synchronized
    fun verify(username: String, password: String): Boolean {
        val c = get()
        if (!MessageDigest.isEqual(c.username.toByteArray(Charsets.UTF_8), username.toByteArray(Charsets.UTF_8))) {
            return false
        }
        val h = hashPassword(password, c.salt)
        return MessageDigest.isEqual(c.hash, h)
    }

    /**
     * 修改密码：校验当前凭证后更新哈希并轮换 secret。
     * 返回新凭证；失败（当前凭证错误或新密码为空）返回 null。
     */
    @Synchronized
    fun changePassword(
        currentUsername: String,
        currentPassword: String,
        newUsername: String,
        newPassword: String
    ): Credentials? {
        if (!verify(currentUsername, currentPassword)) return null
        val trimmedUser = newUsername.trim().ifBlank { currentUsername }
        if (newPassword.isBlank()) return null
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val creds = Credentials(trimmedUser, salt, hashPassword(newPassword, salt), secret)
        save(creds)
        cached = creds
        return creds
    }

    private fun load(): Credentials? {
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            Credentials(
                username = json.getString("username"),
                salt = Base64.decode(json.getString("salt"), Base64.NO_WRAP),
                hash = Base64.decode(json.getString("hash"), Base64.NO_WRAP),
                secret = Base64.decode(json.getString("secret"), Base64.NO_WRAP)
            )
        } catch (e: Exception) {
            Log.e(TAG, "读取凭证失败，回退默认", e)
            null
        }
    }

    private fun default(): Credentials {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val creds = Credentials(DEFAULT_USERNAME, salt, hashPassword(DEFAULT_PASSWORD, salt), secret)
        save(creds)
        return creds
    }

    private fun save(c: Credentials) {
        file.parentFile?.mkdirs()
        val json = JSONObject()
            .put("username", c.username)
            .put("salt", Base64.encodeToString(c.salt, Base64.NO_WRAP))
            .put("hash", Base64.encodeToString(c.hash, Base64.NO_WRAP))
            .put("secret", Base64.encodeToString(c.secret, Base64.NO_WRAP))
        file.writeText(json.toString())
        try {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        } catch (_: Exception) {
        }
    }

    private fun hashPassword(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return factory.generateSecret(spec).encoded
    }
}
