package io.legado.desktop.http

import okhttp3.Interceptor
import okhttp3.Response

/**
 * 桌面端 OkHttp 的「JS 跳转挑战 + Set-Cookie」重发拦截器。
 *
 * 部分书源站 (Tengine 等, 如 www.shucw.net / www.xs55.org) 首访时返回
 * HTTP 403 + 随机 Set-Cookie, body 仅是一句 `window.location.href="/"` 的脚本,
 * 浏览器执行脚本后带着刚下发的 cookie 再访问即 200。手机端可通过 WebView/自带
 * cookie 链路走通; 桌面 OkHttp 不执行 JS, 也不在 403 后重发, 于是搜索直接失败。
 *
 * 本拦截器在收到「403 + 有 Set-Cookie + body 是 location.href 跳转」时,
 * 等待写入 cookie 桥后再发一次同一请求: 下游 shared HttpHelper 的 cookie 拦截器
 * 会重新 loadRequest 合入 CookieStore 中刚保存的 cookie。最多重试 [MAX_RETRY] 次,
 * 仍不通过则原样返回最后一次响应, 不影响正常 200/404 等响应。
 */
class DesktopTengineChallengeInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        var response = chain.proceed(request)
        var attempt = 0
        while (attempt < MAX_RETRY && isJsCookieChallenge(response)) {
            response.close()
            attempt++
            // 给 cookie 桥/服务端一点点时间落盘同域 cookie (随重试次数轻微退避)
            Thread.sleep(150L * attempt)
            response = chain.proceed(request)
        }
        return response
    }

    private fun isJsCookieChallenge(response: Response): Boolean {
        if (response.code != 403) return false
        if (response.headers("Set-Cookie").isEmpty()) return false
        val preview = runCatching {
            response.peekBody(PREVIEW_BYTES).string()
        }.getOrNull() ?: return false
        return preview.contains("window.location.href") || preview.contains("location.href")
    }

    companion object {
        private const val MAX_RETRY = 2
        private const val PREVIEW_BYTES = 2048L
    }
}