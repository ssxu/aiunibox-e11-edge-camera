package org.e11camera.edge

import fi.iki.elonen.NanoHTTPD

/**
 * 局域网 API 鉴权。
 *
 * 用户名密码经 /api/login 换取 HMAC token；改密轮换密钥后旧 token 失效。
 * 受保护接口接受 Authorization: Bearer <token> 或 ?token=<token>。
 * 仅本机（127.0.0.1）可访问的内部端点免 token，供 root 脚本与 MediaMTX 回调使用。
 */
class ApiSecurity(
    val credentials: CredentialsStore,
    val tokens: TokenManager
) {
    fun isPublic(uri: String): Boolean = uri in PUBLIC_PATHS

    fun isLocalOnly(uri: String): Boolean = uri in LOCAL_ONLY_PATHS

    fun isLocal(session: NanoHTTPD.IHTTPSession): Boolean {
        val ip = session.remoteIpAddress ?: return false
        return ip == "127.0.0.1" || ip == "::1" || ip == "0:0:0:0:0:0:0:1"
    }

    fun isAuthorized(session: NanoHTTPD.IHTTPSession): Boolean {
        val header = session.headers["authorization"].orEmpty()
        val supplied = if (header.startsWith("Bearer ", ignoreCase = true)) {
            header.substringAfter(" ").trim()
        } else {
            session.parms["token"].orEmpty()
        }
        return tokens.validateApiToken(supplied)
    }

    companion object {
        /** 公开路径：控制页、设备标识、登录。 */
        val PUBLIC_PATHS = setOf("/", "/index.html", "/api/info", "/api/login")

        /** 仅本机可访问的内部端点：MediaMTX 鉴权回调、root 守护脚本。 */
        val LOCAL_ONLY_PATHS = setOf(
            "/api/media-auth",
            "/api/stream-demand",
            "/api/runtime-health"
        )
    }
}
