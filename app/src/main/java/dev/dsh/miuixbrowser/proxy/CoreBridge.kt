package dev.dsh.miuixbrowser.proxy

import java.lang.reflect.InvocationTargetException

/**
 * sing-box 内核桥（gomobile 生成的 Java 类，反射调用）。
 *
 * 反射而不是直接引用，有两个目的：
 *  1. libs/libbox.aar 是由 CI 现场用 gomobile 构建的，本地没有 NDK 时工程仍可编译；
 *  2. 内核缺失时（例如未内置内核的 lite 变体）代理功能自动降级为直连，不影响其它功能。
 */
object CoreBridge {

    private const val TAG = "ProxyCore"
    // gomobile 默认用 Go 包名作 Java 包名：Go 包 libbox → 类 libbox.Libbox
    private const val CLASS_NAME = "libbox.Libbox"

    private val clazz: Class<*>? by lazy {
        runCatching { Class.forName(CLASS_NAME) }
            .onFailure { android.util.Log.w(TAG, "libbox 不可用，内置代理降级为直连：${it.message}") }
            .getOrNull()
    }

    val available: Boolean get() = clazz != null

    val version: String by lazy {
        runCatching { clazz?.getMethod("Version")?.invoke(null) as? String ?: "0" }.getOrDefault("0")
    }

    fun start(configJson: String): Result<Unit> {
        val c = clazz ?: return Result.failure(IllegalStateException("未内置代理内核（libbox.aar 缺失）"))
        return runCatching {
            c.getMethod("Start", String::class.java).invoke(null, configJson)
            Unit
        }.recoverCatching { throw it.unwrap() }
    }

    fun stop() {
        runCatching { clazz?.getMethod("Stop")?.invoke(null) }
    }

    val isRunning: Boolean
        get() = runCatching { clazz?.getMethod("IsRunning")?.invoke(null) as? Boolean ?: false }
            .getOrDefault(false)

    fun pollLogs(): String =
        runCatching { clazz?.getMethod("PollLogs")?.invoke(null) as? String ?: "" }.getOrDefault("")

    private fun Throwable.unwrap(): Throwable {
        var t: Throwable = this
        while (t is InvocationTargetException) {
            t = t.targetException ?: break
        }
        return t
    }
}