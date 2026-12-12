package io.github.lengsukq.opalcast.ui

import android.app.Activity
import io.github.lengsukq.opaldesk.net.Ipv6PairingLink
import io.github.lengsukq.opaldesk.net.Ipv6QrScanActivity
import io.github.lengsukq.opaldesk.net.Ipv6TlsPinStore
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.text.TextWatcher
import android.text.Editable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.lengsukq.opalcast.BuildConfig
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.compat.AndroidApiCompat
import io.github.lengsukq.opalcast.net.DiscoveredHostPeer
import io.github.lengsukq.opalcast.net.OpalCastClient
import io.github.lengsukq.opalcast.net.BackgroundDevicePool
import io.github.lengsukq.opalcast.net.PeerDiscoveryManager
import io.github.lengsukq.opalcast.net.UsbTetherDiscovery
import io.github.lengsukq.opalcast.policy.ReceiverPolicy
import io.github.lengsukq.opalcast.policy.UsbTetherPolicy
import io.github.lengsukq.opalcast.prefs.ReceiverLocalePolicy
import io.github.lengsukq.opalcast.prefs.ReceiverPrefs
import kotlin.math.min

/**
 * OpalCast Companion Receiver Home Console (Android 5.0–17, universal 32/64-bit).
 * Pure Android Framework Views aligned with OpalDesk's compact Apple/macOS Liquid Frosted Glass style.
 */
class CastHomeActivity : Activity() {
    companion object {
        private const val REQ_LOCAL_NET = 201
        private const val REQ_IPV6_QR = 202
    }

    private lateinit var rootScroll: ScrollView
    private lateinit var contentColumn: LinearLayout
    private lateinit var localNetBanner: LinearLayout
    private lateinit var activeFloatingBanner: LinearLayout
    private lateinit var activeFloatingTitle: TextView
    private lateinit var peersContainer: LinearLayout
    private lateinit var usbSectionCard: LinearLayout
    private lateinit var usbPeersContainer: LinearLayout
    private lateinit var usbScanStatus: TextView
    private lateinit var manualInput: EditText
    private lateinit var recentContainer: LinearLayout
    private lateinit var codecStatusText: TextView

    private var discoveredPeers: List<DiscoveredHostPeer> = emptyList()
    private var usbPeers: List<UsbTetherPolicy.DiscoveredUsbTetherPeer> = emptyList()
    private var usbScanning = false
    private var workspacePage = 0
    private var workspaceBackCallback: Any? = null
    private data class WorkspaceDevice(val title: String, val host: String, val port: Int)
    private var selectedDevice: WorkspaceDevice? = null
    private var deviceListScrollY = 0
    private var returnFocusTag: String? = null
    private lateinit var deviceDetail: LinearLayout
    private lateinit var selectPage: (Int) -> Unit
    private var settingsQuery = ""
    private var deviceLayout = 1
    private var discoveredRenderKey: List<Any>? = null
    private var usbRenderKey: List<Any>? = null
    private var deviceQuery = ""

    private fun matchesDevice(vararg values: String): Boolean = deviceQuery.trim().split(Regex("\\s+")).all { term ->
        values.any { it.contains(term, ignoreCase = true) }
    }
    private var activeFloating: FloatingCastService.ActiveFloatingInfo? = null

    private val peerListener: (List<DiscoveredHostPeer>) -> Unit = { list ->
        discoveredPeers = list
        renderDiscoveredPeers()
    }
    private val usbListener: (List<UsbTetherPolicy.DiscoveredUsbTetherPeer>, Boolean) -> Unit = { list, scanning ->
        usbPeers = list
        usbScanning = scanning
        renderUsbPeers()
    }
    private val floatingListener: (FloatingCastService.ActiveFloatingInfo?) -> Unit = { info ->
        activeFloating = info
        renderActiveFloatingBanner()
    }
    private val backgroundDeviceListener: () -> Unit = {
        selectedDevice?.let { renderDeviceWorkspace(it) }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ReceiverLocalePolicy.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deviceLayout = ReceiverPrefs.getWorkspaceLayout(this)
        buildContent()
    }

    override fun onStart() {
        super.onStart()
        PeerDiscoveryManager.addListener(peerListener)
        UsbTetherDiscovery.addListener(usbListener)
        FloatingCastService.addStateListener(floatingListener)
        BackgroundDevicePool.addListener(backgroundDeviceListener)
        refreshDiscoveryState()
    }

    override fun onStop() {
        PeerDiscoveryManager.removeListener(peerListener)
        UsbTetherDiscovery.removeListener(usbListener)
        FloatingCastService.removeStateListener(floatingListener)
        BackgroundDevicePool.removeListener(backgroundDeviceListener)
        PeerDiscoveryManager.stopBrowsing()
        if (!ReceiverPrefs.isUsbTetherEnabled(this)) {
            UsbTetherDiscovery.stop()
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val pal = OpalCastTheme.resolve(this)
        AndroidApiCompat.applyHomeEdgeToEdge(this, pal.isDark, pal.bgCanvas)
        renderRecentPeers()
        refreshDiscoveryState()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val pal = OpalCastTheme.resolve(this)
            AndroidApiCompat.applyHomeEdgeToEdge(this, pal.isDark, pal.bgCanvas)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rebuildUi()
    }

    @Deprecated("Activity result retained for Android 5 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IPV6_QR || resultCode != RESULT_OK) return
        val link = Ipv6PairingLink.parse(data?.getStringExtra(Ipv6QrScanActivity.EXTRA_RESULT))
        if (link == null || Ipv6PairingLink.isLocalNumericAddress(link.host)) {
            Toast.makeText(this, getString(R.string.home_invalid_ip_toast), Toast.LENGTH_SHORT).show()
            return
        }
        Ipv6TlsPinStore.stageInvite(link)
        manualInput.setText(Ipv6PairingLink.formatEndpoint(link.host, link.port))
        launchViewer(link.host, link.port, link.host, OpalCastClient.DISPLAY_MODE_DEX)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCAL_NET) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                refreshDiscoveryState()
            } else {
                Toast.makeText(this, getString(R.string.home_local_net_denied_toast), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshDiscoveryState() {
        val hasLocalNet = AndroidApiCompat.hasLocalNetworkPermission(this)
        localNetBanner.visibility = if (hasLocalNet) View.GONE else View.VISIBLE
        if (hasLocalNet) {
            PeerDiscoveryManager.startBrowsing(this)
        }
        val usbOn = ReceiverPrefs.isUsbTetherEnabled(this)
        usbSectionCard.visibility = if (usbOn) View.VISIBLE else View.GONE
        if (usbOn) {
            UsbTetherDiscovery.start(this)
        } else {
            UsbTetherDiscovery.stop()
        }
    }

    private fun buildContent() {
        val pal = OpalCastTheme.resolve(this)
        val chinese = resources.configuration.locale.language == "zh"
        discoveredRenderKey = null
        usbRenderKey = null

        rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFillViewport = true
            clipToPadding = true
        }
        val wide = resources.configuration.screenWidthDp >= 720
        val shell: ViewGroup = if (wide) {
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = OpalCastTheme.ambientCanvasBackground(this@CastHomeActivity, pal)
            }
        } else {
            FrameLayout(this).apply {
                background = OpalCastTheme.ambientCanvasBackground(this@CastHomeActivity, pal)
            }
        }
        AndroidApiCompat.applySafeAreaPadding(shell)

        contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), if (wide) dp(20) else dp(76))
        }

        // ---- OpalDesk-Style Compact Large Title Header ----
        val headerBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        val headerTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val headerTitleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val headerTitleText = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val headerSubtitleText = TextView(this).apply {
            text = getString(R.string.home_subtitle)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        headerTitleCol.addView(headerTitleText)
        headerTitleCol.addView(
            headerSubtitleText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            },
        )
        headerTopRow.addView(headerTitleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerTopRow.addView(
            OpalCastTheme.buildBadge(this, "v${BuildConfig.VERSION_NAME}", pal.chipBg, pal.inkSecondary, pal.border),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            },
        )
        headerBlock.addView(headerTopRow)

        val hwSummary = AndroidApiCompat.probeLocalHardwareDecoders()
        val abiInfo = AndroidApiCompat.primaryAbiInfo()
        val abiLabel = when {
            abiInfo == null -> getString(R.string.home_abi_unknown)
            abiInfo.is64Bit -> getString(R.string.home_abi_64_fmt, abiInfo.abi)
            else -> getString(R.string.home_abi_32_fmt, abiInfo.abi)
        }
        val apiLabel = getString(R.string.home_api_badge_fmt, Build.VERSION.RELEASE, Build.VERSION.SDK_INT)
        val codecTag = when {
            hwSummary.hasHardwareHevc -> getString(R.string.home_codec_badge_hevc_h264)
            hwSummary.hasHardwareAvc -> getString(R.string.home_codec_badge_h264_fallback)
            else -> getString(R.string.home_codec_badge_sw)
        }

        val headerPillsScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val headerPillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val qqPill = OpalCastTheme.buildStatusPill(this, pal, getString(R.string.home_join_qq_badge), pal.accent) {
            joinCastCommunityQqGroup(this@CastHomeActivity)
        }
        val hwPills = listOf(
            OpalCastTheme.buildStatusPill(this, pal, codecTag, pal.emerald),
            OpalCastTheme.buildStatusPill(this, pal, abiLabel, pal.accent),
            OpalCastTheme.buildStatusPill(this, pal, apiLabel, pal.secondaryAccent),
        )
        headerPillsRow.addView(qqPill)
        hwPills.forEach { pill ->
            headerPillsRow.addView(
                pill,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(6)
                },
            )
        }
        headerPillsScroll.addView(headerPillsRow)
        headerBlock.addView(
            headerPillsScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
        contentColumn.addView(headerBlock)

        // ---- Android 17 Local Network Permission Banner ----
        localNetBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.amberSoft, 16, pal.amber, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        localNetBanner.addView(
            TextView(this).apply {
                text = getString(R.string.home_local_net_banner)
                setTextColor(pal.inkPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
        )
        localNetBanner.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_local_net_grant), pal.amber, Color.WHITE) {
                AndroidApiCompat.requestRuntimePermissions(
                    this,
                    arrayOf(AndroidApiCompat.PERMISSION_ACCESS_LOCAL_NETWORK),
                    REQ_LOCAL_NET,
                )
            },
        )
        contentColumn.addView(localNetBanner, cardMargins())

        // ---- Active Floating Window Banner ----
        activeFloatingBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.accentSoft, 16, pal.accentBorder, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        activeFloatingTitle = TextView(this).apply {
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        activeFloatingBanner.addView(activeFloatingTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        activeFloatingBanner.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_floating_close), pal.dangerSoft, pal.danger, pal.danger) {
                FloatingCastService.stop(this)
            },
        )
        contentColumn.addView(activeFloatingBanner, cardMargins())

        // ---- Compact Floating Capsule Navigation Bar ----
        val workspaceTabs = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            background = OpalCastTheme.floatingBarSurface(this@CastHomeActivity, pal, if (wide) 22 else 26)
            elevation = dp(if (pal.isDark) 16 else 12).toFloat()
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        val deviceWorkspace = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        val deviceColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val connectionColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val settingsColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun workspaceColumnParams(first: Boolean) = if (wide) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (first) marginEnd = dp(10)
            }
        } else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        deviceWorkspace.addView(deviceColumn, workspaceColumnParams(true))
        deviceWorkspace.addView(connectionColumn, workspaceColumnParams(false))
        contentColumn.addView(deviceWorkspace)
        contentColumn.addView(settingsColumn)
        deviceDetail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        contentColumn.addView(deviceDetail)

        val navSpecs = listOf(
            OpalCastTheme.CastIcon.DISCOVER to (if (chinese) "发现" else "Discover"),
            OpalCastTheme.CastIcon.SETTINGS to (if (chinese) "设置" else "Settings"),
        )
        val tabViews = navSpecs.map { (icon, label) ->
            val iconHolder = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                minimumHeight = dp(36)
                isClickable = true
                isFocusable = true
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            val textView = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                gravity = Gravity.CENTER
            }
            Triple(iconHolder, icon, textView)
        }
        fun selectWorkspacePage(page: Int) {
            workspacePage = page
            headerTitleText.text = if (page == 0) getString(R.string.app_name) else getString(R.string.home_settings_title)
            headerSubtitleText.text = if (page == 0) getString(R.string.home_subtitle) else getString(R.string.home_settings_subtitle)
            hwPills.forEach { it.visibility = if (page == 1) View.VISIBLE else View.GONE }
            headerBlock.visibility = if (page == 0 && selectedDevice != null) View.GONE else View.VISIBLE
            syncWorkspaceBackCallback()
            deviceWorkspace.visibility = if (page == 0 && selectedDevice == null) View.VISIBLE else View.GONE
            deviceDetail.visibility = if (page == 0 && selectedDevice != null) View.VISIBLE else View.GONE
            settingsColumn.visibility = if (page == 1) View.VISIBLE else View.GONE
            tabViews.forEachIndexed { index, (container, icon, labelView) ->
                val selected = index == page
                val tint = if (selected) pal.accent else pal.inkMuted
                container.isSelected = selected
                container.removeAllViews()
                container.addView(
                    OpalCastTheme.buildIconView(this, icon, tint, 15),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(6)
                    },
                )
                labelView.setTextColor(tint)
                labelView.typeface = Typeface.create("sans-serif-medium", if (selected) Typeface.BOLD else Typeface.NORMAL)
                container.addView(labelView)
                fun updateNavBackground(focused: Boolean) {
                    val bg = if (selected) pal.accentSoft else Color.TRANSPARENT
                    val border = if (focused) pal.accent else Color.TRANSPARENT
                    container.background = OpalCastTheme.roundedDrawable(this, bg, 20, border, if (focused) 2f else 0f)
                }
                container.setOnFocusChangeListener { _, focused -> updateNavBackground(focused) }
                updateNavBackground(container.hasFocus())
            }
        }
        tabViews.forEachIndexed { index, (container, _, _) ->
            val lp = if (wide) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(4)
                }
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = dp(4)
                }
            }
            workspaceTabs.addView(container, lp)
            container.setOnClickListener {
                if (index == 0) selectedDevice = null
                selectWorkspacePage(index)
                rootScroll.scrollTo(0, 0)
            }
        }
        selectPage = ::selectWorkspacePage
        selectWorkspacePage(workspacePage)

        // ---- Discovered Nearby Host Devices Section ----
        deviceColumn.addView(OpalCastTheme.buildSectionTitle(this, pal, getString(R.string.home_discover_title)))
        val discoverCard = buildSectionCard(pal, getString(R.string.home_discover_subtitle), "") { headerRow ->
            headerRow.addView(
                OpalCastTheme.buildIconButton(
                    this,
                    pal,
                    OpalCastTheme.CastIcon.REFRESH,
                    getString(R.string.common_refresh),
                    bgColor = pal.chipBg,
                    tintColor = pal.inkSecondary,
                    borderColor = pal.border,
                    sizeDp = 34,
                    iconDp = 15,
                ) {
                    PeerDiscoveryManager.restartBrowsing(this)
                    Toast.makeText(this, getString(R.string.home_discover_rescan_toast), Toast.LENGTH_SHORT).show()
                },
            )
        }

        discoverCard.addView(EditText(this).apply {
            hint = getString(R.string.workspace_device_search)
            setTextColor(pal.inkPrimary)
            setHintTextColor(pal.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isSingleLine = true
            setText(deviceQuery)
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.inputBg, 14, pal.border, 1f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    deviceQuery = s?.toString().orEmpty()
                    renderDiscoveredPeers(); renderUsbPeers(); renderRecentPeers()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        val layoutItems = listOf(
            0 to getString(R.string.workspace_list),
            1 to getString(R.string.workspace_grid),
            2 to getString(R.string.workspace_large),
        )
        discoverCard.addView(
            OpalCastTheme.buildSegmentedTrack(this, pal, layoutItems, deviceLayout) { mode ->
                if (deviceLayout != mode) {
                    deviceLayout = mode
                    ReceiverPrefs.setWorkspaceLayout(this, mode)
                    rebuildUi()
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
        peersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        discoverCard.addView(peersContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        recentContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        discoverCard.addView(recentContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        deviceColumn.addView(discoverCard, tightCardMargins())

        val usbAdbCard = buildSectionCard(pal, getString(R.string.usb_adb_forward_title), getString(R.string.usb_adb_forward_hint))
        usbAdbCard.addView(OpalCastTheme.buildPillButton(this, getString(R.string.usb_adb_forward_title), pal.accent, Color.WHITE) {
            io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.choose(this,
                getString(R.string.usb_adb_forward_title), getString(R.string.usb_adb_forward_empty),
                object : io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.Callback {
                    override fun connected(host: String, label: String) {
                        if (!isFinishing && !isDestroyed) showDeviceWorkspace(label, host, 19878, "usb-adb")
                    }
                    override fun failed(reason: String) {
                        if (!isFinishing && !isDestroyed) Toast.makeText(this@CastHomeActivity, reason, Toast.LENGTH_LONG).show()
                    }
                })
        })
        deviceColumn.addView(usbAdbCard, cardMargins())

        // ---- Optional USB Tethering Beta Card ----
        usbSectionCard = buildSectionCard(pal, getString(R.string.home_usb_title), getString(R.string.home_usb_disclaimer)) { headerRow ->
            headerRow.addView(
                OpalCastTheme.buildIconButton(
                    this,
                    pal,
                    OpalCastTheme.CastIcon.REFRESH,
                    getString(R.string.home_usb_probe),
                    bgColor = pal.chipBg,
                    tintColor = pal.inkSecondary,
                    borderColor = pal.border,
                    sizeDp = 34,
                    iconDp = 15,
                ) {
                    UsbTetherDiscovery.triggerScanAsync()
                },
            )
        }
        usbScanStatus = TextView(this).apply {
            setTextColor(pal.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        usbSectionCard.addView(usbScanStatus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        usbPeersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        usbSectionCard.addView(usbPeersContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        usbSectionCard.visibility = View.GONE
        deviceColumn.addView(usbSectionCard, cardMargins())

        // ---- Manual IP:Port Connect Section (Clear Primary / Secondary Hierarchy) ----
        connectionColumn.addView(OpalCastTheme.buildSectionTitle(this, pal, getString(R.string.home_manual_title)))
        val manualCard = buildSectionCard(pal, getString(R.string.home_manual_subtitle), "")
        val manualInputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        manualInput = EditText(this).apply {
            hint = getString(R.string.home_manual_hint)
            setHintTextColor(pal.inkMuted)
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isSingleLine = true
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.inputBg, 14, pal.border, 1f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        manualInputRow.addView(
            manualInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        manualInputRow.addView(
            OpalCastTheme.buildIconButton(
                this,
                pal,
                OpalCastTheme.CastIcon.QR_SCAN,
                getString(R.string.home_ipv6_scan_qr),
                bgColor = pal.secondarySoft,
                tintColor = pal.secondaryAccent,
                borderColor = pal.secondaryAccent,
                sizeDp = 40,
                iconDp = 18,
            ) {
                startActivityForResult(Intent(this, Ipv6QrScanActivity::class.java).apply {
                    putExtra(Ipv6QrScanActivity.EXTRA_HINT, getString(R.string.home_ipv6_scan_hint))
                    putExtra(Ipv6QrScanActivity.EXTRA_ERROR, getString(R.string.home_ipv6_camera_error))
                }, REQ_IPV6_QR)
            },
        )
        manualCard.addView(manualInputRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        // Primary CTA: Cast Desktop
        manualCard.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_action_cast_desktop), pal.accent, Color.WHITE) {
                connectManual(OpalCastClient.DISPLAY_MODE_DEX)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
        // Secondary Actions: 2-per-row (Mirror + App Window)
        val manualSecondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        manualSecondaryRow.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_action_mirror), pal.secondarySoft, pal.secondaryAccent, pal.secondaryAccent) {
                connectManual(OpalCastClient.DISPLAY_MODE_MIRROR)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        manualSecondaryRow.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_action_app_window), pal.chipBg, pal.inkPrimary, pal.border, bold = false) {
                openManualAppPicker()
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        manualCard.addView(manualSecondaryRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        connectionColumn.addView(manualCard, tightCardMargins())

        // ---- All Devices Tools Card (2-per-row) ----
        val allDevicesCard = buildSectionCard(pal, getString(R.string.cast_all_devices), getString(R.string.cast_all_devices_hint))
        val allDevicesBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        allDevicesBtns.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.remote_files_all_tasks), pal.chipBg, pal.inkPrimary, pal.border, bold = false) {
                startActivity(Intent(this, RemoteTransfersActivity::class.java))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        allDevicesBtns.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.device_notifications), pal.chipBg, pal.inkPrimary, pal.border, bold = false) {
                startActivity(Intent(this, DeviceNotificationsActivity::class.java))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        allDevicesCard.addView(allDevicesBtns, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        connectionColumn.addView(allDevicesCard, cardMargins())

        // ---- Settings Tab: Grouped OpalDesk-Style Glass Sections ----
        val settingsSearch = EditText(this).apply {
            hint = getString(R.string.workspace_settings_search)
            setTextColor(pal.inkPrimary)
            setHintTextColor(pal.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isSingleLine = true
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.inputBg, 14, pal.border, 1f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        settingsColumn.addView(settingsSearch, cardMargins())

        // 1. Video & Decoding Card
        val videoSectionTitle = OpalCastTheme.buildSectionTitle(
            this,
            pal,
            if (chinese) "视频与解码" else "Video & Decoding",
        )
        val videoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal)
            elevation = dp(2).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        codecStatusText = TextView(this).apply {
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        videoCard.addView(codecStatusText)
        videoCard.addView(buildCodecSelectorRow(pal), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        videoCard.addView(TextView(this).apply {
            text = "视频码率（当前：${ReceiverPrefs.formatBitrateLabel(ReceiverPrefs.getPreferredBitrateKbps(this@CastHomeActivity))}）"
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        videoCard.addView(buildCastBitrateSelectorRow(this, pal) { rebuildUi() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })

        // 2. Appearance & Language Card
        val appearanceSectionTitle = OpalCastTheme.buildSectionTitle(
            this,
            pal,
            if (chinese) "外观与语言" else "Appearance & Language",
        )
        val appearanceCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal)
            elevation = dp(2).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        appearanceCard.addView(TextView(this).apply {
            text = getString(R.string.home_theme_label)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        })
        appearanceCard.addView(buildThemeSelectorRow(pal), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        appearanceCard.addView(TextView(this).apply {
            text = getString(R.string.home_language_label)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        appearanceCard.addView(buildLanguageSelectorRow(pal), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })

        // 3. Connection & Security Card
        val securitySectionTitle = OpalCastTheme.buildSectionTitle(
            this,
            pal,
            "${getString(R.string.workspace_connection_category)} · ${getString(R.string.workspace_security_category)}",
        )
        val securityCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal)
            elevation = dp(2).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val usbToggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.bgElevated, 14, pal.border, 0.8f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val usbLabelCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        usbLabelCol.addView(TextView(this).apply {
            text = getString(R.string.home_usb_toggle_title)
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        usbLabelCol.addView(TextView(this).apply {
            text = getString(R.string.home_usb_toggle_subtitle)
            setTextColor(pal.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        val usbOn = ReceiverPrefs.isUsbTetherEnabled(this)
        usbToggleRow.addView(usbLabelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        usbToggleRow.addView(
            OpalCastTheme.buildPillButton(
                this,
                getString(if (usbOn) R.string.common_on else R.string.common_off),
                if (usbOn) pal.accentSoft else pal.chipBg,
                if (usbOn) pal.accent else pal.inkSecondary,
                if (usbOn) pal.accentBorder else pal.border,
            ) {
                ReceiverPrefs.setUsbTetherEnabled(this, !usbOn)
                rebuildUi()
            },
        )
        securityCard.addView(usbToggleRow)

        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val shortCert = BuildConfig.RECEIVER_CERT_SHA256.take(12).uppercase().ifBlank { "LOCAL" }
        footerRow.addView(
            TextView(this).apply {
                text = getString(R.string.home_footer_cert_fmt, BuildConfig.VERSION_NAME, shortCert)
                setTextColor(pal.inkMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
        )
        footerRow.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_clear_trusted), pal.chipBg, pal.inkSecondary, pal.border, bold = false) {
                BackgroundDevicePool.disconnectAll()
                FloatingCastService.stop(this)
                val n = ReceiverPrefs.clearAllPeerAuthTokens(this)
                val msg = if (n > 0) getString(R.string.home_clear_trusted_done_fmt, n) else getString(R.string.home_clear_trusted_empty)
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            },
        )
        securityCard.addView(footerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        // 4. About & Updates Card
        val aboutSectionTitle = OpalCastTheme.buildSectionTitle(this, pal, getString(R.string.home_about_title))
        val aboutCard = buildCastProjectAboutCard(this, pal)
        aboutCard.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.feedback_title), pal.chipBg, pal.inkSecondary, pal.border) {
                showReceiverFeedback(this)
            },
            tightCardMargins(),
        )

        settingsColumn.addView(videoSectionTitle, tightCardMargins())
        settingsColumn.addView(videoCard, tightCardMargins())
        settingsColumn.addView(appearanceSectionTitle, cardMargins())
        settingsColumn.addView(appearanceCard, tightCardMargins())
        settingsColumn.addView(securitySectionTitle, cardMargins())
        settingsColumn.addView(securityCard, tightCardMargins())
        settingsColumn.addView(aboutSectionTitle, cardMargins())
        settingsColumn.addView(aboutCard, tightCardMargins())

        val settingsEmpty = TextView(this).apply {
            text = getString(R.string.workspace_no_settings)
            setTextColor(pal.inkMuted)
            visibility = View.GONE
        }
        settingsColumn.addView(settingsEmpty, cardMargins())

        fun settingsText(view: View): String = when (view) {
            is TextView -> view.text?.toString().orEmpty()
            is ViewGroup -> (0 until view.childCount).joinToString(" ") { settingsText(view.getChildAt(it)) }
            else -> ""
        }
        val settingsGroups = listOf(
            listOf(videoSectionTitle, videoCard),
            listOf(appearanceSectionTitle, appearanceCard),
            listOf(securitySectionTitle, securityCard),
            listOf(aboutSectionTitle, aboutCard),
        )
        settingsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                settingsQuery = s?.toString().orEmpty()
                val q = settingsQuery.trim()
                var count = 0
                for (group in settingsGroups) {
                    val visible = q.isBlank() || q.split(Regex("\\s+")).all { term -> group.any { settingsText(it).contains(term, ignoreCase = true) } }
                    group.forEach { it.visibility = if (visible) View.VISIBLE else View.GONE }
                    if (visible) count++
                }
                settingsEmpty.visibility = if (count == 0 && q.isNotBlank()) View.VISIBLE else View.GONE
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        settingsSearch.setText(settingsQuery)

        rootScroll.addView(contentColumn)
        if (wide) {
            val railParams = LinearLayout.LayoutParams(dp(156), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                setMargins(dp(10), dp(10), 0, dp(10))
            }
            shell.addView(workspaceTabs, railParams)
            shell.addView(rootScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        } else {
            shell.addView(rootScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val barWidth = min(resources.displayMetrics.widthPixels - dp(48), dp(236))
            val barParams = FrameLayout.LayoutParams(barWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(10)
            }
            shell.addView(workspaceTabs, barParams)
        }
        setContentView(shell)
        selectedDevice?.let { renderDeviceWorkspace(it) }
        AndroidApiCompat.applyHomeEdgeToEdge(this, pal.isDark, pal.bgCanvas)

        updateCodecStatusText()
        renderActiveFloatingBanner()
        renderDiscoveredPeers()
        renderUsbPeers()
        renderRecentPeers()
    }

    private fun buildSectionCard(
        pal: OpalCastPalette,
        title: String,
        subtitle: String,
        headerExtra: ((LinearLayout) -> Unit)? = null,
    ): LinearLayout = buildCastSectionCard(this, pal, title, subtitle, headerExtra)

    private fun buildCodecSelectorRow(pal: OpalCastPalette): LinearLayout =
        buildCastCodecSelectorRow(this, pal) { rebuildUi() }

    private fun buildThemeSelectorRow(pal: OpalCastPalette): LinearLayout =
        buildCastThemeSelectorRow(this, pal) { rebuildUi() }

    private fun buildLanguageSelectorRow(pal: OpalCastPalette): LinearLayout =
        buildCastLanguageSelectorRow(this, pal)

    private fun updateCodecStatusText() {
        val hw = AndroidApiCompat.probeLocalHardwareDecoders()
        val eff = AndroidApiCompat.resolvePreferredCastCodec(ReceiverPrefs.getVideoCodecPref(this)).uppercase()
        val avc = if (hw.hasHardwareAvc) "✓" else "✗"
        val hevc = if (hw.hasHardwareHevc) "✓" else "✗"
        val av1 = if (hw.hasHardwareAv1) "✓" else "✗"
        codecStatusText.text = getString(R.string.home_codec_status_fmt, eff, avc, hevc, av1)
    }

    private fun renderActiveFloatingBanner() {
        val info = activeFloating
        if (info == null) {
            activeFloatingBanner.visibility = View.GONE
        } else {
            activeFloatingTitle.text = getString(R.string.home_floating_active_fmt, info.appLabel)
            activeFloatingBanner.visibility = View.VISIBLE
        }
    }

    private fun renderDiscoveredPeers() {
        val visiblePeers = discoveredPeers.filter { matchesDevice(it.displayName, it.host, it.port.toString()) }
        val key = listOf(deviceLayout, deviceQuery, visiblePeers.map { listOf(it.displayName, it.host, it.port, it.shortFingerprint) })
        if (discoveredRenderKey == key) return
        discoveredRenderKey = key
        peersContainer.removeAllViews()
        val pal = OpalCastTheme.resolve(this)
        if (visiblePeers.isEmpty()) {
            peersContainer.addView(TextView(this).apply {
                text = getString(if (deviceQuery.isBlank()) R.string.home_discover_empty else R.string.workspace_no_matches)
                setTextColor(pal.inkMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.bgElevated, 14, pal.border, 0.8f)
                setPadding(dp(12), dp(12), dp(12), dp(12))
            })
            return
        }
        var gridRow: LinearLayout? = null
        for ((index, peer) in visiblePeers.withIndex()) {
            val subtitle = buildString {
                append("${peer.host}:${peer.port}")
                if (peer.shortFingerprint.isNotBlank()) append(getString(R.string.home_peer_fingerprint_fmt, peer.shortFingerprint))
            }
            gridRow = addDeviceCard(peersContainer, gridRow, index, buildPeerRow(pal, peer.displayName, subtitle, peer.host, peer.port))
        }
    }

    private fun renderUsbPeers() {
        val filtered = usbPeers.filter { matchesDevice(it.displayName, it.host, it.port.toString()) }
        val key = listOf(deviceLayout, deviceQuery, usbScanning, filtered.map { listOf(it.displayName, it.host, it.port, it.shortFingerprint, it.interfaceName) })
        if (usbRenderKey == key) return
        usbRenderKey = key
        usbPeersContainer.removeAllViews()
        val pal = OpalCastTheme.resolve(this)
        usbScanStatus.text = when {
            usbScanning -> getString(R.string.home_usb_scanning)
            usbPeers.isEmpty() -> getString(R.string.home_usb_empty)
            else -> getString(R.string.home_usb_found_fmt, usbPeers.size)
        }
        var gridRow: LinearLayout? = null
        for ((index, peer) in filtered.withIndex()) {
            val subtitle = "${peer.host}:${peer.port} · ${peer.interfaceName}" +
                if (peer.shortFingerprint.isNotBlank()) " · ${peer.shortFingerprint}" else ""
            gridRow = addDeviceCard(usbPeersContainer, gridRow, index, buildPeerRow(pal, peer.displayName, subtitle, peer.host, peer.port))
        }
    }

    private fun renderRecentPeers() {
        recentContainer.removeAllViews()
        val recents = ReceiverPrefs.getRecentPeers(this).filter { matchesDevice(it.label, it.host, it.port.toString()) }
        if (recents.isEmpty()) return
        val pal = OpalCastTheme.resolve(this)
        recentContainer.addView(TextView(this).apply {
            text = getString(R.string.home_recent_title)
            setTextColor(pal.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(5)
        })
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        recents.forEachIndexed { idx, item ->
            val label = if (item.label == item.host) "${item.host}:${item.port}" else "${item.label} (${item.host})"
            val targetTag = "recent:" + Ipv6PairingLink.formatEndpoint(item.host, item.port)
            row.addView(
                OpalCastTheme.buildPillButton(this, label, pal.chipBg, pal.inkSecondary, pal.border, bold = false) {
                    val text = if (item.port == ReceiverPolicy.DEFAULT_CAST_PORT) item.host else "${item.host}:${item.port}"
                    manualInput.setText(text)
                    manualInput.setSelection(text.length)
                    showDeviceWorkspace(item.label, item.host, item.port, targetTag)
                }.apply { tag = targetTag },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) leftMargin = dp(6)
                },
            )
        }
        scroll.addView(row)
        recentContainer.addView(scroll)
    }

    private fun usesDeviceGrid(): Boolean = deviceLayout == 1 &&
        (resources.configuration.screenWidthDp >= 480 && resources.configuration.screenWidthDp < 720 || resources.configuration.screenWidthDp >= 1200) &&
        resources.configuration.fontScale <= 1.15f

    private fun addDeviceCard(container: LinearLayout, previous: LinearLayout?, index: Int, card: View): LinearLayout? {
        if (!usesDeviceGrid()) {
            container.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            return null
        }
        val row = if (index % 2 == 0 || previous == null) LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            container.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        } else previous
        row.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (index % 2 == 0) marginEnd = dp(8) })
        return row
    }

    private fun buildPeerRow(pal: OpalCastPalette, title: String, subtitle: String, host: String, port: Int): LinearLayout {
        val targetTag = "peer:" + Ipv6PairingLink.formatEndpoint(host, port)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal, interactive = true)
            elevation = dp(1).toFloat()
            tag = targetTag
            isFocusable = true
            minimumHeight = dp(48)
            contentDescription = listOf(title, subtitle, getString(R.string.workspace_details)).joinToString(", ")
            setOnClickListener { showDeviceWorkspace(title, host, port, targetTag) }
            val inset = if (deviceLayout == 2) 16 else 12
            setPadding(dp(inset), dp(inset), dp(inset), dp(inset))
        }
        val identity = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        identity.addView(TextView(this).apply {
            text = title
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        identity.addView(TextView(this).apply {
            text = subtitle
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(identity, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(TextView(this).apply {
            text = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) "‹" else "›"
            textSize = 18f
            setTextColor(pal.inkSecondary)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        return card
    }

    private fun showDeviceWorkspace(title: String, host: String, port: Int, originTag: String) {
        deviceListScrollY = rootScroll.scrollY
        returnFocusTag = originTag
        val device = WorkspaceDevice(title, host, port)
        selectedDevice = device
        renderDeviceWorkspace(device)
        selectPage(0)
        rootScroll.scrollTo(0, 0)
        deviceDetail.getChildAt(0)?.requestFocus()
    }

    private fun renderDeviceWorkspace(device: WorkspaceDevice) {
        val (title, host, port) = device
        val usbForward = io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(host)
        val pal = OpalCastTheme.resolve(this)
        val oldFocus = deviceDetail.findFocus()?.tag
        deviceDetail.removeAllViews()

        // Compact header row with back icon button + device title
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topBar.addView(
            OpalCastTheme.buildIconButton(
                this,
                pal,
                OpalCastTheme.CastIcon.BACK,
                getString(R.string.workspace_back_devices),
                bgColor = pal.chipBg,
                tintColor = pal.inkPrimary,
                borderColor = pal.border,
                sizeDp = 36,
                iconDp = 16,
            ) {
                navigateWorkspaceBack()
            }.apply { tag = "back" },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            },
        )
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = title
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        titleCol.addView(TextView(this).apply {
            text = if (usbForward) "USB ADB" else Ipv6PairingLink.formatEndpoint(host, port)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        deviceDetail.addView(topBar, tightCardMargins())

        // Primary & Secondary Cast Actions Card
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal)
            elevation = dp(2).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        panel.addView(OpalCastTheme.buildPillButton(this, getString(R.string.home_action_cast_desktop), pal.accent, Color.WHITE) {
            launchViewer(host, port, title, OpalCastClient.DISPLAY_MODE_DEX)
        }.apply { tag = "cast" })
        val secondaryActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        secondaryActions.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_action_mirror), pal.secondarySoft, pal.secondaryAccent, pal.secondaryAccent) {
                launchViewer(host, port, title, OpalCastClient.DISPLAY_MODE_MIRROR)
            }.apply { tag = "mirror" },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        secondaryActions.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_action_app_window), pal.chipBg, pal.inkPrimary, pal.border, bold = false) {
                RemoteAppPickerDialog(this, host, port, title, onLaunched = { renderDeviceWorkspace(device) }, onFavoritesChanged = { renderDeviceWorkspace(device) }).show()
            }.apply { tag = "apps" },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        panel.addView(secondaryActions, tightCardMargins())
        deviceDetail.addView(panel, cardMargins())

        // Device Tools Card (2-per-row)
        val tools = buildSectionCard(pal, getString(R.string.cast_device_tools), getString(R.string.cast_device_tools_hint))
        deviceDetail.addView(tools, cardMargins())
        val background = BackgroundDevicePool.snapshot(host, port)
        val backgroundLabel = when (background?.state) {
            BackgroundDevicePool.State.ONLINE -> R.string.background_online
            BackgroundDevicePool.State.CONNECTING -> R.string.background_connecting
            BackgroundDevicePool.State.FAILED -> R.string.background_failed
            BackgroundDevicePool.State.OFFLINE -> R.string.background_offline
            null -> R.string.background_connect
        }
        val toolRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val isOnline = background?.state == BackgroundDevicePool.State.ONLINE
        toolRow.addView(
            OpalCastTheme.buildPillButton(this, getString(backgroundLabel), pal.chipBg, pal.inkPrimary, pal.border, bold = false) {
                if (!BackgroundDevicePool.toggle(this, host, port, title)) {
                    Toast.makeText(this, getString(R.string.background_limit), Toast.LENGTH_SHORT).show()
                }
            }.apply { tag = "background" },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (isOnline) marginEnd = dp(8)
            },
        )
        if (isOnline) {
            toolRow.addView(
                OpalCastTheme.buildPillButton(this, getString(R.string.remote_files_title), pal.secondarySoft, pal.secondaryAccent, pal.secondaryAccent) {
                    val fingerprint = BackgroundDevicePool.fingerprint(host, port) ?: return@buildPillButton
                    startActivity(Intent(this, RemoteFilesActivity::class.java).apply {
                        putExtra("host", host); putExtra("port", port); putExtra("name", title)
                        putExtra("fingerprint", fingerprint)
                        data = android.net.Uri.parse("opalcast-files://device/$fingerprint")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                    })
                }.apply { tag = "files" },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        tools.addView(toolRow, tightCardMargins())

        // Recent Apps Card (2-column grid)
        val apps = if (usbForward) emptyList() else ReceiverPrefs.getWorkspaceApps(this, host, port)
        val appPanel = buildSectionCard(pal, getString(R.string.workspace_recent_apps), getString(R.string.workspace_recent_apps_hint))
        if (apps.isEmpty()) {
            appPanel.addView(TextView(this).apply {
                text = getString(R.string.workspace_no_recent_apps)
                setTextColor(pal.inkMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }, tightCardMargins())
        } else {
            val capped = apps.take(16)
            var appRow: LinearLayout? = null
            capped.forEachIndexed { idx, app ->
                val favorite = ReceiverPrefs.isWorkspaceFavorite(this, host, port, app.appKey)
                if (idx % 2 == 0 || appRow == null) {
                    appRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        weightSum = 2f
                    }
                    appPanel.addView(appRow, tightCardMargins())
                }
                val btn = OpalCastTheme.buildPillButton(this, (if (favorite) "★ " else "") + app.label, pal.bgElevated, pal.inkPrimary, pal.border, bold = false) {
                    RemoteAppPickerDialog(this, host, port, title, onLaunched = { renderDeviceWorkspace(device) }, quickLaunchAppKey = app.appKey).show()
                }.apply {
                    tag = "app:" + app.appKey
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                appRow?.addView(
                    btn,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx % 2 == 0) marginEnd = dp(8)
                    },
                )
            }
        }
        deviceDetail.addView(appPanel, cardMargins())
        if (oldFocus != null && !deviceDetail.isInTouchMode) {
            (deviceDetail.findViewWithTag<View>(oldFocus) ?: deviceDetail.findViewWithTag<View>("cast"))?.requestFocus()
        }
    }

    private fun navigateWorkspaceBack(): Boolean {
        if (workspacePage == 0 && selectedDevice != null) {
            selectedDevice = null
            selectPage(0)
            val tag = returnFocusTag
            if (tag != null && !rootScroll.isInTouchMode) rootScroll.findViewWithTag<View>(tag)?.requestFocus()
            rootScroll.scrollTo(0, deviceListScrollY)
            return true
        } else if (workspacePage != 0) selectPage(0)
        else return false
        rootScroll.scrollTo(0, 0)
        return true
    }

    // Register only while an internal back destination exists. At the root,
    // let the platform handle launcher/task back navigation normally.
    private fun syncWorkspaceBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val needsCallback = workspacePage != 0 || selectedDevice != null
        if (needsCallback && workspaceBackCallback == null) {
            val callback = OnBackInvokedCallback { navigateWorkspaceBack() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            workspaceBackCallback = callback
        } else if (!needsCallback) {
            clearWorkspaceBackCallback()
        }
    }

    private fun clearWorkspaceBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (workspaceBackCallback as? OnBackInvokedCallback)?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
            workspaceBackCallback = null
        }
    }

    // Lint's GestureBackNavigation detector does not recognize per-activity
    // platform callback migration. API 33+ uses the registered callback above.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Legacy back dispatch for Android 5–12; API 33+ uses OnBackInvokedCallback")
    override fun onBackPressed() {
        if (!navigateWorkspaceBack()) super.onBackPressed()
    }

    override fun onDestroy() {
        CastUpdate.cancel(this)
        clearWorkspaceBackCallback()
        super.onDestroy()
    }

    private fun connectManual(displayMode: Int) {
        val parsed = ReceiverPolicy.parseHostPort(manualInput.text?.toString())
        if (parsed == null) {
            Toast.makeText(this, getString(R.string.home_invalid_ip_toast), Toast.LENGTH_SHORT).show()
            return
        }
        launchViewer(parsed.host, parsed.port, parsed.host, displayMode)
    }

    private fun openManualAppPicker() {
        val parsed = ReceiverPolicy.parseHostPort(manualInput.text?.toString())
        if (parsed == null) {
            Toast.makeText(this, getString(R.string.home_enter_ip_for_app_toast), Toast.LENGTH_SHORT).show()
            return
        }
        RemoteAppPickerDialog(this, parsed.host, parsed.port, parsed.host).show()
    }

    private fun launchViewer(host: String, port: Int, label: String, displayMode: Int) {
        startActivity(
            Intent(this, CastViewerActivity::class.java).apply {
                putExtra(CastViewerActivity.EXTRA_HOST, host)
                putExtra(CastViewerActivity.EXTRA_PORT, port)
                putExtra(CastViewerActivity.EXTRA_LABEL, label)
                putExtra(CastViewerActivity.EXTRA_INITIAL_DISPLAY_MODE, displayMode)
            },
        )
    }

    private fun rebuildUi() {
        val typed = manualInput.text?.toString().orEmpty()
        val scrollY = rootScroll.scrollY
        buildContent()
        rootScroll.post { rootScroll.scrollTo(0, scrollY) }
        if (typed.isNotEmpty()) {
            manualInput.setText(typed)
            manualInput.setSelection(typed.length)
        }
        refreshDiscoveryState()
    }

    private fun cardMargins(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        }

    private fun tightCardMargins(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(7)
        }

    private fun dp(v: Int): Int = OpalCastTheme.dp(this, v)
}
