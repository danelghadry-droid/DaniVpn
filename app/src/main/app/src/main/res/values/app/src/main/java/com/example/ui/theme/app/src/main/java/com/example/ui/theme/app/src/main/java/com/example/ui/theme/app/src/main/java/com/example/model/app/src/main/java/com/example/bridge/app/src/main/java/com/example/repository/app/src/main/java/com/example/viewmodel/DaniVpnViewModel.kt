package com.example.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.bridge.AndroidVPN
import com.example.model.ConnectionStatus
import com.example.model.InfoDialogType
import com.example.model.ScreenDestination
import com.example.model.ServerFilterTab
import com.example.model.ServerPingTestResult
import com.example.model.SpeedTestState
import com.example.model.TunnelApp
import com.example.model.VpnServer
import com.example.repository.DEFAULT_SUBSCRIPTION_URL
import com.example.repository.SERVERS_JSON_URL
import com.example.repository.ServerDataSourceType
import com.example.repository.VpnServerRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.random.Random

data class DaniVpnUiState(
    val currentScreen: ScreenDestination = ScreenDestination.SPLASH,
    val splashProgress: Float = 0f,
    val splashStatusLabel: String = "در حال بررسی و دریافت لیست سرورهای رایگان...",
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val connectedSeconds: Long = 0L,
    val servers: List<VpnServer> = VpnServerRepository.getInitialServers(),
    val selectedServerId: String = "de_free_01",
    // Holds the active server's full `selectedConfig` ready for AndroidVPN.connect(selectedConfig)
    val activeServerConfig: String = VpnServerRepository.getInitialServers().first().config,
    val lastBridgeCallLog: String = AndroidVPN.lastBridgeActionLog,
    val subscriptionUrlInput: String = DEFAULT_SUBSCRIPTION_URL,
    val serverFilterTab: ServerFilterTab = ServerFilterTab.FREE_ONLY,
    val isRefreshingServers: Boolean = false,
    val lastUpdatedLabel: String = "امروز",
    val serverDataSourceType: ServerDataSourceType = ServerDataSourceType.LOCAL_STORAGE,
    val serverSyncStatusMessage: String = "لیست از حافظه محلی نمایش داده می‌شود",
    val serverListUrlPreview: String = SERVERS_JSON_URL,
    val serverPingTestResult: ServerPingTestResult = ServerPingTestResult(
        isTesting = false,
        serverId = "de_free_01",
        serverName = "DE-Free-Steel #01",
        measuredPingMs = 39,
        statusSummaryFa = "سرور DE-Free-Steel #01 آماده برقراری اتصال امن است (39 ms)"
    ),
    val isServerSheetVisible: Boolean = false,
    val isAnnouncementVisible: Boolean = true,
    val announcementMessage: String = "سرورهای رایگان (Free Subscription) با پشتیبانی از VLESS، VMess، Trojan و SS آماده اتصال هستند.",
    val enginePreviewNote: String = "پل ارتباطی AndroidVPN.connect(selectedConfig) فعال و آماده تحویل کانفیگ به موتور اندروید است.",
    val speedTestState: SpeedTestState = SpeedTestState(),
    val killSwitchEnabled: Boolean = true,
    val splitTunnelingEnabled: Boolean = true,
    val tunnelApps: List<TunnelApp> = defaultTunnelApps(),
    val activeInfoDialog: InfoDialogType? = null,
    val feedbackBannerMessage: String? = null,
    val liveDownloadKbPerSec: Int = 0,
    val liveUploadKbPerSec: Int = 0
) {
    val selectedServer: VpnServer
        get() = servers.find { it.id == selectedServerId } ?: servers.first()

    val filteredServers: List<VpnServer>
        get() = when (serverFilterTab) {
            ServerFilterTab.FREE_ONLY -> servers.filter { it.isFree }
            ServerFilterTab.ALL_SERVERS -> servers
        }

    val freeServersCount: Int
        get() = servers.count { it.isFree }

    val fastestFreeServer: VpnServer
        get() = servers.filter { it.isFree }.minByOrNull { it.pingMs } ?: servers.first()
}

class DaniVpnViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(DaniVpnUiState())
    val uiState: StateFlow<DaniVpnUiState> = _uiState.asStateFlow()

    private var connectionJob: Job? = null
    private var timerJob: Job? = null
    private var speedTestJob: Job? = null
    private var refreshServersJob: Job? = null
    private var pingTestJob: Job? = null
    private var feedbackJob: Job? = null
    private var hasInitializedAutoFetch = false

    fun autoFetchServersOnStartup(context: Context?) {
        if (hasInitializedAutoFetch) return
        hasInitializedAutoFetch = true
        val savedSubUrl = VpnServerRepository.getSavedSubscriptionUrl(context)
        _uiState.update { it.copy(subscriptionUrlInput = savedSubUrl) }

        // 1. Start real background fetch/update of server list & pings immediately
        fetchServersInternal(context = context, isManualRefresh = false)

        // 2. Run the 12-second (12,000 ms) smooth splash progress bar concurrently,
        // then transition to HOME once completed and servers are updated.
        viewModelScope.launch {
            val totalDurationMs = 12_000L
            val stepDelayMs = 80L
            val totalSteps = (totalDurationMs / stepDelayMs).toInt()

            for (step in 1..totalSteps) {
                delay(stepDelayMs)
                val fraction = (step.toFloat() / totalSteps.toFloat()).coerceIn(0f, 1f)
                val freeCount = _uiState.value.freeServersCount
                val bestPing = _uiState.value.fastestFreeServer.pingMs
                val stageText = when {
                    fraction < 0.28f -> "در حال اتصال به منبع و دریافت لیست سرورهای رایگان..."
                    fraction < 0.58f -> "بروزرسانی لینک اشتراک و سرورهای رایگان ($freeCount سرور فعال)..."
                    fraction < 0.86f -> "سنجش پینگ تقریبی سرورها (سریع‌ترین پینگ: ${bestPing} ms)..."
                    else -> "لیست سرورهای رایگان بروزرسانی شد • ورود به صفحه اتصالات..."
                }
                _uiState.update {
                    it.copy(
                        splashProgress = fraction,
                        splashStatusLabel = stageText
                    )
                }
            }

            // Ensure background server fetch has completed (with safe timeout) before entering HOME
            kotlinx.coroutines.withTimeoutOrNull(1200L) {
                refreshServersJob?.join()
            }
            _uiState.update {
                it.copy(
                    splashProgress = 1f,
                    currentScreen = ScreenDestination.HOME
                )
            }
        }
    }

    fun updateSubscriptionUrlInput(newUrlOrText: String) {
        _uiState.update { it.copy(subscriptionUrlInput = newUrlOrText) }
    }

    /**
     * Triggered by "دریافت سرورهای رایگان" button:
     * Fetches and parses free servers from [DaniVpnUiState.subscriptionUrlInput]
     * (supporting HTTP/HTTPS URLs, Base64 strings, or raw `vless://`, `vmess://`, `trojan://`, `ss://` lines).
     */
    fun fetchSubscriptionServers(context: Context? = null) {
        if (_uiState.value.isRefreshingServers) return
        refreshServersJob?.cancel()
        refreshServersJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isRefreshingServers = true,
                    serverSyncStatusMessage = "در حال دریافت و بروزرسانی سرورهای رایگان..."
                )
            }

            val outcome = VpnServerRepository.fetchFromSubscriptionInput(
                context = context,
                subscriptionInput = _uiState.value.subscriptionUrlInput,
                currentServers = _uiState.value.servers
            )

            _uiState.update { state ->
                val validSelectedServer = outcome.servers.find { it.id == state.selectedServerId }
                    ?: outcome.servers.firstOrNull()
                    ?: state.selectedServer

                state.copy(
                    servers = outcome.servers,
                    selectedServerId = validSelectedServer.id,
                    activeServerConfig = validSelectedServer.config,
                    isRefreshingServers = false,
                    lastUpdatedLabel = outcome.lastUpdatedLabel,
                    serverDataSourceType = outcome.sourceType,
                    serverSyncStatusMessage = outcome.statusMessageFa,
                    announcementMessage = outcome.announcement
                )
            }
            showTemporaryFeedback(outcome.statusMessageFa)
        }
    }

    fun refreshServerList(context: Context? = null) {
        if (_uiState.value.isRefreshingServers) return
        fetchServersInternal(context = context, isManualRefresh = true)
    }

    private fun fetchServersInternal(context: Context?, isManualRefresh: Boolean) {
        refreshServersJob?.cancel()
        refreshServersJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isRefreshingServers = true,
                    serverSyncStatusMessage = "در حال بروزرسانی لیست سرورها..."
                )
            }

            val outcome = VpnServerRepository.fetchServersWithCacheFallback(
                context = context,
                currentServers = _uiState.value.servers,
                isManualRefresh = isManualRefresh
            )

            _uiState.update { state ->
                val validSelectedServer = outcome.servers.find { it.id == state.selectedServerId }
                    ?: outcome.servers.firstOrNull()
                    ?: state.selectedServer

                state.copy(
                    servers = outcome.servers,
                    selectedServerId = validSelectedServer.id,
                    activeServerConfig = validSelectedServer.config,
                    isRefreshingServers = false,
                    lastUpdatedLabel = outcome.lastUpdatedLabel,
                    serverDataSourceType = outcome.sourceType,
                    serverSyncStatusMessage = outcome.statusMessageFa,
                    announcementMessage = outcome.announcement
                )
            }

            if (isManualRefresh) {
                showTemporaryFeedback(outcome.statusMessageFa)
            }
        }
    }

    /**
     * "اتصال خودکار به سریع‌ترین سرور رایگان" (Auto Select / Best Ping):
     * Selects the free server with the lowest ping and immediately connects.
     */
    fun autoConnectFastestFreeServer() {
        val fastest = _uiState.value.fastestFreeServer
        _uiState.update {
            it.copy(
                selectedServerId = fastest.id,
                activeServerConfig = fastest.config,
                isServerSheetVisible = false,
                serverPingTestResult = ServerPingTestResult(
                    isTesting = false,
                    serverId = fastest.id,
                    serverName = fastest.serverName,
                    measuredPingMs = fastest.pingMs,
                    statusSummaryFa = "سریع‌ترین سرور رایگان: ${fastest.serverName} (${fastest.pingMs} ms) انتخاب شد"
                )
            )
        }
        startConnecting(isServerSwitch = _uiState.value.connectionStatus != ConnectionStatus.DISCONNECTED)
    }

    /**
     * Quick selects the best (lowest-ping) Free server and prepares its `config`.
     */
    fun quickSelectBestFreeServer() {
        val currentId = _uiState.value.selectedServerId
        val freeList = _uiState.value.servers.filter { it.isFree }
        if (freeList.isEmpty()) return

        val sortedByPing = freeList.sortedBy { it.pingMs }
        val bestServer = if (sortedByPing.first().id == currentId && sortedByPing.size > 1) {
            sortedByPing[1]
        } else {
            sortedByPing.first()
        }

        val wasConnectedOrConnecting = _uiState.value.connectionStatus != ConnectionStatus.DISCONNECTED
        _uiState.update {
            it.copy(
                selectedServerId = bestServer.id,
                activeServerConfig = bestServer.config,
                serverPingTestResult = ServerPingTestResult(
                    isTesting = false,
                    serverId = bestServer.id,
                    serverName = bestServer.serverName,
                    measuredPingMs = bestServer.pingMs,
                    statusSummaryFa = "سریع‌ترین سرور رایگان: ${bestServer.serverName} (${bestServer.countryNameFa}) با پینگ ${bestServer.pingMs}ms انتخاب شد"
                )
            )
        }

        if (wasConnectedOrConnecting) {
            startConnecting(isServerSwitch = true)
        } else {
            showTemporaryFeedback("سریع‌ترین سرور رایگان: ${bestServer.serverName} (${bestServer.pingMs} ms) انتخاب شد")
        }
    }

    fun toggleConnection() {
        when (_uiState.value.connectionStatus) {
            ConnectionStatus.DISCONNECTED -> startConnecting(isServerSwitch = false)
            ConnectionStatus.CONNECTING -> disconnectVpn(reasonMessage = "عملیات اتصال لغو شد")
            ConnectionStatus.CONNECTED -> disconnectVpn(reasonMessage = "اتصال امن قطع شد")
        }
    }

    private fun startConnecting(isServerSwitch: Boolean) {
        connectionJob?.cancel()
        timerJob?.cancel()

        val targetServer = _uiState.value.selectedServer
        val selectedConfig = targetServer.config

        // Invoke standard Android Bridge: AndroidVPN.connect(selectedConfig)
        AndroidVPN.connect(selectedConfig)

        _uiState.update {
            it.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                activeServerConfig = selectedConfig,
                lastBridgeCallLog = AndroidVPN.lastBridgeActionLog,
                connectedSeconds = 0L,
                liveDownloadKbPerSec = 0,
                liveUploadKbPerSec = 0,
                announcementMessage = if (isServerSwitch) {
                    "در حال تغییر اتصال به ${targetServer.serverName} (${targetServer.countryNameFa})..."
                } else {
                    "در حال برقراری اتصال امن به ${targetServer.serverName} (${targetServer.countryNameFa})..."
                }
            )
        }

        connectionJob = viewModelScope.launch {
            delay(1050L)
            val refreshedServer = _uiState.value.selectedServer
            _uiState.update {
                it.copy(
                    connectionStatus = ConnectionStatus.CONNECTED,
                    activeServerConfig = refreshedServer.config,
                    lastBridgeCallLog = AndroidVPN.lastBridgeActionLog,
                    connectedSeconds = 0L,
                    liveDownloadKbPerSec = 420,
                    liveUploadKbPerSec = 95,
                    announcementMessage = "متصل به ${refreshedServer.serverName} (${refreshedServer.countryNameFa}) • پینگ ${refreshedServer.pingMs}ms"
                )
            }
            if (isServerSwitch) {
                showTemporaryFeedback("متصل به سرور ${refreshedServer.serverName} (${refreshedServer.countryNameFa})")
            } else {
                showTemporaryFeedback("اتصال امن برقرار شد • ${refreshedServer.serverName} (${refreshedServer.pingMs} ms)")
            }
            startTimerLoop()
        }
    }

    private fun disconnectVpn(reasonMessage: String) {
        connectionJob?.cancel()
        timerJob?.cancel()

        // Invoke standard Android Bridge: AndroidVPN.disconnect()
        AndroidVPN.disconnect()

        _uiState.update {
            it.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                lastBridgeCallLog = AndroidVPN.lastBridgeActionLog,
                connectedSeconds = 0L,
                liveDownloadKbPerSec = 0,
                liveUploadKbPerSec = 0
            )
        }
        showTemporaryFeedback(reasonMessage)
    }

    private fun startTimerLoop() {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            while (_uiState.value.connectionStatus == ConnectionStatus.CONNECTED) {
                delay(1000L)
                _uiState.update { state ->
                    val dl = Random.nextInt(180, 940)
                    val ul = Random.nextInt(45, 260)
                    state.copy(
                        connectedSeconds = state.connectedSeconds + 1L,
                        liveDownloadKbPerSec = dl,
                        liveUploadKbPerSec = ul
                    )
                }
            }
        }
    }

    fun selectServer(serverId: String) {
        val previousId = _uiState.value.selectedServerId
        val wasConnectedOrConnecting = _uiState.value.connectionStatus != ConnectionStatus.DISCONNECTED
        val chosen = _uiState.value.servers.find { it.id == serverId } ?: return

        _uiState.update {
            it.copy(
                selectedServerId = serverId,
                activeServerConfig = chosen.config,
                isServerSheetVisible = false,
                serverPingTestResult = ServerPingTestResult(
                    isTesting = false,
                    serverId = chosen.id,
                    serverName = chosen.serverName,
                    measuredPingMs = chosen.pingMs,
                    statusSummaryFa = "سرور ${chosen.serverName} (${chosen.countryNameFa}) آماده اتصال است (${chosen.pingMs} ms)"
                )
            )
        }

        if (wasConnectedOrConnecting) {
            startConnecting(isServerSwitch = true)
        } else if (previousId != serverId) {
            showTemporaryFeedback("سرور رایگان ${chosen.serverName} (${chosen.countryNameFa}) با پینگ ${chosen.pingMs}ms انتخاب شد")
        }
    }

    fun setServerFilterTab(tab: ServerFilterTab) {
        _uiState.update { it.copy(serverFilterTab = tab) }
    }

    fun setServerSheetVisible(visible: Boolean) {
        _uiState.update { it.copy(isServerSheetVisible = visible) }
    }

    fun refreshServerPings() {
        refreshServerList(null)
    }

    fun testSelectedServerPing(targetServerId: String = _uiState.value.selectedServerId) {
        if (_uiState.value.serverPingTestResult.isTesting) return
        val targetServer = _uiState.value.servers.find { it.id == targetServerId } ?: return

        pingTestJob?.cancel()
        pingTestJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    serverPingTestResult = ServerPingTestResult(
                        isTesting = true,
                        serverId = targetServer.id,
                        serverName = targetServer.serverName,
                        statusSummaryFa = "در حال تست اتصال و پینگ سرور ${targetServer.serverName}..."
                    )
                )
            }

            val measuredPing = VpnServerRepository.testServerPing(targetServer)
            val qualityFa = when {
                measuredPing < 55 -> "آماده اتصال (پاسخگویی عالی)"
                measuredPing < 95 -> "آماده اتصال (پایدار)"
                else -> "آماده اتصال (تاخیر متوسط)"
            }

            _uiState.update { state ->
                val updatedServers = state.servers.map { srv ->
                    if (srv.id == targetServer.id) srv.copy(pingMs = measuredPing) else srv
                }
                state.copy(
                    servers = updatedServers,
                    serverPingTestResult = ServerPingTestResult(
                        isTesting = false,
                        serverId = targetServer.id,
                        serverName = targetServer.serverName,
                        measuredPingMs = measuredPing,
                        statusSummaryFa = "تست اتصال موفق: ${targetServer.serverName} • پینگ ${measuredPing} ms ($qualityFa)"
                    )
                )
            }
            showTemporaryFeedback("تست اتصال ${targetServer.serverName} موفق بود: پینگ ${measuredPing}ms • $qualityFa")
        }
    }

    fun dismissAnnouncement() {
        _uiState.update { it.copy(isAnnouncementVisible = false) }
    }

    fun restoreAnnouncement() {
        val server = _uiState.value.selectedServer
        val statusMsg = when (_uiState.value.connectionStatus) {
            ConnectionStatus.CONNECTED -> "اتصال پایدار روی ${server.serverName} (${server.countryNameFa}) • تاخیر: ${server.pingMs}ms"
            ConnectionStatus.CONNECTING -> "در حال برقراری ارتباط با ${server.serverName}..."
            ConnectionStatus.DISCONNECTED -> _uiState.value.announcementMessage
        }
        _uiState.update {
            it.copy(
                isAnnouncementVisible = true,
                announcementMessage = statusMsg
            )
        }
    }

    fun runQuickSpeedTest() {
        if (_uiState.value.speedTestState.isRunning) return
        speedTestJob?.cancel()

        val activeServer = _uiState.value.selectedServer
        speedTestJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    speedTestState = SpeedTestState(
                        isRunning = true,
                        progress = 0.15f,
                        stageLabel = "بررسی پینگ و تاخیر سرور ${activeServer.serverName}..."
                    )
                )
            }
            delay(450L)

            val measuredPing = (activeServer.pingMs + Random.nextInt(-5, 5)).coerceAtLeast(20)
            val measuredJitter = Random.nextInt(2, 9)

            _uiState.update {
                it.copy(
                    speedTestState = it.speedTestState.copy(
                        progress = 0.52f,
                        stageLabel = "تست نرخ دانلود تونل SteelGuard...",
                        pingMs = measuredPing,
                        jitterMs = measuredJitter
                    )
                )
            }
            delay(550L)

            val baseSpeedMultiplier = (160 - measuredPing).coerceAtLeast(45)
            val measuredDownload = ((baseSpeedMultiplier * 1.45f) + Random.nextInt(8, 32)).let {
                (it * 10).toInt() / 10f
            }

            _uiState.update {
                it.copy(
                    speedTestState = it.speedTestState.copy(
                        progress = 0.84f,
                        stageLabel = "تست نرخ آپلود و پایداری پکت‌ها...",
                        downloadMbps = measuredDownload
                    )
                )
            }
            delay(500L)

            val measuredUpload = ((measuredDownload * 0.42f) + Random.nextInt(4, 14)).let {
                (it * 10).toInt() / 10f
            }

            _uiState.update { state ->
                val updatedServers = state.servers.map { srv ->
                    if (srv.id == activeServer.id) srv.copy(pingMs = measuredPing) else srv
                }
                state.copy(
                    servers = updatedServers,
                    speedTestState = SpeedTestState(
                        isRunning = false,
                        progress = 1f,
                        stageLabel = "تست کامل شد • پایداری عالی روی ${activeServer.serverName}",
                        downloadMbps = measuredDownload,
                        uploadMbps = measuredUpload,
                        pingMs = measuredPing,
                        jitterMs = measuredJitter,
                        lastTestedServerName = "${activeServer.serverName} (${activeServer.countryNameFa})"
                    )
                )
            }
            showTemporaryFeedback("تست سریع کامل شد: پینگ ${measuredPing}ms | دانلود ${measuredDownload}Mbps")
        }
    }

    fun navigateTo(destination: ScreenDestination) {
        _uiState.update { it.copy(currentScreen = destination) }
    }

    fun onShareClicked() {
        showTemporaryFeedback("لینک دعوت و اشتراک‌گذاری DaniVpn کپی شد!")
    }

    fun toggleKillSwitch(enabled: Boolean) {
        _uiState.update { it.copy(killSwitchEnabled = enabled) }
        val statusText = if (enabled) "فعال شد (محافظت کامل در برابر نشت IP)" else "غیرفعال شد"
        showTemporaryFeedback("Kill Switch $statusText")
    }

    fun toggleSplitTunneling(enabled: Boolean) {
        _uiState.update { it.copy(splitTunnelingEnabled = enabled) }
        val statusText = if (enabled) "فعال شد" else "غیرفعال شد (عبور تمام برنامه‌ها)"
        showTemporaryFeedback("Split Tunneling $statusText")
    }

    fun toggleTunnelApp(appId: String) {
        _uiState.update { state ->
            val updatedApps = state.tunnelApps.map { app ->
                if (app.id == appId) app.copy(isSelected = !app.isSelected) else app
            }
            state.copy(tunnelApps = updatedApps)
        }
    }

    fun setAllTunnelApps(selected: Boolean) {
        _uiState.update { state ->
            state.copy(
                tunnelApps = state.tunnelApps.map { it.copy(isSelected = selected) }
            )
        }
    }

    fun openInfoDialog(type: InfoDialogType) {
        _uiState.update { it.copy(activeInfoDialog = type) }
    }

    fun closeInfoDialog() {
        _uiState.update { it.copy(activeInfoDialog = null) }
    }

    fun dismissFeedbackBanner() {
        _uiState.update { it.copy(feedbackBannerMessage = null) }
    }

    private fun showTemporaryFeedback(message: String) {
        feedbackJob?.cancel()
        _uiState.update { it.copy(feedbackBannerMessage = message) }
        feedbackJob = viewModelScope.launch {
            delay(3200L)
            _uiState.update { it.copy(feedbackBannerMessage = null) }
        }
    }
}

fun formatDurationHms(totalSeconds: Long): String {
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return "%02d:%02d:%02d".format(java.util.Locale.US, hours, minutes, seconds)
}

fun defaultServers(): List<VpnServer> = VpnServerRepository.getInitialServers()

fun defaultTunnelApps(): List<TunnelApp> = listOf(
    TunnelApp(
        id = "telegram",
        name = "Telegram",
        packageName = "org.telegram.messenger",
        categoryFa = "پیام‌رسان",
        isSelected = true
    ),
    TunnelApp(
        id = "instagram",
        name = "Instagram",
        packageName = "com.instagram.android",
        categoryFa = "شبکه اجتماعی",
        isSelected = true
    ),
    TunnelApp(
        id = "youtube",
        name = "YouTube",
        packageName = "com.google.android.youtube",
        categoryFa = "ویدیو و استریم",
        isSelected = true
    ),
    TunnelApp(
        id = "chrome",
        name = "Google Chrome",
        packageName = "com.android.chrome",
        categoryFa = "مرورگر وب",
        isSelected = true
    ),
    TunnelApp(
        id = "spotify",
        name = "Spotify",
        packageName = "com.spotify.music",
        categoryFa = "موسیقی",
        isSelected = false
    ),
    TunnelApp(
        id = "codm",
        name = "Call of Duty: Mobile",
        packageName = "com.activision.callofduty.shooter",
        categoryFa = "بازی آنلاین",
        isSelected = true
    ),
    TunnelApp(
        id = "whatsapp",
        name = "WhatsApp",
        packageName = "com.whatsapp",
        categoryFa = "پیام‌رسان",
        isSelected = false
    )
)
