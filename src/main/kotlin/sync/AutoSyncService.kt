package sync

import com.intellij.ide.AppLifecycleListener
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import sync.AutoSync.Status

class SyncStartup : ProjectActivity, AppLifecycleListener {
    override suspend fun execute(project: Project) = start()
    override fun welcomeScreenDisplayed() = start()
    private fun start() {
        val app = ApplicationManager.getApplication()
        if (!app.isHeadlessEnvironment) app.invokeLater {
            if (!app.isDisposed) service<AutoSyncService>().start()
        }
    }
}

@Service(Service.Level.APP)
class AutoSyncService : Disposable {
    private val client by lazy { WebDavClient() }
    private var timer: ScheduledFuture<*>? = null
    @Volatile private var generation = 0L
    private var editing = false
    private var last: Status? = null

    // Opening the settings page pauses background work, including while a manual preview is open.
    fun edit(value: Boolean) {
        editing = value
        if (value) stop() else start()
    }

    fun start() {
        val state = Settings.instance().state
        if (editing || timer != null || !state.autoSync) return
        val id = ++generation
        val scope = SyncCategory.parse(state.categories.orEmpty())
        val url = state.url.orEmpty()
        val user = state.username.orEmpty()
        val interval = state.intervalMinutes.coerceIn(5, 1440)
        var baseline = state.baseline
        var startup = true
        timer = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
            if (generation != id) return@scheduleWithFixedDelay
            val result = try {
                require(scope.isNotEmpty() && url.isNotBlank())
                val plugins = if (SyncCategory.PLUGINS in scope) Settings.exportPluginList() else ""
                AutoSync.check(client, url, user, Settings.instance().password, ConfigStore(PathManager.getConfigDir()),
                    plugins, scope, baseline) { !startup && generation == id }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@scheduleWithFixedDelay
            } catch (_: Exception) {
                AutoSync.Result(Status.FAILED, baseline)
            }
            startup = false
            baseline = result.baseline()
            SwingUtilities.invokeLater {
                if (generation == id) {
                    state.baseline = result.baseline()
                    report(result.status(), state.language != "en")
                }
            }
        }, 0, interval.toLong(), TimeUnit.MINUTES)
    }

    private fun report(status: Status, zh: Boolean) {
        if (status == last) return
        last = status
        fun tr(c: String, e: String) = if (zh) c else e
        val message = when (status) {
            Status.CURRENT, Status.PENDING -> return
            Status.UPLOADED -> tr("已自动上传本机更改。", "Local changes uploaded.")
            Status.FIRST_SYNC -> tr("尚未建立同步基准，请先查看云端差异。", "Preview cloud changes to establish a baseline.")
            Status.CLOUD_CHANGED -> tr("云端已更新，请查看差异并手动恢复。", "Cloud settings changed. Preview and restore manually.")
            Status.CONFLICT -> tr("两端均有更改，已阻止上传。请查看云端差异。", "Both sides changed. Upload blocked. Preview cloud changes.")
            Status.DELETION -> tr("上传会删除云端文件，请手动确认差异。", "Upload would delete cloud files. Review changes manually.")
            Status.FAILED -> tr("自动同步未能确认结果，请检查连接并查看云端差异。", "Sync could not be confirmed. Check the connection and preview cloud changes.")
        }
        val type = if (status == Status.UPLOADED) NotificationType.INFORMATION else NotificationType.WARNING
        NotificationGroupManager.getInstance().getNotificationGroup("WebDAV Sync")
            .createNotification("WebDAV Sync", message, type).notify(null)
    }

    private fun stop() {
        generation++
        timer?.cancel(true)
        timer = null
    }
    override fun dispose() = stop()
}
