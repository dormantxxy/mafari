package dev.dsh.miuixbrowser.proxy

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * sing-box 内核桥（gomobile 生成的 Java 类，反射调用）。
 *
 * 注意两点（都是实测踩出来的）：
 *  1. gomobile 默认用 Go 包名作 Java 包名：Go 包 `libbox` → 类 `libbox.Libbox`；
 *  2. gomobile 会把导出的 Go 函数名转成 Java 风格的 camelCase：
 *     Go `Start` → `start`，`IsRunning` → `isRunning`，`PollLogs` → `pollLogs`。
 *     这里同时兼容两种命名，避免 gomobile 版本差异再次踩坑。
 *
 * 反射而不是直接引用，是为了让 libbox.aar 缺失时工程仍可编译（运行期自动降级直连）。
 */
object CoreBridge {

    private const val TAG = "ProxyCore"
    private const val CLASS_NAME = "libbox.Libbox"

    private val clazz: Class<*>? by lazy {
        runCatching { Class.forName(CLASS_NAME) }
            .onFailure { android.util.Log.w(TAG, "libbox 不可用，内置代理降级为直连：${it.message}") }
            .getOrNull()
    }

    val available: Boolean get() = clazz != null

    private fun find(vararg names: String): Method? {
        val c = clazz ?: return null
        for (name in names) {
            runCatching { c.getMethod(name) }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun findWithString(vararg names: String): Method? {
        val c = clazz ?: return null
        for (name in names) {
            runCatching { c.getMethod(name, String::class.java) }.getOrNull()?.let { return it }
        }
        return null
    }

    val version: String by lazy {
        runCatching { find("version", "Version")?.invoke(null) as? String ?: "0" }.getOrDefault("0")
    }

    fun start(configJson: String): Result<Unit> {
        val m = findWithString("start", "Start")
            ?: return Result.failure(IllegalStateException("未内置代理内核（libbox.aar 缺失）"))
        return runCatching {
            m.invoke(null, configJson)
            Unit
        }.recoverCatching { throw it.unwrap() }
    }

    fun stop() {
        runCatching { find("stop", "Stop")?.invoke(null) }
    }

    val isRunning: Boolean
        get() = runCatching { find("isRunning", "IsRunning")?.invoke(null) as? Boolean ?: false }
            .getOrDefault(false)

    fun pollLogs(): String =
        runCatching { find("pollLogs", "PollLogs")?.invoke(null) as? String ?: "" }
            .getOrDefault("")

    private fun Throwable.unwrap(): Throwable {
        var t: Throwable = this
        while (t is InvocationTargetException) {
            t = t.targetException ?: break
        }
        return t
    }
}