package com.openminis.app

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.openminis.app.browser.BrowserTabPool
import com.openminis.app.data.MountedFoldersStore
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.db.DatabaseVersionGuard
import com.openminis.app.data.repository.BackgroundSettingsRepository
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.repository.EnvVarRepository
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.data.repository.MemoryRepository
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.data.repository.WebAppShortcutRepository
import com.openminis.app.network.NetworkMonitor
import com.openminis.app.notification.BackgroundTaskNotifier
import com.openminis.app.ui.MinisImageFetcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Peacock Mythos: the nanoMuse/OpenMinis interface restored as the app
 * entry (owner direction 2026-12-29), with the model and agent backend
 * on the laptop bridge. The repositories the Compose UI reads are
 * initialised here exactly as upstream did before the hand-drawn
 * frontend replaced them; the local sandbox/offload bring-up stays off
 * because no native payload ships in this build.
 */
class MinisApp : Application(), ImageLoaderFactory {

    @Volatile
    var subsystemsInitialized: Boolean = false
        private set

    @Volatile
    var dbVersionDecision: DatabaseVersionGuard.Decision =
        DatabaseVersionGuard.Decision.PROCEED
        private set

    val chatRepositoryOrNull: ChatRepository?
        get() = if (subsystemsInitialized) chatRepository else null

    val providerRepositoryOrNull: ProviderRepository?
        get() = if (subsystemsInitialized) providerRepository else null

    fun subsystemsReady(): Boolean = subsystemsInitialized

    lateinit var database: AppDatabase
        private set
    lateinit var chatRepository: ChatRepository
        private set
    lateinit var providerRepository: ProviderRepository
        private set
    lateinit var envVarRepository: EnvVarRepository
        private set
    lateinit var skillRepository: SkillRepository
        private set
    lateinit var mcpRepository: MCPRepository
        private set
    lateinit var memoryRepository: MemoryRepository
        private set
    lateinit var webAppShortcutRepository: WebAppShortcutRepository
        private set
    lateinit var backgroundSettingsRepository: BackgroundSettingsRepository
        private set
    lateinit var backgroundTaskNotifier: BackgroundTaskNotifier
        private set
    lateinit var mountedFoldersStore: MountedFoldersStore
        private set

    fun isAppForeground(): Boolean = true

    private val _isAppForegroundFlow = MutableStateFlow(true)
    val isAppForegroundFlow: StateFlow<Boolean>
        get() = _isAppForegroundFlow

    val networkMonitor: NetworkMonitor = NetworkMonitor()

    val sharedBrowserTabPool: BrowserTabPool by lazy {
        BrowserTabPool(this).also { it.setSession("minis-browser-use") }
    }

    override fun onCreate() {
        super.onCreate()
        runCatching { com.openminis.app.service.SessionActivityTracker.init(this) } // Peacock Mythos
        // Peacock Mythos: session/access policy ready before navigation,
        // as in the upstream entry this build restores.
        runCatching { io.github.peacockmythos.guard.SessionAccess.initialize(this) }
        runCatching { io.github.peacockmythos.guard.AppAccess.initialize(this) }
        runCatching { com.openminis.app.data.FastModePrefs.prime(this) }
        runCatching { com.openminis.app.data.AutoCompactPrefs.prime(this) }
        dbVersionDecision = runCatching { DatabaseVersionGuard.evaluate(this) }
            .getOrDefault(DatabaseVersionGuard.Decision.PROCEED)
        try {
            if (dbVersionDecision ==
                DatabaseVersionGuard.Decision.SHOW_NEWER_DB_GUIDANCE
            ) {
                error("on-disk chat schema is newer than this build")
            }
            database = AppDatabase.getInstance(this)
            chatRepository = ChatRepository(database.chatDao())
            providerRepository = ProviderRepository(this)
            envVarRepository = EnvVarRepository(this)
            skillRepository = SkillRepository(this)
            mcpRepository = MCPRepository(this)
            memoryRepository = MemoryRepository(
                java.io.File(filesDir, "minis-global/memory"))
            webAppShortcutRepository =
                WebAppShortcutRepository(database.webAppShortcutDao())
            mountedFoldersStore = MountedFoldersStore(this)
            backgroundSettingsRepository = BackgroundSettingsRepository(this)
            backgroundTaskNotifier = BackgroundTaskNotifier(
                context = this,
                chatRepository = chatRepository,
                backgroundSettings = backgroundSettingsRepository,
                isAppForeground = ::isAppForeground,
            )
            subsystemsInitialized = true
            // Peacock Mythos: the feed store, its daily routine, check-ins
            // and the scheduled-task alarms only exist once FeedFlow is
            // initialised; nothing called it, so the feed stayed empty and
            // no routine was ever armed. The event poller likewise only
            // started after a reboot, so reminders never notified.
            runCatching { io.github.peacockmythos.feed.FeedFlow.init(this) }
            runCatching {
                com.openminis.app.scheduled.ScheduledTaskManager(this).rescheduleAll()
            }
            runCatching {
                val svc = android.content.Intent(
                    this, io.github.peacockmythos.notify.EventPollService::class.java)
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc)
                else startService(svc)
            }
        } catch (t: Throwable) {
            // subsystemsInitialized stays false; MainActivity shows the
            // recoverable guidance instead of composing against
            // unassigned repositories.
            android.util.Log.e("MinisApp", "subsystem init failed", t)
        }
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .components {
                add(MinisImageFetcher.Factory())
                add(MinisImageFetcher.UriFactory())
                add(MinisImageFetcher.MtimeKeyer())
                add(MinisImageFetcher.StringMtimeKeyer())
            }
            .build()
}
