package com.clipdown.parser.http

import com.clipdown.parser.core.UrlUtil
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/** 轻量 HTTP 结果封装，屏蔽底层实现，便于测试替换 */
data class HttpResponse(
    val code: Int,
    val body: String?,
    val headers: Headers,
    val finalUrl: String
) {
    val isSuccessful: Boolean get() = code in 200..299
    fun header(name: String): String? = headers[name]
}

/** 解析内核依赖的 HTTP 能力抽象 */
interface HttpFacade {

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        followRedirects: Boolean = true
    ): HttpResponse

    /**
     * 带单次总超时的 GET。默认实现保持测试替身兼容；
     * 真实实现应把该超时下沉到 HTTP 客户端，避免失效镜像把整条解析链路拖到全局超时。
     */
    fun getWithTimeout(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long,
        followRedirects: Boolean = true
    ): HttpResponse = get(url, headers, followRedirects)

    fun post(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap()
    ): HttpResponse

    /** 表单 POST（application/x-www-form-urlencoded），用于 Instagram GraphQL 等接口 */
    fun postForm(
        url: String,
        formBody: String,
        headers: Map<String, String> = emptyMap()
    ): HttpResponse

    /** 只取响应头，用于短链展开与资源探测（避免下载整包） */
    fun head(url: String, headers: Map<String, String> = emptyMap()): HttpResponse
}

/**
 * 基于 OkHttp 的默认实现。
 *
 * 说明：cookie 不做全局持久化，解析内核为无状态设计；
 * 需要登录态的平台由上层通过 headers 传入 Cookie（见各 PlatformParser）。
 */
class OkHttpFacade(
    connectTimeoutMs: Long = 10_000,
    readTimeoutMs: Long = 15_000,
    client: OkHttpClient? = null
) : HttpFacade {

    private val client: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(readTimeoutMs + connectTimeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build()

    /** 复用底层连接池与线程池，仅更新超时配置 */
    fun withTimeouts(connectTimeoutMs: Long, readTimeoutMs: Long): OkHttpFacade {
        val updated = client.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(readTimeoutMs + connectTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        return OkHttpFacade(connectTimeoutMs, readTimeoutMs, updated)
    }

    override fun get(url: String, headers: Map<String, String>, followRedirects: Boolean): HttpResponse {
        return executeGet(client, url, headers, followRedirects)
    }

    override fun getWithTimeout(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Long,
        followRedirects: Boolean
    ): HttpResponse {
        val bounded = client.newBuilder()
            .callTimeout(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .connectTimeout(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        return executeGet(bounded, url, headers, followRedirects)
    }

    private fun executeGet(
        target: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        followRedirects: Boolean
    ): HttpResponse {
        val noRedirectClient = target.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        var currentUrl = url
        var currentHeaders = headers
        var hops = 0

        while (true) {
            val req = Request.Builder()
                .url(currentUrl)
                .apply { currentHeaders.forEach { (k, v) -> header(k, v) } }
                .get()
                .build()

            noRedirectClient.newCall(req).execute().use { resp ->
                val isRedirect = resp.code in setOf(301, 302, 303, 307, 308)
                val location = resp.header("Location")
                if (!followRedirects || !isRedirect || location.isNullOrBlank() || hops >= MAX_REDIRECT_HOPS) {
                    return HttpResponse(
                        resp.code,
                        runCatching { resp.body?.string() }.getOrNull(),
                        resp.headers,
                        resp.request.url.toString()
                    )
                }

                val nextUrl = runCatching { URI(currentUrl).resolve(location.trim()).toString() }
                    .getOrNull() ?: throw IOException("无效的重定向地址: $location")
                if (!UrlUtil.isSafeExternalUrl(nextUrl)) {
                    throw IOException("拒绝重定向到不安全地址: $nextUrl")
                }

                // 跨域名重定向时剥离敏感鉴权头（Cookie / Authorization），防止凭据泄露给第三方
                val prevHost = UrlUtil.hostOf(currentUrl)
                val nextHost = UrlUtil.hostOf(nextUrl)
                if (!prevHost.equals(nextHost, ignoreCase = true)) {
                    currentHeaders = currentHeaders.filterKeys { k ->
                        !k.equals("Cookie", ignoreCase = true) &&
                            !k.equals("Authorization", ignoreCase = true)
                    }
                }
                currentUrl = nextUrl
                hops++
            }
        }
    }

    override fun post(url: String, jsonBody: String, headers: Map<String, String>): HttpResponse {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(jsonBody.toRequestBody("application/json".toMediaType()))
            .build()
        return client.newCall(req).execute().use { resp ->
            HttpResponse(resp.code, runCatching { resp.body?.string() }.getOrNull(), resp.headers, resp.request.url.toString())
        }
    }

    override fun postForm(url: String, formBody: String, headers: Map<String, String>): HttpResponse {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(formBody.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        return client.newCall(req).execute().use { resp ->
            HttpResponse(resp.code, runCatching { resp.body?.string() }.getOrNull(), resp.headers, resp.request.url.toString())
        }
    }

    override fun head(url: String, headers: Map<String, String>): HttpResponse {
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .head()
            .build()
        return noRedirectClient.newCall(req).execute().use { resp ->
            HttpResponse(resp.code, null, resp.headers, resp.request.url.toString())
        }
    }

    private companion object {
        const val MAX_REDIRECT_HOPS = 10
    }
}
