package org.e11camera.edge

import fi.iki.elonen.NanoHTTPD
import java.util.Base64

/**
 * 局域网管理接口与页面的 HTTP Basic 鉴权。
 *
 * 用户名/密码保存在应用私有目录，可在管理界面修改（见 CredentialsStore）。
 */
class ApiSecurity(
    private val store: CredentialsStore
) {
    val isEnabled: Boolean = true

    val username: String
        get() = store.username

    fun update(currentUser: String, currentPass: String, newUser: String, newPass: String): Boolean =
        store.update(currentUser, currentPass, newUser, newPass)

    fun isAuthorized(session: NanoHTTPD.IHTTPSession): Boolean {
        val header = session.headers["authorization"].orEmpty()
        if (!header.startsWith("Basic ", ignoreCase = true)) return false
        val decoded = try {
            String(Base64.getDecoder().decode(header.substring(6).trim()), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val separator = decoded.indexOf(':')
        if (separator <= 0) return false
        return store.verify(decoded.substring(0, separator), decoded.substring(separator + 1))
    }
}
