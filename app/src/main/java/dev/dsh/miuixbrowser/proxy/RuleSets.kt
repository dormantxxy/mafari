package dev.dsh.miuixbrowser.proxy

import android.content.Context
import java.io.File

/**
 * 内置规则集（sing-box binary srs，随 APK 打包约 270KB）。
 *
 * - geosite-cn                国内域名 → 直连 / 用国内 DNS 解析
 * - geosite-geolocation-!cn   境外域名 → 走节点（域名交给节点解析，规避 DNS 污染）
 * - geosite-category-ads-all  广告域名 → 内核层 reject
 * - geoip-cn                  国内 IP → 直连
 *
 * 首次启动复制到 filesDir/rule-set/，内核按绝对路径加载。
 */
object RuleSets {

    const val SITE_CN = "geosite-cn"
    const val SITE_OUTSIDE = "geosite-geolocation-!cn"
    const val SITE_ADS = "geosite-category-ads-all"
    const val IP_CN = "geoip-cn"

    private val FILES = listOf(
        "$SITE_CN.srs",
        "$SITE_OUTSIDE.srs",
        "$SITE_ADS.srs",
        "$IP_CN.srs",
    )

    fun ensure(context: Context): File? {
        val dir = File(context.filesDir, "rule-set")
        if (!dir.exists() && !dir.mkdirs()) return null
        FILES.forEach { name ->
            val target = File(dir, name)
            if (target.exists() && target.length() > 0) return@forEach
            val ok = runCatching {
                context.assets.open("rules/$name").use { input ->
                    val temp = File(dir, "$name.tmp")
                    temp.outputStream().use { output -> input.copyTo(output) }
                    if (target.exists()) target.delete()
                    if (!temp.renameTo(target)) {
                        target.writeBytes(temp.readBytes())
                        temp.delete()
                    }
                }
                true
            }.getOrElse {
                android.util.Log.w("ProxyCore", "规则集落地失败 $name", it)
                false
            }
            if (!ok) return null
        }
        return dir
    }
}