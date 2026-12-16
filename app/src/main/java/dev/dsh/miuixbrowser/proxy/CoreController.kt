package dev.dsh.miuixbrowser.proxy

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.dsh.miuixbrowser.net.WebViewProxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * 内置代理内核控制器。
 *
 * 与 mafari 既有代理链路的关系：内核只在 127.0.0.1 上开一个 mixed 端口，
 * 启动后把 WebView / Gecko 的代理统一指向它（复用 [WebViewProxy]），
 * 因此 WebView 与 Gecko 双引擎、以及 OkHttp（订阅 / 下载）都会走同一条链路。
 */
object CoreController {

    data class State(
        val available: Boolean = CoreBridge.available,
        val running: Boolean = false,
        val starting: Boolean = false,
        val port: Int = 0,
        val nodeTag: String? = null,
        val mode: String = "rule",
        val error: String? = null,
        val coreVersion: String = CoreBridge.version,
    )

    var state by mutableStateOf(State())
        private set

    var logs by mutableStateOf<List<String>>(emptyList())
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var logJob: Job? = null

    /** 已知的内核端口（未运行时为 0），供 OkHttp 直连本地代理。 */
    val localPort: Int get() = state.port

    val httpProxy: Proxy?
        get() = state.let { if (it.running && it.port > 0) Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", it.port)) else null }

    val statusText: String
        get() = when {
            !state.available -> "未内置内核"
            state.starting -> "正在启动…"
            state.running -> "运行中 · ${state.nodeTag ?: "-"} · 端口 ${state.port}"
            state.error != null -> "启动失败：${state.error}"
            else -> "未启动"
        }

    suspend fun start(
        context: Context,
        node: ProxyNode,
        mode: String,
        webView: Boolean,
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (!CoreBridge.available) {
            val e = IllegalStateException("未内置代理内核（libbox.aar 缺失）")
            state = state.copy(error = e.message, running = false, starting = false)
            return@withContext Result.failure(e)
        }
        state = state.copy(starting = true, error = null)
        stopInternal(clearProxy = false)

        val rulesDir = RuleSets.ensure(context)
        val cacheDir = File(context.filesDir, "proxy").apply { mkdirs() }
        val port = pickPort()
        val config = runCatching {
            SingBoxConfig.build(
                node = node,
                port = port,
                cacheDir = cacheDir.absolutePath,
                ruleSetDir = rulesDir?.absolutePath,
                mode = mode,
                logLevel = "info",
            )
        }
        val cfg = config.getOrElse { e ->
            state = state.copy(starting = false, error = e.message)
            return@withContext Result.failure(e)
        }

        val started = CoreBridge.start(cfg)
        if (started.isFailure) {
            val e = started.exceptionOrNull() ?: IllegalStateException("内核启动失败")
            state = state.copy(starting = false, running = false, error = e.message)
            return@withContext Result.failure(e)
        }
        if (!awaitReady(port)) {
            CoreBridge.stop()
            val e = IllegalStateException("内核启动超时（3 秒内未监听 127.0.0.1:$port）")
            state = state.copy(starting = false, running = false, error = e.message)
            return@withContext Result.failure(e)
        }

        applyProxy(port = port, webView = webView)
        state = State(
            available = true,
            running = true,
            starting = false,
            port = port,
            nodeTag = node.tag,
            mode = mode,
            error = null,
            coreVersion = CoreBridge.version,
        )
        startLogPump()
        Result.success(port)
    }

    fun stop() = stopInternal(clearProxy = true)

    private fun stopInternal(clearProxy: Boolean) {
        logJob?.cancel()
        logJob = null
        CoreBridge.stop()
        if (clearProxy) {
            state = state.copy(running = false, port = 0, nodeTag = null, starting = false)
            // 关闭后回到直连（保留用户在手动代理里填的其它设置时，由设置页重新 applyFrom）
            WebViewProxy.apply(enabled = false, type = 0, host = "", port = 0)
        }
    }

    private fun applyProxy(port: Int, webView: Boolean) {
        WebViewProxy.apply(
            enabled = true,
            type = 0, // HTTP：WebView 与 Gecko 都支持，HTTPS CONNECT 由内核透传
            host = "127.0.0.1",
            port = port,
            auth = false,
            user = "",
            pass = "",
            webView = webView,
        )
    }

    /** 延迟测试：经当前代理链路请求一个 204 端点。 */
    suspend fun testLatency(url: String = "https://www.gstatic.com/generate_204"): Int =
        withContext(Dispatchers.IO) {
            val begin = System.currentTimeMillis()
            val ok = runCatching {
                val builder = OkHttpClient.Builder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .callTimeout(12, TimeUnit.SECONDS)
                httpProxy?.let { builder.proxy(it) }
                builder.build().newCall(
                    Request.Builder().url(url).header("User-Agent", UA).build(),
                ).execute().use { it.close() }
                true
            }.getOrDefault(false)
            if (!ok) -1 else (System.currentTimeMillis() - begin).toInt()
        }

    /** 拉订阅：内核已运行时借道代理（机场域名通常需要）。 */
    suspend fun fetch(url: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val builder = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(40, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
            httpProxy?.let { builder.proxy(it) }
            builder.build().newCall(
                Request.Builder().url(url).header("User-Agent", UA).header("Accept", "*/*").build(),
            ).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                response.body.string().ifBlank { error("空响应") }
            }
        }
    }

    suspend fun refreshSubscription(sub: ProxySub): Result<ProxySub> =
        fetch(sub.url).mapCatching { raw ->
            val parsed = SubscriptionParser.parse(sub.id, raw)
            if (parsed.nodes.isEmpty()) error("未解析到节点（格式：${parsed.format}）")
            sub.copy(updatedAt = System.currentTimeMillis(), nodes = parsed.nodes)
        }

    private fun pickPort(): Int = runCatching {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("127.0.0.1", 0))
            socket.localPort
        }
    }.getOrElse { 23333 }

    private fun awaitReady(port: Int): Boolean {
        repeat(30) {
            val connected = runCatching {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 150) }
                true
            }.getOrDefault(false)
            if (connected) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun startLogPump() {
        logJob?.cancel()
        logJob = scope.launch {
            while (true) {
                val chunk = CoreBridge.pollLogs()
                if (chunk.isNotBlank()) {
                    logs = (logs + chunk.lines().filter { it.isNotBlank() }).takeLast(300)
                }
                delay(1000)
            }
        }
    }

    private const val UA = "sing-box/1.14.9"
}