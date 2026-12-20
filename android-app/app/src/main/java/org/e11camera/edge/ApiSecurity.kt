package org.e11camera.edge

import fi.iki.elonen.NanoHTTPD
import java.security.MessageDigest

/**
 * 局域网 API 鉴权。
 *
 * token 由部署者写入 /data/local/tmp/e11-edge-camera/api_token。文件不存在或为空时
 * 保持兼容模式，不启用鉴权；启用后接受 Authorization: Bearer <token>。
 */
class ApiSecurity(
    private val tokenPath: String = "/data/local/tmp/e11-edge-camera/api_token"
) {
    val token: String by lazy {
        // 设备没有 su（如 M11）时 ShellUtil 返回 ERROR 前缀，不能当成 token，
        // 否则会误启用鉴权并把所有请求判为未授权。
        val raw = ShellUtil.execSu("cat $tokenPath 2>/dev/null").trim()
        if (raw.isEmpty() || raw.startsWith("ERROR:")) "" else raw.substringBefore('\n').trim()
    }

    val isEnabled: Boolean
        get() = token.isNotEmpty()

    fun isAuthorized(session: NanoHTTPD.IHTTPSession): Boolean {
        if (!isEnabled) return true
        val header = session.headers["authorization"].orEmpty()
        val supplied = if (header.startsWith("Bearer ", ignoreCase = true)) {
            header.substringAfter(" ").trim()
        } else {
            session.parms["token"].orEmpty()
        }
        return MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8),
            supplied.toByteArray(Charsets.UTF_8)
        )
    }
}
