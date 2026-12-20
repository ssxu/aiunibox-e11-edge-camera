package org.e11camera.edge

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 局域网管理界面凭据：用户名 + 密码（PBKDF2 哈希），存放在应用私有目录。
 *
 * 首次使用为 admin/admin，需在管理界面修改；修改需验证当前凭据。
 */
class CredentialsStore(
    private val file: File,
    private val mediaAuthFile: File? = null,
) {

    data class Credentials(
        val username: String,
        val salt: ByteArray,
        val hash: ByteArray,
    )

    private val random = SecureRandom()

    init {
        // 立即加载/生成默认凭据，确保 MediaMTX 启动时能读到。
        load()
    }

    val username: String
        get() = load().username

    fun verify(username: String, password: String): Boolean {
        val stored = load()
        if (!stored.username.equals(username, ignoreCase = false)) return false
        val candidate = hash(password, stored.salt)
        return MessageDigest.isEqual(stored.hash, candidate)
    }

    /** 验证当前凭据后写入新的用户名密码，成功返回 true。 */
    fun update(currentUser: String, currentPass: String, newUser: String, newPass: String): Boolean {
        if (!verify(currentUser, currentPass)) return false
        if (newUser.isBlank() || newPass.isEmpty()) return false
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val credentials = Credentials(newUser.trim(), salt, hash(newPass, salt))
        return try {
            file.parentFile?.mkdirs()
            file.writeText(encode(credentials))
            writeMediaAuth(credentials.username, newPass)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** MediaMTX 与 hook 脚本需要凭据：明文 JSON + hook 用的 base64(user:pass)。 */
    private fun writeMediaAuth(username: String, password: String) {
        val target = mediaAuthFile ?: return
        try {
            target.parentFile?.mkdirs()
            target.writeText(
                JSONObject()
                    .put("user", username)
                    .put("pass", password)
                    .toString()
            )
            File(target.parentFile, "mediamtx-hooks-auth.txt").writeText(
                Base64.getEncoder()
                    .encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
            )
        } catch (_: Throwable) {
        }
    }

    private fun encode(credentials: Credentials): String = JSONObject()
        .put("username", credentials.username)
        .put("salt", Base64.getEncoder().encodeToString(credentials.salt))
        .put("hash", Base64.getEncoder().encodeToString(credentials.hash))
        .toString()

    private fun load(): Credentials {
        if (file.isFile) {
            try {
                val obj = JSONObject(file.readText())
                return Credentials(
                    obj.getString("username"),
                    Base64.getDecoder().decode(obj.getString("salt")),
                    Base64.getDecoder().decode(obj.getString("hash")),
                )
            } catch (_: Throwable) {
                // 损坏的凭据文件回退到默认值，避免设备被锁死。
            }
        }
        return defaultCredentials()
    }

    private fun defaultCredentials(): Credentials {
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val credentials = Credentials("admin", salt, hash("admin", salt))
        try {
            file.parentFile?.mkdirs()
            file.writeText(encode(credentials))
            writeMediaAuth(credentials.username, "admin")
        } catch (_: Throwable) {
        }
        return credentials
    }

    private fun hash(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, 10_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec)
            .encoded
    }
}
