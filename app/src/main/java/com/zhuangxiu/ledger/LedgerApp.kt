package com.zhuangxiu.ledger

import android.app.Application
import androidx.work.Configuration
import com.zhuangxiu.ledger.notification.Notifier
import com.zhuangxiu.ledger.notification.ReminderWorker
import com.zhuangxiu.ledger.update.AppVersion
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/** 应用入口：初始化 Hilt、通知渠道和每日提醒任务 */
@HiltAndroidApp
class LedgerApp : Application(), Configuration.Provider {

    // 支持未运行自动初始化 Provider 的宿主按需取得默认 WorkManager。
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    @Inject
    lateinit var notifier: Notifier

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        notifier.ensureChannels()
        val appContext = applicationContext
        appScope.launch {
            runCatching { ReminderWorker.schedule(appContext) }
            runCatching { cleanupStaleCache(appContext.cacheDir) }
        }
    }

    private fun cleanupStaleCache(cacheDir: File) {
        val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
        File(cacheDir, "backups").listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) file.delete()
        }
        cacheDir.listFiles { file ->
            file.isFile && file.name.startsWith("ledger-drive-restore-") && file.name.endsWith(".zip") && file.lastModified() < cutoff
        }?.forEach { it.delete() }

        val currentVersion = AppVersion.parse(BuildConfig.VERSION_NAME) ?: return
        File(cacheDir, "updates").listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val versionMatch = Regex("""update-(\d+\.\d+\.\d+)-""").find(file.name)
            val version = versionMatch?.groupValues?.get(1)?.let(AppVersion::parse)
            if (version != null && version <= currentVersion) {
                file.delete()
            } else if (version == null && file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }
}
