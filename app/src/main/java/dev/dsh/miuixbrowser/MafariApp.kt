package dev.dsh.miuixbrowser

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 持有进程级容器 [container]，并在主进程里启动 [StartupCoordinator]（加密库预热等，见该类）。
 * GeckoView 会拉起子进程（内容进程 / 隔离进程），它们也会走 Application.onCreate，
 * 但子进程不需要这份库，所以启动编排只在主进程里做。
 */
class MafariApp : Application() {

    /** 进程内共享的设置 / 书签 / 历史 / 拓展存储（懒创建，见 [AppContainer]）。 */
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        dev.dsh.miuixbrowser.i18n.I18n.init(this)
        container = AppContainer(this)
        if (Application.getProcessName() == packageName) {
            StartupCoordinator.onProcessCreate(this)
            // 代理节点库（JSON，仅主进程使用；幂等）
            dev.dsh.miuixbrowser.proxy.NodeStore.init(this)

            // 内置代理：随应用启动自动连接，不依赖浏览器页面是否在前台。
            // （BrowserStartupJobs 里也有同样的逻辑，靠 running 判重，幂等。）
            appScope.launch {
                delay(600)
                val lib = dev.dsh.miuixbrowser.proxy.NodeStore.library
                if (lib.coreEnabled && lib.autoStart) {
                    val node = lib.selectedNode()
                    if (node != null && !dev.dsh.miuixbrowser.proxy.CoreController.state.running) {
                        dev.dsh.miuixbrowser.proxy.CoreController.start(
                            context = this@MafariApp,
                            node = node,
                            mode = lib.mode,
                            webView = !container.settings.geckoMode ||
                                dev.dsh.miuixbrowser.engine.EngineSupport.webViewTouched,
                        )
                    }
                }
            }
        }
    }
}