package dev.dsh.miuixbrowser.proxy

import org.json.JSONArray
import org.json.JSONObject

/**
 * 生成 sing-box 配置。
 *
 * 与 mafari 原有「HTTP/SOCKS 手动代理」的关系：
 *  - 内核只开一个 mixed 入站（HTTP + SOCKS 同端口），只听 127.0.0.1；
 *  - 浏览器把 WebView / Gecko 的代理指向 127.0.0.1:端口，因此只有本应用走代理；
 *  - 不开 tun、不用 VpnService、不碰系统路由表。
 *
 * 规则顺序（先命中先返回）：
 *  1) 广告规则集 → reject
 *  2) 强制出境域名（Google / GitHub / 社交等）→ 节点
 *  3) geosite-cn → 直连
 *  4) geosite-geolocation-!cn → 节点（域名原样交给节点解析，绕开 DNS 污染）
 *  5) resolve(dns-cn) → 解析出 IP
 *  6) 私有地址 / geoip-cn → 直连
 *  7) 其余 → 节点
 */
object SingBoxConfig {

    const val PROXY_TAG = "proxy"
    const val DIRECT_TAG = "direct"
    const val INBOUND_TAG = "mafari-in"

    private const val DNS_CN = "dns-cn"
    private const val DNS_REMOTE = "dns-remote"
    private const val DNS_LOCAL = "dns-local"

    private val FORCED_PROXY = listOf(
        "google.com", "gstatic.com", "googleapis.com", "googlevideo.com", "ggpht.com",
        "gmail.com", "youtube.com", "ytimg.com", "blogspot.com", "android.com",
        "github.com", "githubusercontent.com", "githubassets.com", "github.io",
        "twitter.com", "x.com", "facebook.com", "fbcdn.net", "instagram.com",
        "whatsapp.com", "telegram.org", "t.me", "discord.com", "reddit.com",
        "wikipedia.org", "medium.com", "openai.com", "chatgpt.com", "anthropic.com",
        "claude.ai", "netflix.com", "pinterest.com", "quora.com", "stackoverflow.com",
    )

    /**
     * @param node        选中的节点；null 表示只用直连（DIRECT 模式）
     * @param mode        "rule" / "global" / "direct"
     * @param ruleSetDir  已落地的 srs 目录；为 null 时退化为纯全局代理（无分流、无 DNS 规则）
     */
    fun build(
        node: ProxyNode?,
        port: Int,
        cacheDir: String,
        ruleSetDir: String?,
        mode: String,
        logLevel: String = "warn",
    ): String {
        val useNode = node != null && mode != "direct"
        val ruleMode = mode == "rule" && ruleSetDir != null

        val root = JSONObject()

        val log = JSONObject()
        log.put("level", logLevel)
        log.put("timestamp", true)
        root.put("log", log)

        if (ruleMode) {
            val dns = JSONObject()
            val servers = JSONArray()
            servers.put(JSONObject().apply {
                put("type", "udp"); put("tag", DNS_CN); put("server", "223.5.5.5")
            })
            servers.put(JSONObject().apply {
                put("type", "udp"); put("tag", DNS_REMOTE); put("server", "8.8.8.8")
                if (useNode) put("detour", PROXY_TAG)
            })
            servers.put(JSONObject().apply { put("type", "local"); put("tag", DNS_LOCAL) })
            dns.put("servers", servers)

            val dnsRules = JSONArray()
            dnsRules.put(JSONObject().apply {
                put("rule_set", JSONArray().put(RuleSets.SITE_CN))
                put("server", DNS_CN)
            })
            dnsRules.put(JSONObject().apply {
                put("rule_set", JSONArray().put(RuleSets.SITE_ADS))
                put("action", "reject")
            })
            dns.put("rules", dnsRules)
            dns.put("final", DNS_REMOTE)
            dns.put("strategy", "prefer_ipv4")
            root.put("dns", dns)
        }

        val inbounds = JSONArray()
        inbounds.put(JSONObject().apply {
            put("type", "mixed")
            put("tag", INBOUND_TAG)
            put("listen", "127.0.0.1")
            put("listen_port", port)
        })
        root.put("inbounds", inbounds)

        val outbounds = JSONArray()
        if (useNode) {
            val raw = JSONObject(node!!.raw.toString())
            // 裁剪版内核不包含 uTLS：去掉指纹伪装（与 reality），节点退回普通 TLS
            raw.optJSONObject("tls")?.let { tls ->
                tls.remove("utls")
                tls.remove("reality")
            }
            raw.put("tag", PROXY_TAG)
            outbounds.put(raw)
        }
        outbounds.put(JSONObject().apply {
            put("type", "direct"); put("tag", DIRECT_TAG)
        })
        root.put("outbounds", outbounds)

        val route = JSONObject()
        route.put("final", if (useNode) PROXY_TAG else DIRECT_TAG)
        route.put("auto_detect_interface", false)
        if (ruleMode) {
            val sets = JSONArray()
            listOf(RuleSets.SITE_CN, RuleSets.SITE_ADS, RuleSets.SITE_OUTSIDE, RuleSets.IP_CN).forEach { tag ->
                sets.put(JSONObject().apply {
                    put("type", "local")
                    put("tag", tag)
                    put("format", "binary")
                    put("path", "$ruleSetDir/$tag.srs")
                })
            }
            route.put("rule_set", sets)

            val rules = JSONArray()
            rules.put(JSONObject().apply {
                put("rule_set", JSONArray().put(RuleSets.SITE_ADS))
                put("action", "reject")
            })
            rules.put(JSONObject().apply {
                val suffixes = JSONArray()
                FORCED_PROXY.forEach { suffixes.put(it) }
                put("domain_suffix", suffixes)
                put("outbound", PROXY_TAG)
            })
            rules.put(JSONObject().apply {
                put("rule_set", JSONArray().put(RuleSets.SITE_CN))
                put("outbound", DIRECT_TAG)
            })
            rules.put(JSONObject().apply {
                put("rule_set", JSONArray().put(RuleSets.SITE_OUTSIDE))
                put("outbound", PROXY_TAG)
            })
            rules.put(JSONObject().apply {
                put("action", "resolve")
                put("server", DNS_CN)
            })
            rules.put(JSONObject().apply {
                put("ip_is_private", true)
                put("outbound", DIRECT_TAG)
            })
            rules.put(JSONObject().apply {
                put("rule_set", JSONArray().put(RuleSets.IP_CN))
                put("outbound", DIRECT_TAG)
            })
            route.put("rules", rules)
            route.put("default_domain_resolver", JSONObject().apply { put("server", DNS_CN) })
        }
        root.put("route", route)

        val cache = JSONObject()
        cache.put("enabled", true)
        cache.put("path", "$cacheDir/cache.db")
        root.put("experimental", JSONObject().apply { put("cache_file", cache) })

        return root.toString()
    }
}