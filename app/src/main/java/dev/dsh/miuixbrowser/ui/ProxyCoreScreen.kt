package dev.dsh.miuixbrowser.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.widget.Toast
import dev.dsh.miuixbrowser.data.AppSettings
import dev.dsh.miuixbrowser.engine.EngineSupport
import dev.dsh.miuixbrowser.i18n.tr
import dev.dsh.miuixbrowser.proxy.CoreController
import dev.dsh.miuixbrowser.proxy.NodeStore
import dev.dsh.miuixbrowser.proxy.ProxyNode
import dev.dsh.miuixbrowser.proxy.ProxySub
import dev.dsh.miuixbrowser.proxy.SubscriptionParser
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 内置代理内核（sing-box）设置页。
 *
 * 内核只在 127.0.0.1 上开一个 mixed 端口，开启后把 WebView / Gecko 的代理指向它，
 * 因此是「只代理本应用」，不使用 VpnService、没有系统 VPN 弹窗。
 */
@Composable
fun ProxyCoreScreen(
    settings: AppSettings,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val library = NodeStore.library
    val state = CoreController.state

    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var showLogs by remember { mutableStateOf(false) }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    fun startCore() {
        val node = library.selectedNode()
        if (node == null) {
            toast(tr("请先添加订阅并选择节点"))
            return
        }
        busy = true
        scope.launch {
            val result = CoreController.start(
                context = context,
                node = node,
                mode = library.mode,
                webView = !settings.geckoMode || EngineSupport.webViewTouched,
            )
            busy = false
            result.onSuccess { port ->
                NodeStore.setCoreEnabled(true)
                message = tr("内核已启动，代理端口 {0}（仅本应用）", port)
            }.onFailure {
                NodeStore.setCoreEnabled(false)
                message = tr("启动失败：{0}", it.message ?: it.toString())
            }
        }
    }

    fun stopCore() {
        CoreController.stop()
        NodeStore.setCoreEnabled(false)
        message = tr("内核已停止，浏览器回到直连")
    }

    fun addSubscription() {
        val target = url.trim()
        if (target.isBlank() || busy) return
        busy = true
        message = tr("正在下载订阅…")
        scope.launch {
            val sub = ProxySub(
                id = UUID.randomUUID().toString(),
                name = tr("订阅 {0}", library.subs.size + 1),
                url = target,
                updatedAt = 0L,
                nodes = emptyList(),
            )
            CoreController.refreshSubscription(sub)
                .onSuccess { updated ->
                    NodeStore.upsertSub(updated)
                    if (NodeStore.library.selectedId == null) {
                        NodeStore.select(updated.nodes.firstOrNull()?.id)
                    }
                    message = tr("已导入 {0} 个节点", updated.nodes.size)
                    url = ""
                }
                .onFailure { message = tr("导入失败：{0}", it.message ?: it.toString()) }
            busy = false
        }
    }

    fun refresh(sub: ProxySub) {
        if (busy) return
        busy = true
        message = tr("正在更新 {0}…", sub.name)
        scope.launch {
            CoreController.refreshSubscription(sub)
                .onSuccess {
                    NodeStore.upsertSub(it)
                    message = tr("{0} 已更新：{1} 个节点", it.name, it.nodes.size)
                }
                .onFailure { message = tr("更新失败：{0}", it.message ?: it.toString()) }
            busy = false
        }
    }

    fun selectNode(node: ProxyNode) {
        NodeStore.select(node.id)
        if (CoreController.state.running) startCore() else message = tr("已选择 {0}", node.tag)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppTextButton(text = tr("返回"), onClick = onBack)
            Spacer(Modifier.weight(1f))
            Text(
                text = tr("代理内核"),
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.weight(1f))
            AppTextButton(
                text = if (showLogs) tr("收起日志") else tr("日志"),
                onClick = { showLogs = !showLogs },
            )
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                SmallTitle(text = tr("状态"))
            }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    insideMargin = PaddingValues(0.dp),
                ) {
                    ArrowPreference(
                        title = tr("内核"),
                        summary = CoreController.statusText,
                        onClick = { if (CoreController.state.running) stopCore() else startCore() },
                    )
                    AppSwitchPreference(
                        title = tr("启用内置代理"),
                        summary = if (NodeStore.library.coreEnabled) tr("浏览器启动时自动连接") else tr("当前使用直连 / 手动代理"),
                        checked = NodeStore.library.coreEnabled,
                        onCheckedChange = { on -> if (on) startCore() else stopCore() },
                    )
                    AppSwitchPreference(
                        title = tr("随浏览器启动"),
                        summary = tr("打开应用时自动连上所选节点"),
                        checked = NodeStore.library.autoStart,
                        onCheckedChange = { NodeStore.setAutoStart(it) },
                    )
                    ArrowPreference(
                        title = tr("分流模式"),
                        summary = when (library.mode) {
                            "global" -> tr("全局代理：所有站点都走节点")
                            "direct" -> tr("直连：不使用节点")
                            else -> tr("规则分流：国内直连，国外走节点（默认）")
                        },
                        onClick = {
                            val next = when (library.mode) {
                                "rule" -> "global"
                                "global" -> "direct"
                                else -> "rule"
                            }
                            NodeStore.setMode(next)
                            if (CoreController.state.running) startCore()
                        },
                    )
                    ArrowPreference(
                        title = tr("内核版本"),
                        summary = if (state.available) {
                            "sing-box ${state.coreVersion}"
                        } else {
                            tr("未内置（需 CI 用 gomobile 构建 libbox.aar）")
                        },
                        onClick = { },
                    )
                }
            }

            if (message != null) {
                item {
                    Text(
                        text = message.orEmpty(),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                    )
                }
            }

            item { SmallTitle(text = tr("订阅")) }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    insideMargin = PaddingValues(12.dp),
                ) {
                    TextField(
                        value = url,
                        onValueChange = { url = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = tr("订阅地址（sing-box / Clash / 分享链接）"),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    AppTextButton(
                        text = if (busy) tr("处理中…") else tr("添加并更新"),
                        onClick = { addSubscription() },
                        primary = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            items(library.subs, key = { it.id }) { sub ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    insideMargin = PaddingValues(0.dp),
                ) {
                    ArrowPreference(
                        title = sub.name,
                        summary = tr("{0} 个节点 · 更新于 {1}", sub.nodes.size, formatTime(sub.updatedAt)),
                        onClick = { refresh(sub) },
                    )
                    ArrowPreference(
                        title = tr("删除该订阅"),
                        summary = sub.url,
                        onClick = { NodeStore.removeSub(sub.id) },
                    )
                }
            }

            item { SmallTitle(text = tr("节点")) }
            items(library.allNodes, key = { it.id }) { node ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 1.dp),
                    insideMargin = PaddingValues(0.dp),
                ) {
                    ArrowPreference(
                        title = if (node.id == library.selectedId) "✓ ${node.tag}" else node.tag,
                        summary = buildString {
                            append(node.type)
                            append(" · ")
                            append(node.raw.optString("server"))
                            if (node.latencyMs >= 0) {
                                append(" · ")
                                append(node.latencyMs)
                                append("ms")
                            }
                        },
                        onClick = { selectNode(node) },
                    )
                }
            }

            if (library.allNodes.isEmpty()) {
                item {
                    Text(
                        text = tr("还没有节点：先在上面粘贴机场订阅地址。"),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    )
                }
            }

            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    insideMargin = PaddingValues(0.dp),
                ) {
                    ArrowPreference(
                        title = tr("测速（经当前节点）"),
                        summary = tr("请求 gstatic 204 端点，结果写入节点"),
                        onClick = {
                            scope.launch {
                                val ms = CoreController.testLatency()
                                message = if (ms < 0) tr("测速失败") else tr("延迟 {0}ms", ms)
                            }
                        },
                    )
                    ArrowPreference(
                        title = tr("说明"),
                        summary = tr("只代理本应用：WebView / Gecko 与下载都指向 127.0.0.1，不使用系统 VPN"),
                        onClick = { },
                    )
                }
            }

            if (showLogs) {
                item { SmallTitle(text = tr("内核日志")) }
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                        insideMargin = PaddingValues(12.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(androidx.compose.ui.graphics.Color(0x11000000))
                                .padding(8.dp),
                        ) {
                            val tail = CoreController.logs.takeLast(12)
                            if (tail.isEmpty()) {
                                Text(text = tr("暂无日志"), fontSize = 11.sp)
                            } else {
                                tail.forEach { line ->
                                    Text(text = line, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatTime(epoch: Long): String {
    if (epoch <= 0L) return "-"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epoch))
}