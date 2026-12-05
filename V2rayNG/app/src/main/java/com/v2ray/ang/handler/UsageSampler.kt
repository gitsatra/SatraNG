package com.v2ray.ang.handler

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The only consumer of the core's outbound counters (reading them resets them).
 * Runs inside the daemon process for as long as the core runs, once per second:
 * ledger, live speed, session record, hybrid subscription delta, per-rule accounting and
 * enforcement. Everything the UI shows is read back from [UsageStore].
 */
object UsageSampler {

    /** Monotonic totals since the daemon started; the speed notification diffs against these. */
    data class Totals(
        val proxyUp: Long = 0L,
        val proxyDown: Long = 0L,
        val directUp: Long = 0L,
        val directDown: Long = 0L,
    )

    private const val TICK_MS = 1000L
    private const val SCREEN_OFF_TICK_MS = 5000L

    /** Min gap between TUN recreates when a blocked UID keeps transferring. */
    private const val SOCKET_KILL_MIN_INTERVAL_MS = 2_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastSocketKillMs = 0L

    @Volatile
    var totals = Totals()
        private set

    @Synchronized
    fun start(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        appContext = app
        finalizeStaleSession()
        lastSocketKillMs = 0L
        val startedAt = System.currentTimeMillis()
        val serverGuid = MmkvManager.getSelectServer().orEmpty()
        val serverName = serverGuid.takeIf { it.isNotBlank() }?.let { MmkvManager.decodeServerConfig(it)?.remarks }.orEmpty()
        job = scope.launch {
            runCatching { UsageStore.prune() }
            runCatching { VpnAppUsageTracker.begin(app) }
            var lastAppSample = System.currentTimeMillis()
            var proxySinceAppSample = 0L
            var sessionUp = 0L
            var sessionDown = 0L
            var lastTick = System.currentTimeMillis()
            var secondsCarry = 0L
            var tickCount = 0
            var globalNotified = false
            val pm = app.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager

            // Idle auto-stop state: when the screen went off, when real activity was last seen,
            // and the sliding traffic window that separates a stream from a short sync burst.
            val idleWindow = IdleAutoStop.TrafficWindow()
            var screenOffSince = if (pm?.isInteractive == false) System.currentTimeMillis() else 0L
            var lastActivity = System.currentTimeMillis()
            var idleEnabled = IdleAutoStop.isEnabled()
            var idleMinutes = IdleAutoStop.timeoutMinutes()
            var idlePrefsRead = System.currentTimeMillis()

            // Ledger writes are batched: multi-process MMKV encodes are synchronous, and a
            // per-second write of day/hour/server/app counters costs more than the numbers gain.
            var pendingUp = 0L
            var pendingDown = 0L
            var pendingSeconds = 0L
            var pendingProxyUp = 0L
            var pendingProxyDown = 0L
            var lastLedgerFlush = System.currentTimeMillis()

            // /proc scans and NetworkStats queries are far too expensive for a 1 Hz tick; the
            // per-UID ledgers only need a coarse cadence (limits react within seconds).
            var lastFillMs = 0L
            var pendingFillProxy = 0L
            val pendingFillExact = HashMap<Int, Long>()
            var lastOsPoll = 0L
            val exactSincePoll = HashMap<Int, Long>()

            fun flushLedger(at: Long) {
                if (pendingUp > 0L || pendingDown > 0L) UsageStore.addTraffic(at, pendingUp, pendingDown)
                if (pendingSeconds > 0L) UsageStore.addConnectedSeconds(at, pendingSeconds)
                val proxy = pendingProxyUp + pendingProxyDown
                if (proxy > 0L) {
                    HybridUsageTracker.addLocalDelta(proxy)
                    UsageStore.addServerTraffic(serverGuid, proxy)
                    UsageStore.addServerDay(at, serverGuid, pendingProxyUp, pendingProxyDown)
                }
                pendingUp = 0L; pendingDown = 0L; pendingSeconds = 0L
                pendingProxyUp = 0L; pendingProxyDown = 0L
                lastLedgerFlush = at
            }

            try {
            while (isActive) {
                // Counters are cumulative, so a slower cadence with the screen off loses no bytes;
                // it only cuts wakeups (nobody sees the 1 Hz numbers then).
                delay(if (pm?.isInteractive == false) SCREEN_OFF_TICK_MS else TICK_MS)
                val now = System.currentTimeMillis()
                val dt = (now - lastTick).coerceAtLeast(1L)
                lastTick = now
                try {
                    val stats = CoreServiceManager.queryAllOutboundTrafficStats()
                    var pUp = 0L; var pDown = 0L; var dUp = 0L; var dDown = 0L
                    val byTag = HashMap<String, Long>()
                    val byUid = HashMap<Int, Long>()
                    // Total through VPN = every byte the core moved on the tunnel (proxy + direct),
                    // independent of per-app gauges. Blackhole (`block`) is excluded: those packets
                    // never leave the device as VPN payload (same ledger as early UsageSampler).
                    for (s in stats) {
                        if (s.tag == AppConfig.TAG_BLOCKED) continue
                        val isUp = s.direction == AppConfig.UPLINK
                        val isDown = s.direction == AppConfig.DOWNLINK
                        if (!isUp && !isDown) continue
                        if (s.tag == AppConfig.TAG_DIRECT) {
                            if (isUp) dUp += s.value else dDown += s.value
                        } else {
                            if (isUp) pUp += s.value else pDown += s.value
                            if (s.tag.startsWith(UsageRule.COUNT_TAG_PREFIX)) {
                                byTag[s.tag] = (byTag[s.tag] ?: 0L) + s.value
                            }
                            UidTunnelMeter.parseUid(s.tag)?.let { uid ->
                                byUid[uid] = (byUid[uid] ?: 0L) + s.value
                            }
                        }
                    }
                    // APP lim-* traffic is also that package's tunnel use (rule matched first).
                    for (rule in UsageRulesRepository.rules()) {
                        if (rule.kind != RuleKind.APP || rule.packageName.isBlank()) continue
                        val delta = byTag[rule.outboundTag] ?: 0L
                        if (delta <= 0L) continue
                        val uid = runCatching {
                            app.packageManager.getPackageUid(rule.packageName, 0)
                        }.getOrNull() ?: continue
                        byUid[uid] = (byUid[uid] ?: 0L) + delta
                    }

                    val t = totals
                    totals = Totals(t.proxyUp + pUp, t.proxyDown + pDown, t.directUp + dUp, t.directDown + dDown)
                    val up = pUp + dUp
                    val down = pDown + dDown
                    sessionUp += up
                    sessionDown += down
                    proxySinceAppSample += pUp + pDown

                    pendingUp += up
                    pendingDown += down
                    pendingProxyUp += pUp
                    pendingProxyDown += pDown
                    secondsCarry += dt
                    if (secondsCarry >= 1000L) {
                        pendingSeconds += secondsCarry / 1000L
                        secondsCarry %= 1000L
                    }
                    // Screen-off sampling is slow, so the flush cadence follows it.
                    val flushEvery = if (pm?.isInteractive == false) 30_000L else 5_000L
                    if (now - lastLedgerFlush >= flushEvery || pendingSeconds >= 60L) flushLedger(now)

                    UsageStore.publishLive(
                        LiveUsage(
                            running = true,
                            upBps = up * 1000L / dt,
                            downBps = down * 1000L / dt,
                            sessionStartMs = startedAt,
                            sessionUp = sessionUp,
                            sessionDown = sessionDown,
                            updatedAt = now,
                        ),
                    )

                    // Idle auto-stop: the screen has been off and no real traffic has moved for
                    // the whole (configurable) window. A stream or download keeps it alive.
                    if (now - idlePrefsRead >= 60_000L) {
                        idlePrefsRead = now
                        idleEnabled = IdleAutoStop.isEnabled()
                        idleMinutes = IdleAutoStop.timeoutMinutes()
                    }
                    if (pm?.isInteractive == false) {
                        if (screenOffSince == 0L) screenOffSince = now
                        idleWindow.add(now, up + down)
                        if (idleWindow.isActive()) lastActivity = now
                    } else {
                        screenOffSince = 0L
                        lastActivity = now
                    }
                    if (IdleAutoStop.shouldStop(idleEnabled, now, screenOffSince, lastActivity, idleMinutes)) {
                        LogUtil.i(
                            AppConfig.TAG,
                            "UsageSampler: idle ${idleMinutes}m with the screen off — stopping the VPN",
                        )
                        UsageNotifier.idleStopped(app)
                        com.v2ray.ang.core.LauncherManager.stopService(app)
                        return@launch
                    }

                    // APP/CATEGORY quotas (universal for every package):
                    // 1) Exact datapath (appuid-* / lim-*) when ProcessFinder matched
                    // 2) OS/VPN NetworkStats growth — still moves when traffic is on proxy or block
                    //    (catch-all/blackhole would otherwise freeze the gauge)
                    // Apps-list fill stays out of LimitEvaluator (guessed chunks overshoot small caps).
                    val tickProxy = pUp + pDown
                    val blockedUids = runCatching {
                        UsageLimitEngine.blockedUids(app, now)
                    }.getOrDefault(emptySet())
                    val exact = runCatching {
                        VpnAppUsageTracker.recordCoreUidBytes(now, byUid)
                    }.getOrDefault(emptyMap())
                    if (tickProxy > 0L || exact.isNotEmpty()) {
                        pendingFillProxy += tickProxy
                        for ((uid, bytes) in exact) {
                            pendingFillExact[uid] = (pendingFillExact[uid] ?: 0L) + bytes
                            exactSincePoll[uid] = (exactSincePoll[uid] ?: 0L) + bytes
                        }
                    }
                    if (now - lastFillMs >= 30_000L) {
                        lastFillMs = now
                        val fillProxy = pendingFillProxy
                        val fillExact = HashMap(pendingFillExact)
                        pendingFillProxy = 0L
                        pendingFillExact.clear()
                        runCatching {
                            VpnAppUsageTracker.fillUnattributed(now, fillProxy, fillExact, blockedUids)
                        }
                    }

                    val hasAppLimits = UsageRulesRepository.rules().any { it.enabled && it.matchesApps }
                    var appUidByTag = emptyMap<String, Long>()
                    if (hasAppLimits && now - lastOsPoll >= 15_000L) {
                        lastOsPoll = now
                        // OS poll advances last-snapshot; skip duplicate Apps-list write (exact already
                        // recorded datapath bytes; OS bytes for limited UIDs go only into quotas).
                        val os = runCatching {
                            VpnAppUsageTracker.pollOsGrowth(app, now, recordToStore = false)
                        }.getOrDefault(emptyMap())
                        val growth = VpnAppUsageTracker.mergeMaxGrowth(exactSincePoll, os)
                        exactSincePoll.clear()
                        if (growth.isNotEmpty()) {
                            appUidByTag = UsageLimitEngine.appUidDeltasForRules(app, growth)
                        }
                        // Persist OS-only bytes that exact missed (proxy/block paths) into Apps list.
                        if (os.isNotEmpty()) {
                            val extra = HashMap<Int, Long>()
                            for ((uid, bytes) in os) {
                                val e = exact[uid] ?: 0L
                                if (bytes > e) extra[uid] = bytes - e
                            }
                            if (extra.isNotEmpty()) {
                                runCatching { VpnAppUsageTracker.recordCoreUidBytes(now, extra) }
                            }
                        }
                    }
                    if (now - lastAppSample >= VpnAppUsageTracker.SAMPLE_EVERY_MS) {
                        lastAppSample = now
                        proxySinceAppSample = 0L
                        // Snapshot already advanced by pollOsGrowth; only refresh if unused.
                        if (!hasAppLimits) {
                            runCatching { VpnAppUsageTracker.sample(app, now) }
                        }
                    }

                    var reload = false
                    // APP/CATEGORY over-quota: recreate TUN so keep-alives die. DOMAIN-only can
                    // soft-reload. Never full VPN restart here (underlying-network leak window).
                    var killSockets = false
                    var exceededApp = false
                    for ((rule, event) in UsageLimitEngine.account(byTag, now, appUidByTag)) {
                        when (event) {
                            LimitEvent.Exceeded -> {
                                LogUtil.w(AppConfig.TAG, "UsageSampler: limit exceeded ${rule.label}")
                                UsageNotifier.limitExceeded(app, rule)
                                reload = true
                                if (rule.matchesApps) exceededApp = true
                            }
                            LimitEvent.Warned -> UsageNotifier.limitWarning(app, rule)
                            LimitEvent.Released -> reload = true
                            LimitEvent.None -> Unit
                        }
                    }
                    // Datapath still counting a blocked UID ⇒ lim/appuid rules won over block.
                    // Re-enforce with TUN recreate (throttled so Total metering keeps ticking).
                    val stillFlowing = !reload && blockedUids.isNotEmpty() &&
                        byUid.keys.any { it in blockedUids } &&
                        now - lastSocketKillMs >= SOCKET_KILL_MIN_INTERVAL_MS
                    if (stillFlowing) {
                        LogUtil.w(AppConfig.TAG, "UsageSampler: blocked UID still transferring — kill TUN")
                        reload = true
                    }
                    killSockets = PolicyEnforcement.needsSocketKill(
                        matchesApps = exceededApp,
                        stillFlowingBlocked = stillFlowing,
                    )
                    if (reload) {
                        if (killSockets) lastSocketKillMs = now
                        // Sync so this tick does not finish while lim-* is still live.
                        CoreServiceManager.reloadForPolicyChangeSync(killSockets = killSockets)
                    }

                    tickCount++
                    if (tickCount % 5 == 0 && appUidByTag.isNotEmpty()) {
                        LogUtil.i(
                            AppConfig.TAG,
                            "UsageSampler: APP quota deltas $appUidByTag exact=${exact.size} osTick=1",
                        )
                    }
                    if (tickCount % 30 == 0) {
                        logStalledDomainLimits(byTag, pUp + pDown)
                    }
                    if (tickCount % 5 == 0 && !globalNotified) {
                        globalNotified = checkGlobalLimit(app, now)
                    }
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "UsageSampler: tick failed", e)
                }
            }
            } finally {
                // Flush whatever the last partial interval held (stop, crash-free cancel, idle stop).
                runCatching { flushLedger(System.currentTimeMillis()) }
            }
        }
    }

    @Synchronized
    fun stop() {
        val running = job?.isActive == true
        job?.cancel()
        job = null
        if (!running) return
        appContext?.let { ctx -> scope.launch { runCatching { VpnAppUsageTracker.end(ctx) } } }
        val live = UsageStore.lastLive()
        val end = System.currentTimeMillis()
        if (live.sessionStartMs > 0L) {
            val server = MmkvManager.getSelectServer()?.let { MmkvManager.decodeServerConfig(it)?.remarks }.orEmpty()
            UsageStore.appendSession(SessionRecord(live.sessionStartMs, end, live.sessionUp, live.sessionDown, server))
        }
        UsageStore.publishLive(LiveUsage(running = false, updatedAt = end))
    }

    /** A previous daemon died without [stop]; keep its session instead of losing it. */
    private fun finalizeStaleSession() {
        val last = UsageStore.lastLive()
        if (last.running && last.sessionStartMs > 0L && last.updatedAt > last.sessionStartMs) {
            UsageStore.appendSession(
                SessionRecord(last.sessionStartMs, last.updatedAt, last.sessionUp, last.sessionDown),
            )
        }
        UsageStore.publishLive(LiveUsage(running = false, updatedAt = System.currentTimeMillis()))
    }

    /**
     * Domain/app limits only move when traffic hits their `lim-*` outbound. If the tunnel is
     * busy but a rule stays at zero, the matcher (domains/sniff/UID) is wrong — log once a while.
     */
    private fun logStalledDomainLimits(byTag: Map<String, Long>, proxyBytes: Long) {
        if (proxyBytes <= 0L) return
        for (rule in UsageRulesRepository.rules()) {
            if (!rule.enabled || rule.alwaysBlock) continue
            val delta = byTag[rule.outboundTag] ?: 0L
            if (delta > 0L) continue
            if (UsageLimitEngine.usedNow(rule) > 0L) continue
            LogUtil.w(
                AppConfig.TAG,
                "UsageLimit: rule ${rule.label} (${rule.kind}) still 0 while proxy active — check sniff/domains/UID",
            )
        }
    }

    /** @return true once the global limit has been enforced for this window. */
    private fun checkGlobalLimit(context: Context, now: Long): Boolean {
        val g = UsageRulesRepository.global()
        if (!g.enabled || g.limitBytes <= 0L) return false
        val pk = UsagePeriods.periodKey(g.period, now)
        val storedPk = UsageStore.getString("g:pk")
        if (storedPk != pk) {
            UsageStore.putString("g:pk", pk)
            UsageStore.putLong("g:bonus", 0L)
        }
        val used = UsageStore.totalSince(UsagePeriods.periodStart(g.period, now), now)
        val cap = g.limitBytes + UsageStore.getLong("g:bonus", 0L)
        if (used < cap) return false
        UsageNotifier.globalExceeded(context, g)
        com.v2ray.ang.core.LauncherManager.stopService(context)
        return true
    }
}
