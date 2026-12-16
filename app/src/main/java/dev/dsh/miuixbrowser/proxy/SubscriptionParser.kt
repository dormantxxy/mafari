package dev.dsh.miuixbrowser.proxy

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 订阅解析：把机场返回的内容转成可直接喂给内核的 outbound 列表。
 *
 * 支持：
 *  - sing-box 配置（outbounds 数组，机场主流）
 *  - Clash / Clash Meta（proxies 数组）
 *  - 分享链接列表 / 整段 base64（vmess / vless / ss / trojan / hysteria2 / tuic / anytls）
 *
 * 机场订阅里「剩余流量」「套餐到期」之类伪节点必须剔除，否则内核启动会直接失败。
 */
object SubscriptionParser {

    data class Parsed(val nodes: List<ProxyNode>, val ignored: Int, val format: String)

    private val PROTOCOLS = setOf(
        "shadowsocks", "vmess", "vless", "trojan", "hysteria", "hysteria2", "tuic",
        "anytls", "shadowtls", "snell", "wireguard", "ssh", "socks", "http", "juicity",
    )

    private val NOISE = Regex(
        "剩余流量|距离下次重置|套餐到期|到期时间|过期时间|官网|订阅地址|客服|流量重置|重置时间" +
            "|已用流量|总流量|未知|请勿|禁止|expire|traffic|reset",
        RegexOption.IGNORE_CASE,
    )

    fun parse(subId: String, raw: String): Parsed {
        val text = raw.trim()
        if (text.isEmpty()) return Parsed(emptyList(), 0, "empty")
        if (text.startsWith("{")) {
            val root = runCatching { JSONObject(text) }.getOrNull()
                ?: return Parsed(emptyList(), 0, "invalid-json")
            return when {
                root.has("outbounds") -> parseSingBox(subId, root)
                root.has("proxies") -> parseClash(subId, root)
                else -> Parsed(emptyList(), 0, "unknown-json")
            }
        }
        val decoded = decodeBase64OrNull(text)
        if (decoded != null && decoded.trim().startsWith("{")) return parse(subId, decoded.trim())
        return parseLinks(subId, decoded ?: text)
    }

    // ---------------------------------------------------------------- sing-box

    private fun parseSingBox(subId: String, root: JSONObject): Parsed {
        val arr = root.optJSONArray("outbounds") ?: return Parsed(emptyList(), 0, "sing-box")
        var ignored = 0
        val nodes = ArrayList<ProxyNode>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) { ignored++; continue }
            val type = o.optString("type").lowercase()
            val tag = o.optString("tag").ifBlank { "node-$i" }
            if (type !in PROTOCOLS) { ignored++; continue }
            if (NOISE.containsMatchIn(tag) || o.optString("server").isBlank()) { ignored++; continue }
            nodes += ProxyNode(
                id = UUID.randomUUID().toString(),
                tag = tag,
                type = type,
                subId = subId,
                raw = o,
                order = i,
            )
        }
        return Parsed(dedup(nodes), ignored, "sing-box")
    }

    // ------------------------------------------------------------------ clash

    private fun parseClash(subId: String, root: JSONObject): Parsed {
        val arr = root.optJSONArray("proxies") ?: return Parsed(emptyList(), 0, "clash")
        var ignored = 0
        val nodes = ArrayList<ProxyNode>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) {
                ignored++
                continue
            }
            val name = o.optString("name", "node-$i")
            if (NOISE.containsMatchIn(name)) { ignored++; continue }
            val out = clashToOutbound(o, name)
            if (out == null) { ignored++; continue }
            nodes += ProxyNode(
                id = UUID.randomUUID().toString(),
                tag = name,
                type = out.optString("type"),
                subId = subId,
                raw = out,
                order = i,
            )
        }
        return Parsed(dedup(nodes), ignored, "clash")
    }

    private fun clashToOutbound(src: JSONObject, tag: String): JSONObject? {
        val server = src.optString("server").ifBlank { return null }
        val port = src.optInt("port", 0).takeIf { it in 1..65535 } ?: return null
        val type = src.optString("type").lowercase().ifBlank { return null }
        val tls = src.optBoolean("tls", false)
        val sni = src.optString("servername").ifBlank { src.optString("sni") }
        val insecure = src.optBoolean("skip-cert-verify", false)

        fun buildTls(o: JSONObject, force: Boolean = false, withReality: JSONObject? = null) {
            if (!force && !tls && sni.isBlank() && withReality == null) return
            val t = JSONObject()
            t.put("enabled", true)
            if (sni.isNotBlank()) t.put("server_name", sni)
            if (insecure) t.put("insecure", true)
            if (withReality != null) {
                val r = JSONObject()
                r.put("enabled", true)
                r.put("public_key", withReality.optString("public-key"))
                if (withReality.optString("short-id").isNotBlank()) r.put("short_id", withReality.optString("short-id"))
                t.put("reality", r)
            }
            o.put("tls", t)
        }

        fun buildTransport(o: JSONObject) {
            when (src.optString("network").lowercase()) {
                "ws" -> {
                    val opts = src.optJSONObject("ws-opts")
                    val tr = JSONObject()
                    tr.put("type", "ws")
                    tr.put("path", opts?.optString("path")?.ifBlank { "/" } ?: "/")
                    val host = opts?.optJSONObject("headers")?.optString("Host").orEmpty()
                    if (host.isNotBlank()) {
                        val h = JSONObject(); h.put("Host", host); tr.put("headers", h)
                    }
                    o.put("transport", tr)
                }
                "grpc" -> {
                    val opts = src.optJSONObject("grpc-opts")
                    val tr = JSONObject()
                    tr.put("type", "grpc")
                    tr.put("service_name", opts?.optString("grpc-service-name").orEmpty())
                    o.put("transport", tr)
                }
                "h2", "http" -> {
                    val opts = src.optJSONObject("h2-opts")
                    val tr = JSONObject()
                    tr.put("type", "http")
                    tr.put("path", opts?.optString("path")?.ifBlank { "/" } ?: "/")
                    o.put("transport", tr)
                }
            }
        }

        val out = JSONObject()
        out.put("tag", tag)
        when (type) {
            "ss", "shadowsocks" -> {
                out.put("type", "shadowsocks")
                out.put("server", server)
                out.put("server_port", port)
                out.put("method", src.optString("cipher").ifBlank { src.optString("method", "aes-256-gcm") })
                out.put("password", src.optString("password"))
            }
            "vmess" -> {
                out.put("type", "vmess")
                out.put("server", server)
                out.put("server_port", port)
                out.put("uuid", src.optString("uuid"))
                out.put("security", src.optString("cipher", "auto"))
                out.put("alter_id", src.optInt("alterId", 0))
                buildTls(out)
                buildTransport(out)
            }
            "vless" -> {
                out.put("type", "vless")
                out.put("server", server)
                out.put("server_port", port)
                out.put("uuid", src.optString("uuid"))
                if (src.optString("flow").isNotBlank()) out.put("flow", src.optString("flow"))
                buildTls(out, withReality = src.optJSONObject("reality-opts"))
                buildTransport(out)
            }
            "trojan" -> {
                out.put("type", "trojan")
                out.put("server", server)
                out.put("server_port", port)
                out.put("password", src.optString("password"))
                buildTls(out, force = true)
                buildTransport(out)
            }
            "hysteria2", "hy2" -> {
                out.put("type", "hysteria2")
                out.put("server", server)
                out.put("server_port", port)
                out.put("password", src.optString("password").ifBlank { src.optString("auth") })
                val t = JSONObject()
                t.put("enabled", true)
                if (sni.isNotBlank()) t.put("server_name", sni)
                if (insecure) t.put("insecure", true)
                out.put("tls", t)
            }
            "tuic" -> {
                out.put("type", "tuic")
                out.put("server", server)
                out.put("server_port", port)
                out.put("uuid", src.optString("uuid"))
                out.put("password", src.optString("password"))
                val t = JSONObject()
                t.put("enabled", true)
                if (sni.isNotBlank()) t.put("server_name", sni)
                if (insecure) t.put("insecure", true)
                out.put("tls", t)
            }
            "anytls" -> {
                out.put("type", "anytls")
                out.put("server", server)
                out.put("server_port", port)
                out.put("password", src.optString("password"))
                val t = JSONObject()
                t.put("enabled", true)
                if (sni.isNotBlank()) t.put("server_name", sni)
                if (insecure) t.put("insecure", true)
                out.put("tls", t)
            }
            "socks5", "socks" -> {
                out.put("type", "socks")
                out.put("server", server)
                out.put("server_port", port)
                out.put("version", "5")
                if (src.optString("username").isNotBlank()) {
                    out.put("username", src.optString("username"))
                    out.put("password", src.optString("password"))
                }
            }
            "http" -> {
                out.put("type", "http")
                out.put("server", server)
                out.put("server_port", port)
                if (src.optString("username").isNotBlank()) {
                    out.put("username", src.optString("username"))
                    out.put("password", src.optString("password"))
                }
                if (tls) buildTls(out, force = true)
            }
            else -> return null
        }
        return out
    }

    // ------------------------------------------------------------ share links

    private fun parseLinks(subId: String, body: String): Parsed {
        var ignored = 0
        var order = 0
        val nodes = ArrayList<ProxyNode>()
        body.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains("://")) return@forEach
            val out = runCatching { parseLink(trimmed) }.getOrNull()
            val tag = out?.optString("tag").orEmpty()
            if (out == null || tag.isBlank() || NOISE.containsMatchIn(tag)) {
                ignored++
            } else {
                nodes += ProxyNode(
                    id = UUID.randomUUID().toString(),
                    tag = tag,
                    type = out.optString("type"),
                    subId = subId,
                    raw = out,
                    order = order++,
                )
            }
        }
        return Parsed(dedup(nodes), ignored, "links")
    }

    private fun parseLink(link: String): JSONObject? {
        val uri = Uri.parse(link)
        return when (uri.scheme?.lowercase()) {
            "vmess" -> vmessOutbound(link)
            "vless" -> vlessOutbound(uri)
            "ss" -> ssOutbound(uri)
            "trojan" -> trojanOutbound(uri)
            "hysteria2", "hy2" -> hysteria2Outbound(uri)
            "tuic" -> tuicOutbound(uri)
            "anytls" -> anytlsOutbound(uri)
            else -> null
        }
    }

    private fun vmessOutbound(link: String): JSONObject? {
        val payload = link.removePrefix("vmess://").substringBefore("#")
        val json = decodeBase64OrNull(payload) ?: return null
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val host = o.optString("add").ifBlank { return null }
        val port = o.optString("port").toIntOrNull() ?: return null
        val name = o.optString("ps").ifBlank { "$host:$port" }
        val net = o.optString("net", "tcp")
        val out = JSONObject()
        out.put("type", "vmess")
        out.put("tag", name)
        out.put("server", host)
        out.put("server_port", port)
        out.put("uuid", o.optString("id"))
        out.put("security", o.optString("scy").ifBlank { "auto" })
        out.put("alter_id", o.optString("aid").toIntOrNull() ?: 0)
        if (o.optString("tls") == "tls") {
            val t = JSONObject()
            t.put("enabled", true)
            val sni = o.optString("sni").ifBlank { o.optString("host") }
            if (sni.isNotBlank()) t.put("server_name", sni)
            out.put("tls", t)
        }
        when (net) {
            "ws" -> {
                val tr = JSONObject()
                tr.put("type", "ws")
                tr.put("path", o.optString("path").ifBlank { "/" })
                val h = o.optString("host")
                if (h.isNotBlank()) {
                    val headers = JSONObject(); headers.put("Host", h); tr.put("headers", headers)
                }
                out.put("transport", tr)
            }
            "grpc" -> {
                val tr = JSONObject()
                tr.put("type", "grpc")
                tr.put("service_name", o.optString("path"))
                out.put("transport", tr)
            }
            "h2" -> {
                val tr = JSONObject()
                tr.put("type", "http")
                tr.put("path", o.optString("path").ifBlank { "/" })
                out.put("transport", tr)
            }
        }
        return out
    }

    private fun vlessOutbound(uri: Uri): JSONObject? {
        val uuid = uri.userInfo?.ifBlank { return null } ?: return null
        val host = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val name = decodeFragment(uri) ?: "$host:$port"
        val security = uri.getQueryParameter("security") ?: "none"
        val sni = uri.getQueryParameter("sni") ?: uri.getQueryParameter("peer")
        val out = JSONObject()
        out.put("type", "vless")
        out.put("tag", name)
        out.put("server", host)
        out.put("server_port", port)
        out.put("uuid", uuid)
        uri.getQueryParameter("flow")?.takeIf { it.isNotBlank() }?.let { out.put("flow", it) }
        if (security == "tls" || security == "xtls" || security == "reality") {
            val t = JSONObject()
            t.put("enabled", true)
            if (!sni.isNullOrBlank()) t.put("server_name", sni)
            uri.getQueryParameter("fp")?.takeIf { it.isNotBlank() }?.let { fp ->
                val utls = JSONObject()
                utls.put("enabled", true)
                utls.put("fingerprint", fp)
                t.put("utls", utls)
            }
            if (security == "reality") {
                val r = JSONObject()
                r.put("enabled", true)
                r.put("public_key", uri.getQueryParameter("pbk") ?: "")
                uri.getQueryParameter("sid")?.takeIf { it.isNotBlank() }?.let { r.put("short_id", it) }
                t.put("reality", r)
            }
            out.put("tls", t)
        }
        when (uri.getQueryParameter("type")) {
            "ws" -> {
                val tr = JSONObject()
                tr.put("type", "ws")
                tr.put("path", uri.getQueryParameter("path") ?: "/")
                val h = uri.getQueryParameter("host")
                if (!h.isNullOrBlank()) {
                    val headers = JSONObject(); headers.put("Host", h); tr.put("headers", headers)
                }
                out.put("transport", tr)
            }
            "grpc" -> {
                val tr = JSONObject()
                tr.put("type", "grpc")
                tr.put("service_name", uri.getQueryParameter("serviceName") ?: uri.getQueryParameter("path") ?: "")
                out.put("transport", tr)
            }
            "http", "h2" -> {
                val tr = JSONObject()
                tr.put("type", "http")
                tr.put("path", uri.getQueryParameter("path") ?: "/")
                out.put("transport", tr)
            }
        }
        return out
    }

    private fun ssOutbound(uri: Uri): JSONObject? {
        var userInfo = uri.userInfo
        var host = uri.host
        var port = uri.port.takeIf { it > 0 }
        if (host == null) {
            val body = uri.schemeSpecificPart.substringBefore("#")
            val decoded = decodeBase64OrNull(body) ?: return null
            val at = decoded.lastIndexOf('@')
            if (at <= 0) return null
            userInfo = decoded.substring(0, at)
            val hostPort = decoded.substring(at + 1)
            val idx = hostPort.lastIndexOf(':')
            if (idx <= 0) return null
            host = hostPort.substring(0, idx)
            port = hostPort.substring(idx + 1).toIntOrNull()
        }
        val cred = decodeBase64OrNull(userInfo.orEmpty()) ?: userInfo ?: return null
        val sep = cred.indexOf(':')
        if (sep <= 0 || host == null || port == null) return null
        val name = decodeFragment(uri) ?: "$host:$port"
        val out = JSONObject()
        out.put("type", "shadowsocks")
        out.put("tag", name)
        out.put("server", host)
        out.put("server_port", port)
        out.put("method", cred.substring(0, sep))
        out.put("password", cred.substring(sep + 1))
        return out
    }

    private fun trojanOutbound(uri: Uri): JSONObject? {
        val password = uri.userInfo?.ifBlank { return null } ?: return null
        val host = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val name = decodeFragment(uri) ?: "$host:$port"
        val out = JSONObject()
        out.put("type", "trojan")
        out.put("tag", name)
        out.put("server", host)
        out.put("server_port", port)
        out.put("password", password)
        val t = JSONObject()
        t.put("enabled", true)
        (uri.getQueryParameter("sni") ?: uri.getQueryParameter("peer"))?.let { t.put("server_name", it) }
        if (uri.getQueryParameter("allowInsecure") == "1" || uri.getQueryParameter("insecure") == "1") {
            t.put("insecure", true)
        }
        out.put("tls", t)
        return out
    }

    private fun hysteria2Outbound(uri: Uri): JSONObject? {
        val password = uri.userInfo?.ifBlank { return null } ?: return null
        val host = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val name = decodeFragment(uri) ?: "$host:$port"
        val out = JSONObject()
        out.put("type", "hysteria2")
        out.put("tag", name)
        out.put("server", host)
        out.put("server_port", port)
        out.put("password", password)
        val t = JSONObject()
        t.put("enabled", true)
        (uri.getQueryParameter("sni") ?: uri.getQueryParameter("peer"))?.let { t.put("server_name", it) }
        if (uri.getQueryParameter("insecure") == "1") t.put("insecure", true)
        out.put("tls", t)
        return out
    }

    private fun tuicOutbound(uri: Uri): JSONObject? {
        val userInfo = uri.userInfo ?: return null
        val sep = userInfo.indexOf(':')
        val uuid = if (sep > 0) userInfo.substring(0, sep) else userInfo
        val pass = if (sep > 0) userInfo.substring(sep + 1) else ""
        val host = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val name = decodeFragment(uri) ?: "$host:$port"
        val out = JSONObject()
        out.put("type", "tuic")
        out.put("tag", name)
        out.put("server", host)
        out.put("server_port", port)
        out.put("uuid", uuid)
        out.put("password", pass)
        val t = JSONObject()
        t.put("enabled", true)
        uri.getQueryParameter("sni")?.let { t.put("server_name", it) }
        if (uri.getQueryParameter("allow_insecure") == "1") t.put("insecure", true)
        out.put("tls", t)
        return out
    }

    private fun anytlsOutbound(uri: Uri): JSONObject? {
        val password = uri.userInfo?.ifBlank { return null } ?: return null
        val host = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: 443
        val name = decodeFragment(uri) ?: "$host:$port"
        val out = JSONObject()
        out.put("type", "anytls")
        out.put("tag", name)
        out.put("server", host)
        out.put("server_port", port)
        out.put("password", password)
        val t = JSONObject()
        t.put("enabled", true)
        uri.getQueryParameter("sni")?.let { t.put("server_name", it) }
        if (uri.getQueryParameter("insecure") == "1") t.put("insecure", true)
        out.put("tls", t)
        return out
    }

    // ---------------------------------------------------------------- helpers

    private fun dedup(nodes: List<ProxyNode>): List<ProxyNode> {
        val seen = HashSet<String>()
        val out = ArrayList<ProxyNode>(nodes.size)
        nodes.forEach { node ->
            val key = "${node.type}|${node.raw.optString("server")}|${node.raw.optInt("server_port")}|${node.tag}"
            if (seen.add(key)) out += node
        }
        return out
    }

    private fun decodeFragment(uri: Uri): String? =
        uri.fragment?.let { runCatching { Uri.decode(it) }.getOrNull() }?.takeIf { it.isNotBlank() }

    private fun decodeBase64OrNull(input: String): String? {
        val compact = input.filterNot { it.isWhitespace() }
        if (compact.length < 4) return null
        if (!compact.matches(Regex("^[A-Za-z0-9+/=_-]+$"))) return null
        return runCatching {
            var norm = compact.replace('-', '+').replace('_', '/')
            norm = when (norm.length % 4) {
                2 -> "$norm=="
                3 -> "$norm="
                0 -> norm
                else -> return null
            }
            val bytes = Base64.decode(norm, Base64.DEFAULT)
            String(bytes).takeIf { s -> s.none { it.code in 0..8 || it.code in 14..31 } }
        }.getOrNull()
    }
}