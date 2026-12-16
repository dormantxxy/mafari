package dev.dsh.miuixbrowser.proxy

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 一个可选节点：raw 保留订阅里的原始 outbound，启动时直接喂给内核。 */
data class ProxyNode(
    val id: String,
    val tag: String,
    val type: String,
    val subId: String,
    val raw: JSONObject,
    val order: Int,
    val latencyMs: Int = -1,
)

data class ProxySub(
    val id: String,
    val name: String,
    val url: String,
    val updatedAt: Long,
    val nodes: List<ProxyNode>,
)

/** 轻量 JSON 存储：设置页与内核启动都读这里，避免引入新的数据库依赖。 */
object NodeStore {

    private var file: File? = null

    var library by mutableStateOf(ProxyLibrary())
        private set

    fun init(context: Context) {
        if (file != null) return
        val dir = File(context.filesDir, "proxy").apply { mkdirs() }
        file = File(dir, "nodes.json")
        library = read()
    }

    fun update(transform: (ProxyLibrary) -> ProxyLibrary) {
        library = transform(library)
        write()
    }

    fun upsertSub(sub: ProxySub) = update { lib ->
        val list = lib.subs.filterNot { it.id == sub.id } + sub
        val stillValid = list.flatMap { it.nodes }.any { it.id == lib.selectedId }
        lib.copy(subs = list, selectedId = if (stillValid) lib.selectedId else null)
    }

    fun removeSub(id: String) = update { lib ->
        val list = lib.subs.filterNot { it.id == id }
        val stillValid = list.flatMap { it.nodes }.any { it.id == lib.selectedId }
        lib.copy(subs = list, selectedId = if (stillValid) lib.selectedId else null)
    }

    fun select(id: String?) = update { it.copy(selectedId = id) }
    fun setMode(mode: String) = update { it.copy(mode = mode) }
    fun setAutoStart(on: Boolean) = update { it.copy(autoStart = on) }
    fun setCoreEnabled(on: Boolean) = update { it.copy(coreEnabled = on) }

    private fun read(): ProxyLibrary {
        val f = file?.takeIf { it.exists() && it.length() > 0 } ?: return ProxyLibrary()
        return runCatching {
            val root = JSONObject(f.readText())
            val subs = ArrayList<ProxySub>()
            val arr = root.optJSONArray("subs") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val nodes = ArrayList<ProxyNode>()
                val nodeArr = s.optJSONArray("nodes") ?: JSONArray()
                for (j in 0 until nodeArr.length()) {
                    val n = nodeArr.optJSONObject(j) ?: continue
                    val raw = runCatching { JSONObject(n.optString("raw", "{}")) }.getOrNull() ?: continue
                    nodes += ProxyNode(
                        id = n.optString("id"),
                        tag = n.optString("tag"),
                        type = n.optString("type"),
                        subId = s.optString("id"),
                        raw = raw,
                        order = n.optInt("order", j),
                        latencyMs = n.optInt("latency", -1),
                    )
                }
                subs += ProxySub(
                    id = s.optString("id"),
                    name = s.optString("name"),
                    url = s.optString("url"),
                    updatedAt = s.optLong("updatedAt", 0L),
                    nodes = nodes,
                )
            }
            ProxyLibrary(
                subs = subs,
                selectedId = root.optString("selectedId").takeIf { it.isNotBlank() },
                mode = root.optString("mode", "rule").ifBlank { "rule" },
                autoStart = root.optBoolean("autoStart", false),
                coreEnabled = root.optBoolean("coreEnabled", false),
            )
        }.getOrElse { ProxyLibrary() }
    }

    private fun write() {
        val f = file ?: return
        runCatching {
            val root = JSONObject()
            root.put("selectedId", library.selectedId ?: "")
            root.put("mode", library.mode)
            root.put("autoStart", library.autoStart)
            root.put("coreEnabled", library.coreEnabled)
            val subs = JSONArray()
            library.subs.forEach { s ->
                val so = JSONObject()
                so.put("id", s.id)
                so.put("name", s.name)
                so.put("url", s.url)
                so.put("updatedAt", s.updatedAt)
                val nodes = JSONArray()
                s.nodes.forEach { n ->
                    val no = JSONObject()
                    no.put("id", n.id)
                    no.put("tag", n.tag)
                    no.put("type", n.type)
                    no.put("order", n.order)
                    no.put("latency", n.latencyMs)
                    no.put("raw", n.raw.toString())
                    nodes.put(no)
                }
                so.put("nodes", nodes)
                subs.put(so)
            }
            root.put("subs", subs)
            val temp = File(f.parentFile, f.name + ".tmp")
            temp.writeText(root.toString())
            if (f.exists()) f.delete()
            if (!temp.renameTo(f)) {
                f.writeText(temp.readText())
                temp.delete()
            }
        }
    }
}

data class ProxyLibrary(
    val subs: List<ProxySub> = emptyList(),
    val selectedId: String? = null,
    val mode: String = "rule",
    val autoStart: Boolean = false,
    val coreEnabled: Boolean = false,
) {
    val allNodes: List<ProxyNode> get() = subs.flatMap { it.nodes }
    fun selectedNode(): ProxyNode? = allNodes.firstOrNull { it.id == selectedId }
    fun nodeCount(): Int = allNodes.size
}