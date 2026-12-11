package io.github.lengsukq.opaldesk

import android.app.Activity
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.MediaRouter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Display
import kotlin.math.roundToInt
import io.github.lengsukq.opaldesk.adb.AdbProcessRunner
import io.github.lengsukq.opaldesk.cast.OpalPeerDiscovery
import io.github.lengsukq.opaldesk.cast.PeerFloatingAppService
import io.github.lengsukq.opaldesk.cast.WifiLowLatencyLock
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.external.ExternalAutoLaunchState
import io.github.lengsukq.opaldesk.external.ExternalDisplayPolicy
import io.github.lengsukq.opaldesk.external.ExternalDisplayTransport
import io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge
import io.github.lengsukq.opaldesk.external.ResolutionOutputChannel
import io.github.lengsukq.opaldesk.external.SlotResolutionEvalInput
import io.github.lengsukq.opaldesk.external.SlotResolutionPolicy
import io.github.lengsukq.opaldesk.external.WirelessDisplayHelper
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.PendingPairingRequest
import io.github.lengsukq.opaldesk.service.BridgeServiceLifecyclePolicy
import io.github.lengsukq.opaldesk.service.DisplayLaunchHelper
import io.github.lengsukq.opaldesk.web.WebActivationService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Lightweight foreground session service and automatic USB-C / HDMI external physical monitor watcher.
 *
 * Requires ZERO overlay (`SYSTEM_ALERT_WINDOW`) or Accessibility permissions: when a physical
 * external display is connected, automatically projects [ExternalDesktopActivity] onto that display.
 */
class BridgeService : Service() {
    companion object {
        private const val TAG = "OpalBridgeService"
        private const val CHANNEL_ID = "opaldesk_compositor_session"
        private const val NOTIF_ID = 3910
        private const val PAIRING_CHANNEL_ID = "opaldesk_pairing_requests"
        private const val PAIRING_NOTIF_ID = 3915

        fun updatePairingNotification(ctx: Context?, pending: PendingPairingRequest?) {
            val appCtx = ctx?.applicationContext ?: return
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            // Reverse approvals require the physical QR scan in the app.
            if (pending == null || pending.requiresQrProof) {
                nm.cancel(PAIRING_NOTIF_ID)
                return
            }
            val ch = NotificationChannel(
                PAIRING_CHANNEL_ID,
                "无线投屏连接确认",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "当局域网内其他设备请求连接投屏时立即弹出确认横幅"
                enableVibration(true)
            }
            nm.createNotificationChannel(ch)

            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val openPi = PendingIntent.getActivity(
                appCtx,
                3916,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            fun buildAction(code: Int, decision: Int, label: String): Notification.Action {
                val i = Intent(appCtx, PairingActionReceiver::class.java).apply {
                    action = PairingActionReceiver.ACTION_PAIRING_DECISION
                    putExtra(PairingActionReceiver.EXTRA_REQUEST_ID, pending.requestId)
                    putExtra(PairingActionReceiver.EXTRA_DECISION, decision)
                }
                val pi = PendingIntent.getBroadcast(
                    appCtx,
                    code,
                    i,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                return Notification.Action.Builder(null, label, pi).build()
            }

            val remainingMs = (pending.expiresAtMs - System.currentTimeMillis()).coerceIn(5_000L, 65_000L)
            val peerDesc = if (pending.peerIp.isNotBlank()) "${pending.clientName} (${pending.peerIp})" else pending.clientName
            val notif = Notification.Builder(appCtx, PAIRING_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_opaldesk)
                .setContentTitle("收到投屏连接请求")
                .setContentText("$peerDesc 请求连接本机，是否允许？")
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setContentIntent(openPi)
                .setAutoCancel(false)
                .setTimeoutAfter(remainingMs)
                .addAction(buildAction(3921, BridgeProtocol.PairingDecision.APPROVE_PERMANENT, "永久允许"))
                .addAction(buildAction(3922, BridgeProtocol.PairingDecision.APPROVE_ONCE, "仅本次允许"))
                .addAction(buildAction(3923, BridgeProtocol.PairingDecision.REJECT, "拒绝"))
                .build()
            try {
                nm.notify(PAIRING_NOTIF_ID, notif)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to post pairing notification: ${t.message}")
            }
        }

        internal fun failPhysicalLaunch(displayId: Int, token: Long, reservation: PhysicalLaunchGrant? = null) {
            reservation?.let(DesktopSessionCoordinator::cancelPhysicalLaunch)
            if (ExternalAutoLaunchState.tracker.failLaunch(displayId, token)) {
                DesktopSessionCoordinator.abortPhysicalLaunch(token)
                OpalLogStore.w("OpalExtDesktop", "Physical launch failed displayId=$displayId token=$token")
                BridgeClient.mainHandler.postDelayed({ requestExternalAutoScan() }, 750L)
            }
        }

        internal fun withPhysicalLaunchReservation(displayId: Int, token: Long, launch: (PhysicalLaunchGrant) -> Unit) {
            DesktopSessionCoordinator.reservePhysicalLaunchAsync(displayId) { reservation ->
                if (reservation == null) {
                    failPhysicalLaunch(displayId, token)
                    return@reservePhysicalLaunchAsync
                }
                if (!ExternalAutoLaunchState.tracker.isPending(displayId, token)) {
                    DesktopSessionCoordinator.cancelPhysicalLaunch(reservation)
                    return@reservePhysicalLaunchAsync
                }
                BridgeClient.mainHandler.postDelayed({
                    if (ExternalAutoLaunchState.tracker.isPending(displayId, token)) failPhysicalLaunch(displayId, token, reservation)
                    else DesktopSessionCoordinator.cancelPhysicalLaunch(reservation)
                }, 13_000L)
                launch(reservation)
            }
        }

        internal fun requestExternalAutoScan() {
            val svc = activeInstance ?: return
            svc.handler.post { svc.scheduleDebouncedExternalDisplayAutoScan() }
        }

        @Volatile
        var sUserStopping: Boolean = false

        @Volatile
        private var activeInstance: BridgeService? = null
        private val foregroundStartGate = BridgeServiceLifecyclePolicy.StartGate()

        private val _externalDisplayFlow = MutableStateFlow<ExternalDisplayInfo?>(null)
        val externalDisplayFlow: StateFlow<ExternalDisplayInfo?> = _externalDisplayFlow.asStateFlow()

        private val _detectedExternalDisplaysFlow = MutableStateFlow<List<ExternalDisplayInfo>>(emptyList())
        val detectedExternalDisplaysFlow: StateFlow<List<ExternalDisplayInfo>> =
            _detectedExternalDisplaysFlow.asStateFlow()

        fun requestExternalDisplayRescan(delayMs: Long = 0L) {
            val svc = activeInstance ?: return
            if (delayMs > 0L) {
                svc.handler.postDelayed({ svc.scanExternalDisplays(autoLaunchNew = false) }, delayMs)
            } else {
                svc.handler.post { svc.scanExternalDisplays(autoLaunchNew = false) }
            }
        }

        /**
         * Launches [ExternalDesktopActivity] onto [displayId] using the optimal hosting mode:
         * wireless Miracast / Wi-Fi Displays (or user-selected Presentation mode) open on
         * Display 0 and project a native [android.app.Presentation] onto the TV/monitor,
         * while wired USB-C / HDMI monitors default to Direct Extended launch with automatic
         * Presentation fallback.
         */
        fun markExternalDisplayUserDismissed(displayId: Int) {
            ExternalAutoLaunchState.tracker.markUserDismissed(displayId)
            OpalLogStore.i(
                "OpalExtDesktop",
                "User dismissed external desktop on displayId=$displayId (auto-relaunch suppressed until display removed or manual launch)",
            )
        }

        fun projectToDisplay(
            ctx: Context,
            displayId: Int,
            transport: ExternalDisplayTransport = ExternalDisplayTransport.WIRED,
            forcePresentation: Boolean = false,
            isPresentationCapable: Boolean = true,
            userInitiated: Boolean = true,
        ) {
            if (!DesktopSessionCoordinator.canProjectPhysical(transport == ExternalDisplayTransport.WIRELESS_TV, displayId)) {
                OpalLogStore.i("OpalExtDesktop", "Projection blocked by active desktop session")
                if (userInitiated) android.widget.Toast.makeText(ctx, R.string.toast_desktop_session_busy, android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            val dm = activeInstance?.displayManager ?: ctx.getSystemService(DisplayManager::class.java)
            if (displayId <= Display.DEFAULT_DISPLAY ||
                runCatching { dm?.getDisplay(displayId)?.isValid != true }.getOrDefault(true)
            ) {
                OpalLogStore.w("OpalExtDesktop", "Ignoring stale external displayId=$displayId")
                return
            }
            val activeSession = ExternalTrackpadBridge.sessionFlow.value
            if (activeSession.isPhysicalActive && activeSession.displayId == displayId) {
                OpalLogStore.i(
                    "OpalExtDesktop",
                    "Skipped auto-projection for displayId=$displayId (already active in ${activeSession.mode})",
                )
                return
            }
            val launchToken = ExternalAutoLaunchState.tracker.beginLaunch(displayId, userInitiated)
            if (launchToken < 0L) {
                OpalLogStore.i(
                    "OpalExtDesktop",
                    "Suppressed auto-projection for user-dismissed displayId=$displayId",
                )
                return
            }
            val isWireless = transport == ExternalDisplayTransport.WIRELESS_TV
            val displayFlags = activeInstance?.displayManager?.let { dm ->
                runCatching { dm.getDisplay(displayId)?.flags }.getOrNull()
            } ?: if (isPresentationCapable) ExternalDisplayPolicy.FLAG_PRESENTATION else 0
            val preferPresentation = isPresentationCapable && (
                forcePresentation || ExternalAutoLaunchState.stabilityTracker.shouldPreferPresentation(
                    transport = transport,
                    projectionModePref = if (transport == ExternalDisplayTransport.WIRED &&
                        AppPrefs.isWiredStabilityCompatibilityEnabled(ctx)
                    ) AppPrefs.PROJECTION_MODE_PRESENTATION else AppPrefs.getExternalProjectionMode(ctx),
                    isPresentationCapable = isPresentationCapable,
                    displayFlags = displayFlags,
                )
            )
            val intent = Intent(ctx, ExternalDesktopActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                )
                putExtra(ExternalDesktopActivity.EXTRA_TARGET_DISPLAY_ID, displayId)
                putExtra(ExternalDesktopActivity.EXTRA_PREFER_PRESENTATION, preferPresentation)
                putExtra(ExternalDesktopActivity.EXTRA_IS_WIRELESS_DISPLAY, isWireless)
            }
            withPhysicalLaunchReservation(displayId, launchToken) { reservation ->
                intent.putExtra(ExternalDesktopActivity.EXTRA_PHYSICAL_RESERVATION, reservation.generation.toString())
                intent.putExtra(ExternalDesktopActivity.EXTRA_PHYSICAL_LAUNCH_TOKEN, launchToken.toString())
                if (preferPresentation) {
                    if (!DisplayLaunchHelper.launchOnDisplay0(ctx, intent)) failPhysicalLaunch(displayId, launchToken, reservation)
                    return@withPhysicalLaunchReservation
                }
                // Prefer the shell Direct Extended launch; the same reservation covers Presentation fallback.
                val appCtx = ctx.applicationContext
                BridgeClient.launchExternalDesktopOnDisplayAsync(displayId, isWireless, reservation, launchToken) { ok ->
                    if (!ok) {
                        if (!ExternalAutoLaunchState.tracker.isPending(displayId, launchToken)) {
                            OpalLogStore.i(
                                "OpalExtDesktop",
                                "Cancelled fallback launch for user-dismissed displayId=$displayId",
                            )
                            DesktopSessionCoordinator.cancelPhysicalLaunch(reservation)
                            return@launchExternalDesktopOnDisplayAsync
                        }
                        if (runCatching { dm?.getDisplay(displayId)?.isValid != true }.getOrDefault(true)) {
                            failPhysicalLaunch(displayId, launchToken, reservation)
                            return@launchExternalDesktopOnDisplayAsync
                        }
                        intent.putExtra(ExternalDesktopActivity.EXTRA_SHELL_LAUNCHED, true)
                        val fallbackToDisplay0 =
                            ExternalDisplayPolicy.shouldFallbackToDisplay0AfterShellFailure(isPresentationCapable)
                        OpalLogStore.w(
                            "OpalExtDesktop",
                            "Shell direct launch failed for displayId=$displayId " +
                                "(presCapable=$isPresentationCapable) -> falling back to " +
                                if (fallbackToDisplay0) "Display 0 Presentation host" else "client display launch",
                        )
                        val started = if (fallbackToDisplay0) {
                            intent.putExtra(ExternalDesktopActivity.EXTRA_PREFER_PRESENTATION, true)
                            DisplayLaunchHelper.launchOnDisplay0(appCtx, intent)
                        } else {
                            DisplayLaunchHelper.launchOnDisplay(appCtx, intent, displayId)
                        }
                        if (!started) failPhysicalLaunch(displayId, launchToken, reservation)
                    }
                }
            }
        }

        fun ensureStarted(ctx: Context?, requireForegroundProcess: Boolean = false) {
            val appCtx = ctx?.applicationContext ?: return
            val running = activeInstance
            val alreadyFg = running?.foregroundPromoted == true
            if (BridgeServiceLifecyclePolicy.shouldRefreshRunningServiceOnly(sUserStopping, alreadyFg)) {
                running?.refreshActiveSessionFromHost()
                return
            }
            val importance = currentProcessImportance()
            if (!BridgeServiceLifecyclePolicy.shouldStartForegroundService(
                    userStopping = sUserStopping,
                    alreadyForegroundActive = alreadyFg,
                    requireForegroundProcess = requireForegroundProcess,
                    processImportance = importance,
                )
            ) {
                Log.d(TAG, "Skipping startForegroundService (requireFg=$requireForegroundProcess, importance=$importance)")
                return
            }
            if (!foregroundStartGate.tryBegin(android.os.SystemClock.uptimeMillis())) return
            try {
                val intent = Intent(appCtx, BridgeService::class.java)
                val liveActivity = ctx is Activity && !ctx.isFinishing && !ctx.isDestroyed
                if (BridgeServiceLifecyclePolicy.useVisibleActivityStart(Build.VERSION.SDK_INT, liveActivity, importance)) {
                    // A foreground Activity may start a normal service; onCreate
                    // promotes it before any display discovery or IPC.
                    appCtx.startService(intent)
                } else {
                    appCtx.startForegroundService(intent)
                }
            } catch (t: Throwable) {
                foregroundStartGate.finish()
                Log.d(TAG, "startForegroundService deferred: ${t.message}")
            }
        }

        private fun currentProcessImportance(): Int = try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance
        } catch (_: Throwable) {
            BridgeServiceLifecyclePolicy.IMPORTANCE_GONE
        }

        fun prepareUninstall(ctx: Context, keepConfig: Boolean, onResult: (Boolean) -> Unit) {
            val appCtx = ctx.applicationContext
            sUserStopping = true
            stopAuxiliaryServicesAndDiscovery(appCtx)
            io.github.lengsukq.opaldesk.cast.PeerCastViewerActivity.stopAll()
            ExternalTrackpadBridge.requestClosePhoneTrackpad()
            ExternalTrackpadBridge.getDirectSink()?.closeExternalDesktop()
            Thread({
                val cleaned = runCatching { BridgeClient.prepareUninstallSync(keepConfig) }.getOrDefault(false)
                runCatching { appCtx.stopService(Intent(appCtx, BridgeService::class.java)) }
                Handler(Looper.getMainLooper()).post { onResult(cleaned) }
            }, "OpalPrepareUninstall").start()
        }

        fun stopAllAndExit(ctx: Context) {
            val appCtx = ctx.applicationContext
            sUserStopping = true
            OpalLogStore.i("Service", "Stopping daemon and helper background services")
            stopAuxiliaryServicesAndDiscovery(appCtx)
            BridgeClient.shutdownDaemonAsync(closeWindows = true, removeTasks = false)
            runCatching { appCtx.stopService(Intent(appCtx, BridgeService::class.java)) }
        }

        /**
         * Performs an ordered full teardown: stops the daemon engine first and waits for it to exit,
         * then stops foreground/auxiliary services, local ADB server, all Activity tasks, and finally
         * terminates the app process itself.
         */
        fun completeExitApp(activity: Activity) {
            val appCtx = activity.applicationContext
            sUserStopping = true
            OpalLogStore.i("Service", "Complete exit requested by user: stopping daemon engine first")
            stopAuxiliaryServicesAndDiscovery(appCtx)
            ExternalTrackpadBridge.requestClosePhoneTrackpad()
            ExternalTrackpadBridge.getDirectSink()?.closeExternalDesktop()

            val finished = AtomicBoolean(false)
            val mainHandler = Handler(Looper.getMainLooper())
            val finishAndTerminate = Runnable {
                if (!finished.compareAndSet(false, true)) return@Runnable
                runCatching { appCtx.stopService(Intent(appCtx, BridgeService::class.java)) }
                runCatching {
                    val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    am?.appTasks?.forEach { task -> runCatching { task.finishAndRemoveTask() } }
                }
                runCatching { activity.finishAffinity() }
                runCatching { activity.finishAndRemoveTask() }
                mainHandler.postDelayed({
                    Process.killProcess(Process.myPid())
                    exitProcess(0)
                }, 120L)
            }

            // Hard safety watchdog so UI exit never stalls if IPC or local ADB hangs,
            // while giving the daemon enough time to finish closing VirtualDisplays and exit first.
            mainHandler.postDelayed(finishAndTerminate, 3500L)
            Thread({
                runCatching {
                    BridgeClient.shutdownDaemonSync(
                        closeWindows = true,
                        removeTasks = false,
                        waitForExitMs = 2000L,
                    )
                }
                runCatching { appCtx.stopService(Intent(appCtx, BridgeService::class.java)) }
                runCatching {
                    if (AdbProcessRunner.getPrivateAdbSocketFile(appCtx).exists()) {
                        AdbProcessRunner.stopLocalAdbServerSync(appCtx)
                    }
                }
                OpalLogStore.flushBlocking(220L)
                mainHandler.post(finishAndTerminate)
            }, "OpalCompleteExit").start()
        }

        private fun stopAuxiliaryServicesAndDiscovery(appCtx: Context) {
            runCatching { WebActivationService.stop(appCtx) }
            runCatching { PeerFloatingAppService.stop(appCtx) }
            runCatching { OpalPeerDiscovery.stopAdvertise() }
            runCatching { OpalPeerDiscovery.stopBrowsing() }
            runCatching { io.github.lengsukq.opaldesk.cast.BleNearbyService.stop() }
            runCatching { io.github.lengsukq.opaldesk.notifications.OpalCallControlBridge.stop(appCtx) }
            runCatching { AdbBootstrap.stopDiscovery() }
            runCatching { AdbBootstrap.cancelPairingNotification(appCtx) }
            runCatching { updatePairingNotification(appCtx, null) }
        }
    }

    data class ExternalDisplayMode(
        val width: Int,
        val height: Int,
        val refreshRateHz: Int,
        val isNativePhysical: Boolean = false,
        val isAnisotropySynthetic: Boolean = false,
    )

    data class ExternalDisplayInfo(
        val displayId: Int,
        val name: String,
        val width: Int,
        val height: Int,
        val refreshRateHz: Int,
        val supportedModes: List<ExternalDisplayMode> = emptyList(),
        val transport: ExternalDisplayTransport = ExternalDisplayTransport.WIRED,
        val isPresentationCapable: Boolean = true,
        val nativeWidth: Int = width,
        val nativeHeight: Int = height,
        val hasAnisotropyDistortion: Boolean = false,
        val logicalMirrorCollapsed: Boolean = false,
    ) {
        val isWirelessDisplay: Boolean
            get() = transport == ExternalDisplayTransport.WIRELESS_TV

        val isCustomSizeOverride: Boolean
            get() = ExternalDisplayPolicy.isCustomForcedOverride(width, height, nativeWidth, nativeHeight)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var senderWifiLowLatencyLock: WifiLowLatencyLock? = null
    private var displayManager: DisplayManager? = null
    private var mediaRouter: MediaRouter? = null
    private var mediaRouterRegistered = false
    private var screenWakeReceiverRegistered = false
    private var pendingWiredAddScanRunnable: Runnable? = null
    private var wiredScanBurstStartMs: Long = -1L

    private fun scheduleDebouncedExternalDisplayAutoScan() {
        if (sUserStopping || activeInstance !== this) return
        val now = android.os.SystemClock.uptimeMillis()
        if (pendingWiredAddScanRunnable == null) wiredScanBurstStartMs = now
        pendingWiredAddScanRunnable?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            pendingWiredAddScanRunnable = null
            wiredScanBurstStartMs = -1L
            if (!sUserStopping && activeInstance === this) {
                scanExternalDisplays(autoLaunchNew = true)
            }
        }
        pendingWiredAddScanRunnable = task
        handler.postDelayed(
            task,
            minOf(
                io.github.lengsukq.opaldesk.external.ExternalDisplayStabilityTracker.WIRED_DISPLAY_SETTLE_DEBOUNCE_MS,
                (1500L - (now - wiredScanBurstStartMs)).coerceAtLeast(0L),
            ),
        )
    }

    @Volatile
    private var foregroundPromoted = false
    private var sessionInitialized = false

    internal fun refreshActiveSessionFromHost() {
        handler.post {
            if (sUserStopping || activeInstance !== this) return@post
            io.github.lengsukq.opaldesk.notifications.OpalCallControlBridge.syncEnabledState(this)
            io.github.lengsukq.opaldesk.cast.BleNearbyService.syncEnabledState(this)
            scanExternalDisplays(autoLaunchNew = false)
            if (pendingWiredAddScanRunnable != null) scheduleDebouncedExternalDisplayAutoScan()
        }
    }

    @Suppress("DEPRECATION")
    private val mediaRouterCallback = object : MediaRouter.SimpleCallback() {
        override fun onRoutePresentationDisplayChanged(router: MediaRouter?, info: MediaRouter.RouteInfo?) {
            handler.post { scheduleDebouncedExternalDisplayAutoScan() }
        }

        override fun onRouteSelected(router: MediaRouter?, type: Int, info: MediaRouter.RouteInfo?) {
            if ((type and MediaRouter.ROUTE_TYPE_LIVE_VIDEO) != 0) {
                handler.post { scheduleDebouncedExternalDisplayAutoScan() }
            }
        }

        override fun onRouteUnselected(router: MediaRouter?, type: Int, info: MediaRouter.RouteInfo?) {
            if ((type and MediaRouter.ROUTE_TYPE_LIVE_VIDEO) != 0) {
                handler.post { scanExternalDisplays(autoLaunchNew = false) }
            }
        }
    }

    private val screenWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                if (BridgeClient.statusFlow.value.hostScreenOff) {
                    BridgeClient.setHostScreenPowerAsync(true)
                }
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            val name = runCatching { displayManager?.getDisplay(displayId)?.name }.getOrNull()
            if (ExternalDisplayPolicy.isInternalOpalDisplayName(name)) return
            scheduleDebouncedExternalDisplayAutoScan()
        }
        override fun onDisplayRemoved(displayId: Int) {
            ExternalAutoLaunchState.tracker.onDisplayRemoved(displayId)
            if (ExternalAutoLaunchState.stabilityTracker.onExternalDisplayRemoved(displayId)) {
                OpalLogStore.w(
                    "OpalExtDesktop",
                    "Detected premature external display teardown on displayId=$displayId -> latching standard Presentation mode",
                )
            }
            scanExternalDisplays(autoLaunchNew = false)
        }
        override fun onDisplayChanged(displayId: Int) {
            val name = runCatching { displayManager?.getDisplay(displayId)?.name }.getOrNull()
            if (ExternalDisplayPolicy.isInternalOpalDisplayName(name)) return
            scanExternalDisplays(autoLaunchNew = false)
            if (displayId > Display.DEFAULT_DISPLAY && pendingWiredAddScanRunnable != null) {
                scheduleDebouncedExternalDisplayAutoScan()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        foregroundPromoted = startSessionForeground()
        if (foregroundPromoted) foregroundStartGate.finish()
        // Allow onStartCommand one immediate promotion retry before stopping.
        // Keep registration idempotent even if onCreate promotion was denied.
    }

    private fun initializeSessionOnce() {
        if (sessionInitialized || !foregroundPromoted || sUserStopping || activeInstance !== this) return
        sessionInitialized = true
        displayManager = (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.also { dm ->
            dm.registerDisplayListener(displayListener, handler)
        }
        @Suppress("DEPRECATION")
        runCatching {
            val mr = getSystemService(Context.MEDIA_ROUTER_SERVICE) as? MediaRouter
            if (mr != null) {
                mr.addCallback(
                    MediaRouter.ROUTE_TYPE_LIVE_VIDEO,
                    mediaRouterCallback,
                )
                mediaRouter = mr
                mediaRouterRegistered = true
            }
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenWakeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenWakeReceiver, filter)
            }
            screenWakeReceiverRegistered = true
        }
        senderWifiLowLatencyLock = WifiLowLatencyLock(this, "OpalDesk:WifiCastTx")
        AppPrefs.hydrateFlows(this)
        io.github.lengsukq.opaldesk.cast.UsbAdbSenderController.start(this)
        io.github.lengsukq.opaldesk.ddns.DdnsManager.start(this, serviceScope)
        serviceScope.launch {
            var castWasActive = false
            BridgeClient.remoteStatusFlow.collect { remote ->
                val castActive = remote.connected || remote.moonlightActive
                if (castWasActive && !castActive) scheduleDebouncedExternalDisplayAutoScan()
                castWasActive = castActive
                val needLowLatency = remote.connected && BridgeProtocol.RemoteSink.isWireless(remote.sinkType)
                if (needLowLatency) {
                    senderWifiLowLatencyLock?.acquire()
                } else {
                    senderWifiLowLatencyLock?.release()
                }
                io.github.lengsukq.opaldesk.cast.BleNearbyService.onRemoteStatusUpdated(remote)
            }
        }
        // Defer display/telephony/BLE scans past onCreate so FGS startup returns immediately.
        handler.post {
            if (sUserStopping || activeInstance !== this) return@post
            io.github.lengsukq.opaldesk.notifications.OpalCallControlBridge.syncEnabledState(this)
            io.github.lengsukq.opaldesk.cast.BleNearbyService.syncEnabledState(this)
            scanExternalDisplays(autoLaunchNew = true)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundPromoted) {
            val promoted = startSessionForeground()
            foregroundPromoted = promoted
            if (!promoted) {
                foregroundStartGate.finish()
                OpalLogStore.w("Service", "Foreground promotion denied by OS -> stopping cleanly to avoid Background ANR")
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        foregroundStartGate.finish()
        // Return from Android's startup callbacks before optional discovery,
        // preference hydration, and other initialization.
        handler.post {
            if (activeInstance !== this || sUserStopping || !foregroundPromoted) return@post
            initializeSessionOnce()
            refreshActiveSessionFromHost()
        }
        // Use START_NOT_STICKY so Android 14-17 never cold-restarts BridgeService with a null
        // Intent in the background after Recents swipe/kill (which cannot promote to FGS).
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val hasPhysicalExternal = ExternalTrackpadBridge.sessionFlow.value.isPhysicalActive
        val remote = BridgeClient.remoteStatusFlow.value
        val hasRemoteCast = remote.connected || remote.moonlightEnabled || remote.moonlightActive
        val wirelessListening = remote.wifiEnabled
        OpalLogStore.i(
            "Service",
            "App task swiped from Recents -> reconcile mouse focus (ext=$hasPhysicalExternal, cast=$hasRemoteCast)",
        )
        BridgeClient.onHostTaskRemoved(hasPhysicalExternal = hasPhysicalExternal)
        if (BridgeServiceLifecyclePolicy.shouldStopSelfOnTaskRemoved(hasPhysicalExternal, hasRemoteCast, wirelessListening)) {
            OpalLogStore.i("Service", "No active external/cast session on task removal -> stopping BridgeService cleanly")
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        io.github.lengsukq.opaldesk.cast.UsbAdbSenderController.stop()
        OpalLogStore.i("Service", "onDestroy ext=${ExternalTrackpadBridge.sessionFlow.value.isPhysicalActive} cast=${BridgeClient.remoteStatusFlow.value.connected} hostOff=${BridgeClient.statusFlow.value.hostScreenOff} foreground=$foregroundPromoted")
        io.github.lengsukq.opaldesk.automation.LocalMcpRuntime.stop()
        foregroundPromoted = false
        foregroundStartGate.finish()
        if (activeInstance === this) activeInstance = null
        pendingWiredAddScanRunnable?.let { handler.removeCallbacks(it) }
        pendingWiredAddScanRunnable = null
        io.github.lengsukq.opaldesk.ddns.DdnsManager.stop()
        serviceScope.cancel()
        runCatching { io.github.lengsukq.opaldesk.cast.BleNearbyService.stop() }
        runCatching { io.github.lengsukq.opaldesk.notifications.OpalCallControlBridge.stop(this) }
        senderWifiLowLatencyLock?.release()
        senderWifiLowLatencyLock = null
        if (screenWakeReceiverRegistered) {
            runCatching { unregisterReceiver(screenWakeReceiver) }
            screenWakeReceiverRegistered = false
        }
        if (mediaRouterRegistered) {
            @Suppress("DEPRECATION")
            runCatching { mediaRouter?.removeCallback(mediaRouterCallback) }
            mediaRouterRegistered = false
        }
        mediaRouter = null
        displayManager?.unregisterDisplayListener(displayListener)
        displayManager = null
        _externalDisplayFlow.value = null
        _detectedExternalDisplaysFlow.value = emptyList()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        BridgeClient.onTrimMemory(level)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    private fun scanExternalDisplays(autoLaunchNew: Boolean) {
        val dm = displayManager ?: return
        val remoteDesktopId = BridgeClient.remoteStatusFlow.value.desktopDisplayId
        val (primaryW, primaryH) = WirelessDisplayHelper.queryPrimaryDisplaySizePx(dm)
        val inspected = WirelessDisplayHelper.inspectExternalDisplays(this, dm, remoteDesktopId)
        val allInfos = inspected.map { item ->
            val d = item.display
            val mode = d.mode
            val modeW = mode?.physicalWidth ?: 0
            val modeH = mode?.physicalHeight ?: 0
            val modeHz = mode?.refreshRate ?: 60f
            val (extXDpi, extYDpi) = WirelessDisplayHelper.queryDisplayRealDpi(d)
            val rawModes = d.supportedModes
                .orEmpty()
                .map {
                    ExternalDisplayPolicy.RawExternalMode(
                        width = it.physicalWidth,
                        height = it.physicalHeight,
                        refreshRate = it.refreshRate,
                        isSynthetic = WirelessDisplayHelper.isModeSyntheticOrAnisotropy(it),
                    )
                }
            val curated = ExternalDisplayPolicy.curateExternalDisplayModesWithNative(
                rawModes = rawModes,
                nativeW = modeW,
                nativeH = modeH,
                nativeRefreshRate = modeHz,
                xDpi = extXDpi,
                yDpi = extYDpi,
                maxCount = 18,
            )
            val modes = curated.modes.map {
                ExternalDisplayMode(
                    width = it.width,
                    height = it.height,
                    refreshRateHz = it.refreshRateHz,
                    isNativePhysical = it.isNativePhysical,
                    isAnisotropySynthetic = it.isAnisotropySynthetic,
                )
            }
            val realPt = Point()
            runCatching { d.getRealSize(realPt) }
            val mirrorCollapsed = ExternalDisplayPolicy.isMirroredPrimaryDisplayCollapse(
                nativeW = modeW,
                nativeH = modeH,
                logicalW = realPt.x,
                logicalH = realPt.y,
                primaryW = primaryW,
                primaryH = primaryH,
            )
            val (effW, effH) = ExternalDisplayPolicy.resolveEffectiveDisplaySize(
                modeW = modeW,
                modeH = modeH,
                realW = realPt.x,
                realH = realPt.y,
                primaryW = primaryW,
                primaryH = primaryH,
            )
            val nativeW = if (modeW >= 320) modeW else effW
            val nativeH = if (modeH >= 320) modeH else effH
            ExternalDisplayInfo(
                displayId = d.displayId,
                name = item.displayName,
                width = effW,
                height = effH,
                refreshRateHz = modeHz.roundToInt().coerceAtLeast(24),
                supportedModes = modes,
                transport = item.transport,
                isPresentationCapable = item.isPresentationCapable,
                nativeWidth = nativeW,
                nativeHeight = nativeH,
                hasAnisotropyDistortion = curated.hasAnisotropyDistortion,
                logicalMirrorCollapsed = mirrorCollapsed,
            )
        }
        _detectedExternalDisplaysFlow.value = allInfos

        val activeSession = ExternalTrackpadBridge.sessionFlow.value
        val primary = allInfos.firstOrNull { ExternalDisplayPolicy.isAutoProjectable(it.transport) }
        if (primary == null) {
            _externalDisplayFlow.value = null
            val activeDispStillValid = activeSession.isPhysicalActive &&
                runCatching { dm.getDisplay(activeSession.displayId)?.isValid == true }.getOrDefault(false)
            if (!activeDispStillValid) {
                ExternalAutoLaunchState.tracker.onNoPrimaryExternalDisplay()
            }
            return
        }
        _externalDisplayFlow.value = primary

        val alreadyHostingPrimary = activeSession.isPhysicalActive && activeSession.displayId == primary.displayId
        val autoExternalEnabled = AppPrefs.isAutoExternalDisplayEnabled(this)
        val shouldInspectNewPrimary = autoLaunchNew &&
            !alreadyHostingPrimary &&
            DesktopSessionCoordinator.canProjectPhysical(primary.isWirelessDisplay, primary.displayId) &&
            primary.displayId != ExternalAutoLaunchState.tracker.snapshotDismissedDisplayId() &&
            primary.displayId != ExternalAutoLaunchState.tracker.snapshotLastProjectedDisplayId()
        if (shouldInspectNewPrimary && BridgeClient.statusFlow.value.connected) {
            ProfileConfigStore.hydrate(this)
            val storeState = ProfileConfigStore.stateFlow.value
            val activeSlot = if (storeState.autoMatchTargetSlot) {
                val target = ProfileConfigStore.resolveDisplayTarget(
                    isExternalMonitor = true,
                    remoteConnected = false,
                    externalDisplayName = primary.name,
                    externalWidth = primary.width,
                    externalHeight = primary.height,
                    externalNativeWidth = primary.nativeWidth,
                    externalNativeHeight = primary.nativeHeight,
                )
                val (matched, changed) = ProfileConfigStore.autoSelectSlotForTarget(this, target)
                if (changed) {
                    OpalLogStore.i(
                        "Slots",
                        "Auto-matched external display '${primary.name}' (${target.key}) -> Slot ${matched.id + 1} '${matched.name}'",
                    )
                    BridgeClient.syncProfileToDaemonAsync(matched)
                }
                matched
            } else {
                storeState.workingConfig
            }
            val action = SlotResolutionPolicy.evaluate(
                SlotResolutionEvalInput(
                    channel = ResolutionOutputChannel.EXTERNAL_DISPLAY,
                    slot = activeSlot,
                    currentWidth = primary.width,
                    currentHeight = primary.height,
                    currentFps = primary.refreshRateHz,
                    nativeWidth = primary.nativeWidth,
                    nativeHeight = primary.nativeHeight,
                    isCustomSizeOverride = primary.isCustomSizeOverride,
                    hasAnisotropyDistortion = primary.hasAnisotropyDistortion,
                    mirrorCollapsed = primary.logicalMirrorCollapsed,
                    restoreNativeIfUnset = false,
                ),
            )
            if (primary.transport == ExternalDisplayTransport.WIRED &&
                AppPrefs.isWiredStabilityCompatibilityEnabled(this)
            ) {
                OpalLogStore.i("Slots", "Skipped automatic wired resolution override in compatibility mode")
            } else {
                BridgeClient.dispatchSlotResolutionAction(
                    targetDisplayId = primary.displayId,
                    action = action,
                    slotId = activeSlot.id,
                    reason = "external_connect",
                )
            }
            if (ExternalAutoLaunchState.tracker.shouldAutoProject(primary.displayId, autoExternalEnabled)) {
                projectToExternalDisplay(this, primary.displayId, primary.transport, primary.isPresentationCapable)
            }
        }
    }

    fun projectToExternalDisplay(
        ctx: Context,
        displayId: Int,
        transport: ExternalDisplayTransport = ExternalDisplayTransport.WIRED,
        isPresentationCapable: Boolean = true,
    ) {
        projectToDisplay(
            ctx = ctx,
            displayId = displayId,
            transport = transport,
            isPresentationCapable = isPresentationCapable,
            userInitiated = false,
        )
    }

    private fun startSessionForeground(): Boolean = try {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: throw IllegalStateException("NotificationManager unavailable")
        val ch = NotificationChannel(
            CHANNEL_ID,
            "OpalDesk 桌面引擎服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持多窗口虚拟屏池与外接显示器自动投射运行"
        }
        nm.createNotificationChannel(ch)

        val openPi = PendingIntent.getActivity(
            this,
            3911,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_opaldesk)
            .setContentTitle("OpalDesk 通用多窗合成引擎")
            .setContentText("点击打开主控台或进入桌面工作站")
            .setContentIntent(openPi)
            .setOngoing(true)
            .build()

            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        OpalLogStore.i("Service", "BridgeService foreground promotion complete")
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "startForeground warning", e)
        OpalLogStore.w("Service", "BridgeService foreground promotion failed: ${e.javaClass.simpleName}: ${e.message}")
        false
    }
}
