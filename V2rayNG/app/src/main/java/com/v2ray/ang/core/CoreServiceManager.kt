package com.v2ray.ang.core

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.contracts.IDialerService
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.OutboundTrafficStat
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.BrowserDialerMode
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.UsageSampler
import com.v2ray.ang.handler.UsageStore
import com.v2ray.ang.handler.InboundSocketReaper
import com.v2ray.ang.handler.UsageLimitEngine
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.ProcessUidResolver
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.handler.UidTunnelMeter
import com.v2ray.ang.handler.VpnAppUsageTracker
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.service.DialerNativeService
import com.v2ray.ang.service.DialerWebviewService
import com.v2ray.ang.service.NetworkMonitor
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.ProcessFinder
import java.lang.ref.SoftReference

object CoreServiceManager {

    // Lazy: touching this object (QS tile, widget, UI) must not load libgojni and its Go runtime.
    private val coreController: CoreController by lazy { CoreNativeManager.newCoreController(CoreCallback()) }
    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null
    private var processFinder: XrayProcessFinder? = null
    private var browserDialer: IDialerService? = null
    private var networkMonitor: NetworkMonitor? = null
    private val connectionTestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var isReloading = false

    /** Set when an APP/CATEGORY/DOMAIN limit must rebuild routing; drained even if a handover held the lock. */
    @Volatile private var pendingPolicyReload = false

    /**
     * When true, the next policy reload also recreates the VPN TUN so keep-alive sockets die.
     * Soft core reload alone leaves HTTP/2 and QUIC streams open on the previous lim-* path.
     */
    @Volatile private var pendingPolicyKillSockets = false

    private val policyReloadLock = Any()

    /** Tun descriptor the core was started with, null in the proxy only and root run modes. */
    private var currentVpnInterface: ParcelFileDescriptor? = null

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            field = value
            val service = value?.get()?.getService()
            CoreNativeManager.initCoreEnv(service)
            // Register on every supported API: getConnectionOwnerUid needs Q+, but /proc/net
            // fallback works on older devices and is required for reliable appuid metering.
            if (service != null && processFinder == null) {
                processFinder = XrayProcessFinder(service)
                coreController.registerProcessFinder(processFinder)
            }
        }

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning(): Boolean {
        // A service instance in this process owns the native core; ask it directly.
        if (serviceControl?.get() != null) return coreController.isRunning
        // Other processes (UI, :tasks, a QS tile waking :daemon) read the daemon's published
        // heartbeat instead, so they never load the native core just to check the state.
        return UsageStore.isRunningPublished()
    }

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(vpnInterface: ParcelFileDescriptor?): Boolean {
        if (isRunning()) {
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core already running")
            return false
        }

        val service = getService()
        if (service == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Service is null")
            return false
        }

        try {
            doStartCoreLoop(service, vpnInterface)
            return true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            NotificationManager.cancelNotification()
            return false
        }
    }

    @Throws(Exception::class)
    private fun doStartCoreLoop(service: Service, vpnInterface: ParcelFileDescriptor?) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())

        currentVpnInterface = vpnInterface
        launchCore(service, vpnInterface)
        startNetworkMonitor(service)
    }

    @Throws(Exception::class)
    private fun launchCore(service: Service, vpnInterface: ParcelFileDescriptor?, isReload: Boolean = false) {
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid) ?: error("Failed to decode server config")

        // Daemon process must apply this itself — UI-side ensureEngine can race MMKV before
        // the service reads hev/route-only flags (log symptom: processFinder on 127.0.0.1).
        UidTunnelMeter.ensureEngine()

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop for ${config.remarks}")
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        LogUtil.d(AppConfig.TAG, result.content)
        if (!result.status) {
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }

        currentConfig = config
        var tunFd = vpnInterface?.fd ?: 0
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }
        val useHev = SettingsManager.isUsingHevTun()
        if (useHev) {
            tunFd = 0
        }
        LogUtil.w(
            AppConfig.TAG,
            "StartCore-Manager: hev=$useHev tunFd=$tunFd processRouting=${SettingsManager.canUseProcessRouting()}",
        )

        NotificationManager.showNotification(currentConfig)
        if (dialerAddr.isNotNullEmpty()) {
            CoreNativeManager.reconcileBrowserDialer(dialerAddr)
        }
        coreController.startLoop(result.content, tunFd)

        if (!isRunning()) {
            error("Core failed to start")
        }

        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }
        when (dialerMode) {
            BrowserDialerMode.OKHTTP -> {
                browserDialer = DialerNativeService()
                browserDialer!!.start(service, dialerAddr)
            }

            BrowserDialerMode.WEBVIEW -> {
                browserDialer = DialerWebviewService()
                browserDialer!!.start(service, dialerAddr)
            }

            else -> {}
        }

        if (!isReload) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
        }
        NotificationManager.startSpeedNotification()
        UsageSampler.start(service)
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started successfully")
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        connectionTestScope.coroutineContext.cancelChildren()
        // Hotspot sharing never outlives the connection (a restart keeps it).
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_USER_REQUESTED_STOP, false)) com.v2ray.ang.handler.HotspotShare.onDisconnect()
        val service = getService() ?: return false

        networkMonitor?.unregister()
        networkMonitor = null
        currentVpnInterface = null

        if (isRunning()) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    harvestStatsBeforeStop()
                    coreController.stopLoop()
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to stop V2Ray loop", e)
                }
                // Disconnected: nothing may keep flowing through sessions of the stopped core.
                runCatching { InboundSocketReaper.reap(service, null) }
            }
        }

        // Close existing browser dialer
        CoreNativeManager.reconcileBrowserDialer("")
        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }

        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        NotificationManager.cancelNotification()
        UsageSampler.stop()

        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
        }

        return true
    }

    /**
     * Subscribes to upstream network changes for whichever run mode is active.
     * All three services share this manager, so the tunnel recovers from a handover in proxy only
     * and root mode as well, not just behind the VPN interface.
     */
    private fun startNetworkMonitor(service: Service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (networkMonitor != null) return

        val connectivity = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkMonitor = NetworkMonitor(
            connectivity = connectivity,
            onUnderlyingNetworksChanged = { networks -> serviceControl?.get()?.setUnderlyingNetworks(networks) },
            onHandover = { reloadCore(killSockets = false) },
        ).also { it.register() }
    }

    /**
     * Restarts the core in place after the upstream network changed: the service, the notification
     * and the VPN interface all stay up, so nothing of this is visible.
     *
     * The config is rebuilt on purpose, outbound server domains are resolved while building it and
     * an address resolved on a network that is gone can be unusable on the new one.
     *
     * @return True if the core is running again.
     */
    private fun reloadCore(killSockets: Boolean): Boolean {
        if (isReloading) return false
        val service = getService() ?: return false
        if (!isRunning()) return false

        return try {
            isReloading = true
            connectionTestScope.coroutineContext.cancelChildren()
            LogUtil.i(
                AppConfig.TAG,
                "StartCore-Manager: Core reload start (killSockets=$killSockets)...",
            )

            // Read the counters one last time: whatever moved since the last usage tick would
            // otherwise vanish with the old instance (and a limit would under-count).
            harvestStatsBeforeStop()
            coreController.stopLoop()
            ProcessUidResolver.clearCache()
            // Sessions already accepted on the local HTTP/SOCKS inbound survive a loop restart;
            // end the ones owned by an app whose limit is used up so the block applies at once.
            runCatching {
                InboundSocketReaper.reap(service, UsageLimitEngine.blockedUids(service))
            }
            // Brief pause so the OS delivers RSTs for lim-*/HTTP-proxy keep-alives before the new
            // loop binds the same local ports. Without this, apps can keep streaming on sockets that
            // were opened under the previous (unblocked) routing. Removal: when stopLoop is proven
            // to close every inbound/outbound before return on all supported ABIs.
            try {
                Thread.sleep(if (killSockets) 200L else 120L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }

            var tunFd = currentVpnInterface
            if (killSockets) {
                val fresh = serviceControl?.get()?.recreateVpnInterfaceForPolicy()
                if (fresh != null) {
                    currentVpnInterface = fresh
                    tunFd = fresh
                    // New TUN ⇒ VPN NetworkStats counters restart; re-anchor so the next OS poll
                    // does not invent a huge delta or freeze metering.
                    runCatching { VpnAppUsageTracker.begin(service) }
                    LogUtil.w(AppConfig.TAG, "StartCore-Manager: TUN recreated for policy kill")
                } else {
                    LogUtil.w(
                        AppConfig.TAG,
                        "StartCore-Manager: TUN recreate unavailable; core reload only",
                    )
                }
            }
            launchCore(service, tunFd, isReload = true)

            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to reload core: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            false
        } finally {
            isReloading = false
        }
    }

    /**
     * Rebuilds routing (usage block/lim rules) and swaps the core in place; the VPN interface stays
     * up so traffic cannot leak onto the underlying network the way a full service restart would.
     * Retries when a handover/reload already holds [isReloading].
     *
     * @param killSockets When true, also recreates the VPN TUN so keep-alives on over-quota apps die.
     */
    fun reloadForPolicyChange(killSockets: Boolean = false) {
        pendingPolicyReload = true
        if (killSockets) pendingPolicyKillSockets = true
        CoroutineScope(Dispatchers.IO).launch { drainPolicyReload() }
    }

    /**
     * Same as [reloadForPolicyChange] but runs on the caller thread so the usage tick that crossed
     * the cap does not return until block rules are installed (or retries are exhausted).
     */
    fun reloadForPolicyChangeSync(killSockets: Boolean = false) {
        pendingPolicyReload = true
        if (killSockets) pendingPolicyKillSockets = true
        drainPolicyReload()
    }

    private fun drainPolicyReload() {
        synchronized(policyReloadLock) {
            var attempts = 0
            while (pendingPolicyReload && attempts < 8) {
                pendingPolicyReload = false
                val kill = pendingPolicyKillSockets
                pendingPolicyKillSockets = false
                attempts++
                if (reloadCore(killSockets = kill)) {
                    LogUtil.i(
                        AppConfig.TAG,
                        "StartCore-Manager: Policy reload ok (attempt $attempts kill=$kill)",
                    )
                    continue
                }
                // Busy or not running — ask for another pass after a short wait; keep kill intent.
                pendingPolicyReload = true
                if (kill) pendingPolicyKillSockets = true
                LogUtil.w(AppConfig.TAG, "StartCore-Manager: Policy reload deferred (attempt $attempts)")
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
            if (pendingPolicyReload) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Policy reload gave up after $attempts attempts")
            }
        }
    }

    /**
     * Full VPN restart — only for explicit user/engine switches. Do not use for APP limit
     * enforcement: tearing the VPN down opens a window where apps reach the internet directly
     * (unmetered, unblocked) on the underlying network.
     */
    fun restartForPolicyChange() {
        CoroutineScope(Dispatchers.IO).launch {
            val control = serviceControl?.get() ?: return@launch
            if (isReloading) return@launch
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Policy restart (engine/VPN)")
            try {
                isReloading = true
                control.stopService()
                delay(500L)
                LauncherManager.startService(control.getService())
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Policy restart failed", e)
            } finally {
                isReloading = false
            }
        }
    }

    /**
     * Queries and resets all outbound traffic counters in one core call.
     * Go side format: tag,direction,value;tag,direction,value;
     */
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
        val carried = synchronized(pendingStats) {
            val copy = ArrayList(pendingStats)
            pendingStats.clear()
            copy
        }
        if (!isRunning() || isReloading) return carried
        val result = ArrayList<OutboundTrafficStat>(carried)
        parseStats(coreController.queryAllOutboundTrafficStats(), result)
        return result
    }

    /** Counters read right before a stop/reload; handed to the next usage tick. */
    private val pendingStats = ArrayList<OutboundTrafficStat>()

    private fun harvestStatsBeforeStop() {
        if (!isRunning()) return
        runCatching {
            val out = ArrayList<OutboundTrafficStat>()
            parseStats(coreController.queryAllOutboundTrafficStats(), out)
            if (out.isNotEmpty()) synchronized(pendingStats) { pendingStats.addAll(out) }
        }
    }

    private fun parseStats(payload: String?, result: MutableList<OutboundTrafficStat>) {
        if (payload.isNullOrEmpty()) return

        payload.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach

            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach

            val value = parts[2].toLongOrNull() ?: return@forEach

            result.add(
                OutboundTrafficStat(
                    tag = parts[0],
                    direction = parts[1],
                    value = value,
                )
            )
        }
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
    private fun measureV2rayDelay(requestId: String) {
        val service = getService() ?: return
        if (!isRunning() || isReloading) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }

        connectionTestScope.coroutineContext.cancelChildren()
        connectionTestScope.launch {
            var time = -1L
            var errorStr = ""

            try {
                time = coreController.measureDelay(SettingsManager.getDelayTestUrl())
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                errorStr = e.message?.substringAfter("\":").orEmpty()
            }
            if (time == -1L) {
                ensureActive()
                try {
                    time = coreController.measureDelay(SettingsManager.getDelayTestUrl(true))
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                    errorStr = e.message?.substringAfter("\":").orEmpty()
                }
            }

            ensureActive()
            // Delay only: exit IP/country is measured on connect, never during ping tests.
            val result = ConnectionTestResult(delayMillis = time, errorMessage = errorStr)
            withContext(Dispatchers.Main.immediate) {
                if (isRunning()) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, result, requestId)
                } else {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                }
            }
        }.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            }
        }
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    /**
     * Resolves the owning UID for every TUN / local-proxy flow via [ProcessUidResolver]
     * (universal — same path for all packages).
     */
    private class XrayProcessFinder(private val context: Context) : ProcessFinder {
        override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
            val uid = ProcessUidResolver.resolve(
                context = context,
                network = network,
                srcIp = srcIP,
                srcPort = srcPort.toInt().coerceIn(0, 65535),
                destIp = destIP,
                destPort = destPort.toInt().coerceIn(0, 65535),
            )
            if (uid > 0) {
                LogUtil.d(
                    AppConfig.TAG,
                    "ProcessFinder: $network $srcIP:$srcPort -> $destIP:$destPort uid=$uid",
                )
            }
            return uid.toLong()
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    if (isRunning()) {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_RUNNING, "")
                    } else {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_RELOAD -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Policy reload")
                    reloadForPolicyChange()
                }

                AppConfig.MSG_SET_MODE -> {
                    val before = com.v2ray.ang.handler.ModeEngine.read()
                    val arg = intent.getSerializableExtra("content") as? String
                    val next = if (arg == "cycle") com.v2ray.ang.handler.ModeEngine.cycleNext(before)
                    else com.v2ray.ang.handler.ModeEngine.Mode.fromId(arg)
                    if (next != before) {
                        com.v2ray.ang.handler.ModeEngine.set(next)
                        LogUtil.i(AppConfig.TAG, "StartCore-Manager: mode ${before.id} -> ${next.id}")
                        if (isRunning()) restartForPolicyChange() else NotificationManager.refreshLanguage()
                    }
                }

                AppConfig.MSG_REFRESH_LANGUAGE -> {
                    NotificationManager.refreshLanguage()
                }

                AppConfig.MSG_STATE_STOP -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    serviceControl.stopService()
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.Default).launch {
                        try {
                            serviceControl.stopService()
                            delay(500L)
                            LauncherManager.startService(serviceControl.getService())
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    measureV2rayDelay(intent.getStringExtra("content").orEmpty())
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen on")
                    NotificationManager.startSpeedNotification()
                }
            }
        }
    }
}
