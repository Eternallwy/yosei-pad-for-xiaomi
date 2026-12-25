package app.yosei.pad.ui

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.protocol.ConnectionProgress
import app.yosei.pad.protocol.DiscoveredMac
import app.yosei.pad.protocol.MacPreviewSnapshot
import app.yosei.pad.protocol.MacPreviewStore
import app.yosei.pad.protocol.SessionMode
import app.yosei.pad.protocol.SessionState
import app.yosei.pad.protocol.YoseiWire
import app.yosei.pad.tailnet.BuiltInTailnetManager
import kotlinx.coroutines.delay

/**
 * Unified Mac card item displayed on the Home "电脑" screen (§2).
 */
data class HomeMacCardModel(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val model: String,
    val networkStatus: String,
    val isPaired: Boolean,
    val pairedKeyB64: String? = null,
    val isOnline: Boolean = true,
    val isTailscale: Boolean = false
)

/**
 * Authentic Yosei iOS/iPadOS "电脑" Home Screen matching plates/01-home.png & plates/02-connect-session.png:
 * - Clean light iOS canvas with top-left circular Settings gear, top-right circular "+" Add Mac, bold "电脑" title
 * - Showcase Mac Card(s) with real last-session preview frame + play icon, Mac name, model & network status,
 *   Bronze capsule "连接" button + circular "⋯" liquid-glass menu (用作键盘 / 用作控制器 / Mac 设置… / 外出时… / 忽略这台 Mac…)
 * - In-place 3-step live timed connection checklist (§3) when connecting or starting Mac's screen!
 */
@Composable
fun HomeScreen(
    discoveredMacs: List<DiscoveredMac>,
    pairedMacs: List<PairedMac>,
    previews: Map<String, MacPreviewSnapshot>,
    sessionState: SessionState,
    preferences: PadPreferences,
    onOpenSettings: () -> Unit,
    onOpenBuiltInTailscale: () -> Unit = onOpenSettings,
    onConnect: (host: String, port: Int, name: String, mode: SessionMode) -> Unit,
    onCancelConnect: () -> Unit,
    onRefreshDiscovery: () -> Unit,
    onRemovePaired: (keyBase64: String) -> Unit
) {
    val palette = LocalYoseiPalette.current
    val isZh = preferences.language == AppLanguage.ZH

    var showAddMacDialog by remember { mutableStateOf(false) }
    var awayDialogMac by remember { mutableStateOf<HomeMacCardModel?>(null) }
    var activeMoreMenu by remember { mutableStateOf<Pair<HomeMacCardModel, Rect>?>(null) }
    var homeGlassBackdrop by remember { mutableStateOf<LiveBackdropSnapshot?>(null) }
    var dismissedErrorMessage by remember { mutableStateOf<String?>(null) }
    val rootView = LocalView.current
    val density = LocalDensity.current

    val activeErrorMsg = (sessionState as? SessionState.Error)?.message
    LaunchedEffect(activeErrorMsg) {
        if (activeErrorMsg == null) {
            dismissedErrorMessage = null
        } else if (dismissedErrorMessage != null && dismissedErrorMessage != activeErrorMsg) {
            dismissedErrorMessage = null
        }
    }

    fun captureHomeBackdrop(): LiveBackdropSnapshot? {
        return try {
            val vw = rootView.width
            val vh = rootView.height
            if (vw <= 0 || vh <= 0) return null
            val scale = 0.25f
            val bw = (vw * scale).roundToInt().coerceIn(240, 640)
            val bh = (vh * scale).roundToInt().coerceIn(150, 400)
            val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            val canvas = AndroidCanvas(bmp)
            canvas.scale(bw.toFloat() / vw.toFloat(), bh.toFloat() / vh.toFloat())
            rootView.draw(canvas)
            LiveBackdropSnapshot(bmp.asImageBitmap(), Rect(0f, 0f, vw.toFloat(), vh.toFloat()))
        } catch (_: Exception) {
            null
        }
    }

    // Merge Paired Macs + Discovered Macs cleanly without duplicates (preferring LAN/USB over Tailscale)
    val cards = remember(discoveredMacs, pairedMacs, isZh) {
        val list = mutableListOf<HomeMacCardModel>()
        val usedHosts = HashSet<String>()
        val usedNamesLower = HashSet<String>()
        val usedKeys = HashSet<String>()
        for (pm in pairedMacs) {
            val matchingDiscs = discoveredMacs.filter {
                (it.hostKeyBase64.isNotBlank() && it.hostKeyBase64 == pm.keyBase64) ||
                    it.name.equals(pm.name, ignoreCase = true) ||
                    it.host == pm.host ||
                    (pm.tailscaleHost.isNotBlank() && it.host == pm.tailscaleHost)
            }
            val disc = matchingDiscs.firstOrNull { !it.source.equals("Tailscale", ignoreCase = true) }
                ?: matchingDiscs.firstOrNull()
            val host = disc?.host ?: pm.host
            val port = disc?.port ?: pm.port
            val netStatus = when {
                disc != null && disc.source.contains("USB", ignoreCase = true) -> if (isZh) "USB / 本地连接" else "USB / Local"
                disc != null && disc.source.equals("Tailscale", ignoreCase = true) -> "Tailscale"
                disc != null -> if (isZh) "在此网络上" else "On this network"
                BuiltInTailnetManager.isTailscaleAddress(host) -> "Tailscale"
                else -> if (isZh) "已配对" else "Paired"
            }
            val isTs = (disc != null && disc.source.equals("Tailscale", ignoreCase = true)) ||
                BuiltInTailnetManager.isTailscaleAddress(host)
            val isOffline = disc != null && disc.model.contains("离线")
            usedKeys.add(pm.keyBase64)
            usedHosts.add("$host:$port")
            if (pm.host.isNotBlank()) usedHosts.add("${pm.host}:${pm.port}")
            if (pm.tailscaleHost.isNotBlank()) usedHosts.add("${pm.tailscaleHost}:${pm.port}")
            for (md in matchingDiscs) {
                usedHosts.add("${md.host}:${md.port}")
            }
            usedNamesLower.add(pm.name.lowercase())
            list.add(
                HomeMacCardModel(
                    id = pm.keyBase64,
                    name = pm.name,
                    host = host,
                    port = port,
                    model = disc?.model?.ifBlank { pm.model } ?: pm.model.ifBlank { "Mac" },
                    networkStatus = netStatus,
                    isPaired = true,
                    pairedKeyB64 = pm.keyBase64,
                    isOnline = !isOffline,
                    isTailscale = isTs
                )
            )
        }
        for (dm in discoveredMacs) {
            if ("${dm.host}:${dm.port}" in usedHosts) continue
            if (dm.hostKeyBase64.isNotBlank() && dm.hostKeyBase64 in usedKeys) continue
            if (dm.name.lowercase() in usedNamesLower && dm.source.equals("Tailscale", ignoreCase = true)) continue
            val isTs = dm.source.equals("Tailscale", ignoreCase = true) || BuiltInTailnetManager.isTailscaleAddress(dm.host)
            val isOffline = dm.model.contains("离线")
            val netStatus = when {
                dm.source.contains("USB", ignoreCase = true) -> if (isZh) "USB / 本地" else "USB / Local"
                isTs -> "Tailscale"
                else -> if (isZh) "在此网络上" else "On this network"
            }
            list.add(
                HomeMacCardModel(
                    id = dm.id,
                    name = dm.name,
                    host = dm.host,
                    port = dm.port,
                    model = dm.model.ifBlank { "Mac" },
                    networkStatus = netStatus,
                    isPaired = false,
                    isOnline = !isOffline,
                    isTailscale = isTs
                )
            )
        }
        list.sortedWith(
            compareByDescending<HomeMacCardModel> { it.isPaired && it.isOnline }
                .thenByDescending { it.isOnline }
                .thenByDescending { !it.isTailscale }
        )
    }

    // Active connection progress (either Connecting or Connected waiting for 1st frame in Desktop mode)
    val activeProgress: ConnectionProgress? = when (sessionState) {
        is SessionState.Connecting -> sessionState.progress
        is SessionState.Connected -> if (!sessionState.firstFrameReceived && sessionState.sessionMode == SessionMode.DESKTOP) {
            sessionState.progress
        } else null
        else -> null
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val screenHeightDp = maxHeight.value
        val screenWidthDp = maxWidth.value
        val compactHeader = screenHeightDp < 620f
        val horizPad = if (screenWidthDp < 520f) 18.dp else 28.dp
        val vertPad = if (compactHeader) 12.dp else 18.dp
        val onlineCount = remember(cards) { cards.count { it.isOnline } }
        val visibleError = activeErrorMsg?.takeIf { it != dismissedErrorMessage }

        YoseiAmbientBackdrop()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = horizPad, vertical = vertPad)
        ) {
            // Fixed minimal top action bar (iPadOS style)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularIconBtn(onClick = onOpenSettings) {
                    Icon(
                        imageVector = YoseiIcons.SettingsGear,
                        contentDescription = if (isZh) "设置" else "Settings",
                        tint = palette.textPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                if (compactHeader) {
                    Spacer(Modifier.width(14.dp))
                    Text(
                        text = if (isZh) "电脑" else "Computers",
                        color = palette.textPrimary,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = if (cards.size >= 2) {
                            if (isZh) "$onlineCount 在线 · 共 ${cards.size} 台" else "$onlineCount online · ${cards.size} Macs"
                        } else {
                            LocalYoseiStrings.current.appTitle
                        },
                        color = palette.textSecondary,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.weight(1f))

                CircularIconBtn(onClick = onRefreshDiscovery) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = if (isZh) "刷新" else "Refresh",
                        tint = palette.textSecondary,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                CircularIconBtn(onClick = { showAddMacDialog = true }) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = if (isZh) "添加 Mac" else "Add Mac",
                        tint = palette.textPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(Modifier.height(if (compactHeader) 8.dp else 6.dp))

            // Adaptive Mac Cards Area:
            // - 1–2 Macs on wide screens: centered Showcase cards dynamically sized to NEVER clip
            // - 3+ Macs (or 2 on narrow/portrait): LazyVerticalGrid with scrollable Large Title & zero occlusion
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                val layoutMetrics = remember(maxWidth, maxHeight, cards.size, activeProgress != null) {
                    PadUiLogic.computeHomeCardLayout(
                        availableWidthDp = maxWidth.value,
                        availableHeightDp = maxHeight.value,
                        cardCount = cards.size,
                        isConnecting = activeProgress != null
                    )
                }

                if (cards.isEmpty()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (!compactHeader) {
                            HomeLargeTitleHeader(isZh, cards.size, onlineCount)
                            Spacer(Modifier.height(10.dp))
                        }
                        if (visibleError != null) {
                            HomeErrorBanner(visibleError, isZh) { dismissedErrorMessage = visibleError }
                            Spacer(Modifier.height(12.dp))
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center
                        ) {
                            EmptyMacsShowcase(
                                isZh = isZh,
                                onAddMac = { showAddMacDialog = true },
                                onRefresh = onRefreshDiscovery
                            )
                        }
                    }
                } else if (layoutMetrics.useGrid) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(layoutMetrics.columns),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp, start = 4.dp, end = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        if (!compactHeader) {
                            item(key = "home-header", span = { GridItemSpan(maxLineSpan) }) {
                                HomeLargeTitleHeader(isZh, cards.size, onlineCount)
                            }
                        }
                        if (visibleError != null) {
                            item(key = "home-error", span = { GridItemSpan(maxLineSpan) }) {
                                HomeErrorBanner(visibleError, isZh) { dismissedErrorMessage = visibleError }
                            }
                        }
                        items(cards, key = { it.id }) { card ->
                            val isThisConnecting = activeProgress != null &&
                                (activeProgress.hostAddress == card.host || activeProgress.hostName == card.name)
                            val preview = if (preferences.showMacPreview) {
                                previews[card.id] ?: previews[card.host]
                            } else null

                            MacShowcaseCard(
                                card = card,
                                preview = preview,
                                isZh = isZh,
                                compact = true,
                                previewHeight = layoutMetrics.previewHeightDp.dp,
                                connectingProgress = if (isThisConnecting) activeProgress else null,
                                onConnectDesktop = { onConnect(card.host, card.port, card.name, SessionMode.DESKTOP) },
                                onOpenMoreMenu = { anchorBounds ->
                                    homeGlassBackdrop = captureHomeBackdrop()
                                    activeMoreMenu = card to anchorBounds
                                },
                                onCancelConnect = onCancelConnect,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (!compactHeader) {
                            HomeLargeTitleHeader(isZh, cards.size, onlineCount)
                            Spacer(Modifier.height(10.dp))
                        }
                        if (visibleError != null) {
                            HomeErrorBanner(visibleError, isZh) { dismissedErrorMessage = visibleError }
                            Spacer(Modifier.height(10.dp))
                        }
                        val showcaseScroll = rememberScrollState()
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .verticalScroll(showcaseScroll),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp, horizontal = 8.dp)
                            ) {
                                cards.forEach { card ->
                                    val isThisConnecting = activeProgress != null &&
                                        (activeProgress.hostAddress == card.host || activeProgress.hostName == card.name)
                                    val preview = if (preferences.showMacPreview) {
                                        previews[card.id] ?: previews[card.host]
                                    } else null

                                    MacShowcaseCard(
                                        card = card,
                                        preview = preview,
                                        isZh = isZh,
                                        compact = false,
                                        previewHeight = layoutMetrics.previewHeightDp.dp,
                                        connectingProgress = if (isThisConnecting) activeProgress else null,
                                        onConnectDesktop = { onConnect(card.host, card.port, card.name, SessionMode.DESKTOP) },
                                        onOpenMoreMenu = { anchorBounds ->
                                            homeGlassBackdrop = captureHomeBackdrop()
                                            activeMoreMenu = card to anchorBounds
                                        },
                                        onCancelConnect = onCancelConnect,
                                        modifier = Modifier.width(layoutMetrics.cardWidthDp.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // §2.3 True iOS 26 Liquid Glass Floating "更多" Menu with live refracted backdrop of the Home card!
        activeMoreMenu?.let { (menuCard, anchor) ->
            BackHandler { activeMoreMenu = null }
            val menuW = with(density) { 244.dp.toPx() }
            val menuH = with(density) { (if (menuCard.isPaired) 256.dp else 208.dp).toPx() }
            val gapPx = with(density) { 12.dp.toPx() }
            val (leftPx, topPx) = PadUiLogic.clampPopoverOffset(
                anchorRight = anchor.right,
                anchorTop = anchor.top,
                menuW = menuW,
                menuH = menuH,
                screenW = rootView.width.toFloat(),
                screenH = rootView.height.toFloat(),
                gapPx = gapPx
            )

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { activeMoreMenu = null }
                    )
            ) {
                LiquidGlassSurface(
                    cornerRadius = 26.dp,
                    backdrop = homeGlassBackdrop,
                    blurRadius = 24.dp,
                    tintAlpha = if (palette.isDark) 0.50f else 0.52f,
                    refractionPx = 16f,
                    dispersionPx = 2.4f,
                    shadowElevation = 24.dp,
                    modifier = Modifier
                        .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
                        .width(244.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {}
                        )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        GlassMenuActionRow(
                            icon = YoseiIcons.Keyboard,
                            label = if (isZh) "用作键盘" else "Use as Keyboard",
                            tint = palette.textPrimary
                        ) {
                            activeMoreMenu = null
                            onConnect(menuCard.host, menuCard.port, menuCard.name, SessionMode.KEYS_ONLY)
                        }
                        GlassMenuActionRow(
                            icon = YoseiIcons.Gamepad,
                            label = if (isZh) "用作控制器" else "Use as Controller",
                            tint = palette.textPrimary
                        ) {
                            activeMoreMenu = null
                            onConnect(menuCard.host, menuCard.port, menuCard.name, SessionMode.CONTROLLER_ONLY)
                        }
                        HorizontalDivider(
                            color = palette.textPrimary.copy(alpha = 0.08f),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp)
                        )
                        GlassMenuActionRow(
                            icon = YoseiIcons.SettingsGear,
                            label = if (isZh) "Mac 设置…" else "Mac Settings…",
                            tint = palette.textPrimary
                        ) {
                            activeMoreMenu = null
                            onOpenSettings()
                        }
                        GlassMenuActionRow(
                            icon = YoseiIcons.Globe,
                            label = if (isZh) "外出时…" else "Away from Home…",
                            tint = palette.textPrimary
                        ) {
                            activeMoreMenu = null
                            onOpenBuiltInTailscale()
                        }
                        if (menuCard.isPaired) {
                            GlassMenuActionRow(
                                icon = Icons.Rounded.Delete,
                                label = if (isZh) "忽略这台 Mac…" else "Forget This Mac…",
                                tint = palette.danger
                            ) {
                                activeMoreMenu = null
                                menuCard.pairedKeyB64?.let(onRemovePaired)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddMacDialog) {
        AddMacDialog(
            discoveredMacs = discoveredMacs,
            isZh = isZh,
            onDismiss = { showAddMacDialog = false },
            onConnect = { host, port, name, mode ->
                showAddMacDialog = false
                onConnect(host, port, name, mode)
            }
        )
    }

    awayDialogMac?.let { mac ->
        AwayTailscaleDialog(
            mac = mac,
            isZh = isZh,
            onDismiss = { awayDialogMac = null },
            onConnectDirect = { ip, port ->
                awayDialogMac = null
                onConnect(ip, port, mac.name, SessionMode.DESKTOP)
            }
        )
    }
}

@Composable
private fun HomeLargeTitleHeader(
    isZh: Boolean,
    totalCount: Int,
    onlineCount: Int
) {
    val palette = LocalYoseiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        Text(
            text = if (isZh) "电脑" else "Computers",
            color = palette.textPrimary,
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = if (totalCount >= 2) {
                if (isZh) "$onlineCount 在线 · 共 $totalCount 台" else "$onlineCount online · $totalCount Macs"
            } else {
                LocalYoseiStrings.current.appTitle
            },
            color = palette.textSecondary,
            fontSize = 14.sp,
            modifier = Modifier.padding(bottom = 5.dp)
        )
    }
}

@Composable
private fun HomeErrorBanner(
    message: String,
    isZh: Boolean,
    onDismiss: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.danger.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, palette.danger.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = message,
                color = palette.danger,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = if (isZh) "关闭提示" else "Dismiss",
                    tint = palette.danger.copy(alpha = 0.8f),
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun GlassMenuActionRow(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(19.dp)
        )
        Text(
            text = label,
            color = tint,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun CircularIconBtn(
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    val palette = LocalYoseiPalette.current
    LiquidGlassSurface(
        isCircle = true,
        backdrop = null,
        tintAlpha = if (palette.isDark) 0.62f else 0.80f,
        shadowElevation = 12.dp,
        highlightAlpha = 0.85f,
        onClick = onClick,
        modifier = Modifier.size(42.dp)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
            content()
        }
    }
}

/**
 * Single Mac Card strictly reproducing plates/01-home.png & plates/02-connect-session.png.
 */
@Composable
private fun MacShowcaseCard(
    card: HomeMacCardModel,
    preview: MacPreviewSnapshot?,
    isZh: Boolean,
    compact: Boolean,
    previewHeight: Dp,
    connectingProgress: ConnectionProgress?,
    onConnectDesktop: () -> Unit,
    onOpenMoreMenu: (Rect) -> Unit,
    onCancelConnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    var moreBtnBounds by remember { mutableStateOf(Rect.Zero) }
    val animatedPreviewHeight by animateDpAsState(
        targetValue = previewHeight,
        animationSpec = tween(durationMillis = 180),
        label = "cardPreviewHeight"
    )
    val cardRadius = if (compact) 22.dp else 26.dp
    val innerPad = if (compact) 14.dp else 18.dp
    val previewRadius = if (compact) 14.dp else 18.dp
    val titleSize = if (compact) 17.5.sp else 23.sp
    val subtitleSize = if (compact) 11.5.sp else 13.sp
    val actionHeight = if (compact) 40.dp else 46.dp
    val playBtnSize = if (compact) 42.dp else 52.dp
    val playIconSize = if (compact) 24.dp else 30.dp
    val cardAlpha = if (card.isOnline || connectingProgress != null) 1f else 0.74f

    Surface(
        shape = RoundedCornerShape(cardRadius),
        color = palette.cardSurface,
        border = BorderStroke(
            width = 0.6.dp,
            color = if (palette.isDark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.055f)
        ),
        shadowElevation = 0.dp,
        modifier = modifier
            .alpha(cardAlpha)
            .iosSoftShadow(
                cornerRadius = cardRadius,
                elevation = if (compact) 10.dp else 14.dp,
                isDark = palette.isDark
            )
    ) {
        Column(
            modifier = Modifier.padding(innerPad),
            horizontalAlignment = if (compact) Alignment.Start else Alignment.CenterHorizontally
        ) {
            // Cover Preview Area (dynamically sized, never clipped)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(animatedPreviewHeight)
                    .clip(RoundedCornerShape(previewRadius))
                    .background(
                        Brush.verticalGradient(listOf(palette.coverTop, palette.coverBottom))
                    )
                    .clickable(enabled = connectingProgress == null, onClick = onConnectDesktop),
                contentAlignment = Alignment.Center
            ) {
                if (preview != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(if (compact) 8.dp else 12.dp)
                            .iosSoftShadow(cornerRadius = 10.dp, elevation = 8.dp, isDark = false)
                            .clip(RoundedCornerShape(10.dp))
                    ) {
                        Image(
                            bitmap = preview.bitmap.asImageBitmap(),
                            contentDescription = card.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.55f),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(if (compact) 8.dp else 10.dp)
                    ) {
                        Text(
                            text = MacPreviewStore.formatRelativeTime(preview.savedAtMs, isZh),
                            color = Color.White,
                            fontSize = 10.5.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                } else {
                    MacDesktopPreviewIllustration(
                        accent = palette.accent,
                        modifier = Modifier
                            .fillMaxWidth(0.76f)
                            .fillMaxHeight(0.78f)
                    )
                }

                // Network / Online status pill in top-right corner of preview (never covers macOS traffic lights)
                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = if (card.isOnline) 0.46f else 0.36f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(if (compact) 8.dp else 10.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.5.dp)
                                .clip(CircleShape)
                                .background(
                                    if (card.isOnline) palette.success else Color.White.copy(alpha = 0.50f)
                                )
                        )
                        Text(
                            text = when {
                                !card.isOnline -> if (isZh) "离线" else "Offline"
                                card.isTailscale -> "Tailscale"
                                else -> card.networkStatus
                            },
                            color = Color.White,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Centered translucent Play button overlay (when idle)
                if (connectingProgress == null) {
                    Box(
                        modifier = Modifier
                            .size(playBtnSize)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.38f))
                            .border(1.dp, Color.White.copy(alpha = 0.45f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Connect",
                            tint = Color.White,
                            modifier = Modifier.size(playIconSize)
                        )
                    }
                }
            }

            Spacer(Modifier.height(if (compact) 10.dp else 14.dp))

            // Bold Mac Name
            Text(
                text = card.name,
                color = palette.textPrimary,
                fontSize = titleSize,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = if (compact) TextAlign.Start else TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(2.dp))

            // Subtitle: Model / Host · Network status
            val subtitleText = when {
                connectingProgress != null ->
                    if (isZh) "正在通过此网络连接…" else "Connecting over this network…"
                card.isTailscale && card.host.isNotBlank() ->
                    "${card.host} · ${if (card.isOnline) (if (isZh) "在线" else "Online") else (if (isZh) "离线" else "Offline")}"
                else ->
                    "${card.model} · ${card.networkStatus}"
            }
            Text(
                text = subtitleText,
                color = palette.textSecondary,
                fontSize = subtitleSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = if (compact) TextAlign.Start else TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(if (compact) 12.dp else 14.dp))

            if (connectingProgress == null) {
                // Idle action row: Bronze capsule "连接" + circular "⋯" menu
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(actionHeight)
                            .iosSoftShadow(
                                isCircle = true,
                                elevation = if (compact) 8.dp else 12.dp,
                                isDark = palette.isDark,
                                shadowColor = palette.accent,
                                alphaOverride = if (palette.isDark) 0.28f else 0.22f
                            )
                            .clip(CircleShape)
                            .background(if (card.isOnline) palette.accent else palette.accent.copy(alpha = 0.65f))
                            .clickable(onClick = onConnectDesktop),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isZh) "连接" else "Connect",
                            color = palette.accentOnFill,
                            fontSize = if (compact) 14.sp else 15.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    LiquidGlassSurface(
                        isCircle = true,
                        backdrop = null,
                        tintAlpha = if (palette.isDark) 0.62f else 0.80f,
                        shadowElevation = if (compact) 8.dp else 12.dp,
                        highlightAlpha = 0.85f,
                        onClick = { onOpenMoreMenu(moreBtnBounds) },
                        modifier = Modifier
                            .size(actionHeight)
                            .onGloballyPositioned { coords ->
                                moreBtnBounds = coords.boundsInRoot()
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                            Icon(
                                imageVector = YoseiIcons.MoreHoriz,
                                contentDescription = if (isZh) "更多选项" else "More",
                                tint = palette.textPrimary,
                                modifier = Modifier.size(if (compact) 18.dp else 20.dp)
                            )
                        }
                    }
                }
            } else {
                // §3 Connecting state: Liquid Glass full-width "取消" button + 3-step live timed checklist
                LiquidGlassSurface(
                    cornerRadius = 22.dp,
                    backdrop = null,
                    tintAlpha = if (palette.isDark) 0.54f else 0.72f,
                    shadowElevation = 8.dp,
                    onClick = onCancelConnect,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(actionHeight)
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Text(
                            text = if (isZh) "取消" else "Cancel",
                            color = palette.textPrimary,
                            fontSize = if (compact) 14.sp else 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Spacer(Modifier.height(if (compact) 10.dp else 14.dp))

                ConnectionStepsChecklist(
                    progress = connectingProgress,
                    isZh = isZh
                )
            }
        }
    }
}

/**
 * §3 Live 3-step timed connection checklist:
 * 1. ✓ 已连接到 Mac   0.1 秒
 * 2. 🔒 已加密       0.0 秒
 * 3. ○ 正在启动 Mac 的屏幕… 1.8 秒
 */
@Composable
private fun ConnectionStepsChecklist(
    progress: ConnectionProgress,
    isZh: Boolean
) {
    val palette = LocalYoseiPalette.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(progress) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(100L)
        }
    }

    val step1Sec = (progress.connectedDoneMs ?: (nowMs - progress.startedAtMs).coerceAtLeast(0L)) / 1000.0
    val encMs = progress.encryptedDoneMs
    val step2Done = encMs != null
    val step2Sec = encMs?.let { it / 1000.0 }
    val screenMs = progress.screenStartAtMs
    val step3Active = screenMs != null
    val step3Sec = screenMs?.let { (nowMs - it).coerceAtLeast(0L) / 1000.0 }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        ChecklistRow(
            done = progress.connectedDoneMs != null,
            icon = "check",
            label = if (isZh) "已连接到 Mac" else "Connected to Mac",
            timeText = formatSec(step1Sec, isZh),
            accent = palette.accent,
            textColor = if (progress.connectedDoneMs != null) palette.textSecondary else palette.textPrimary
        )
        ChecklistRow(
            done = step2Done,
            icon = "lock",
            label = if (isZh) "已加密" else "Encrypted",
            timeText = step2Sec?.let { formatSec(it, isZh) } ?: "",
            accent = palette.accent,
            textColor = if (step2Done) palette.textSecondary else palette.textSecondary.copy(alpha = 0.6f)
        )
        ChecklistRow(
            done = false,
            icon = "screen",
            label = when (progress.sessionMode) {
                SessionMode.DESKTOP -> if (isZh) "正在启动 Mac 的屏幕…" else "Starting Mac's screen…"
                SessionMode.KEYS_ONLY -> if (isZh) "正在准备键盘与触控板…" else "Starting Keyboard & Trackpad…"
                SessionMode.CONTROLLER_ONLY -> if (isZh) "正在连接控制器…" else "Connecting Controller…"
            },
            timeText = step3Sec?.let { formatSec(it, isZh) } ?: "",
            accent = palette.accent,
            textColor = if (step3Active) palette.textPrimary else palette.textSecondary.copy(alpha = 0.55f),
            inProgress = step3Active
        )
    }
}

private fun formatSec(sec: Double, isZh: Boolean): String =
    if (isZh) "${"%.1f".format(sec)} 秒" else "${"%.1f".format(sec)}s"

@Composable
private fun ChecklistRow(
    done: Boolean,
    icon: String,
    label: String,
    timeText: String,
    accent: Color,
    textColor: Color,
    inProgress: Boolean = false
) {
    val palette = LocalYoseiPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(if (done) accent else Color.Transparent)
                .border(
                    width = 1.5.dp,
                    color = if (done) accent else palette.textSecondary.copy(alpha = 0.45f),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (done) {
                Icon(
                    imageVector = if (icon == "lock") Icons.Rounded.Lock else Icons.Rounded.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(12.dp)
                )
            } else if (inProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 1.8.dp,
                    color = accent
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            color = textColor,
            fontSize = 14.sp,
            fontWeight = if (inProgress) FontWeight.Medium else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        if (timeText.isNotEmpty()) {
            Text(
                text = timeText,
                color = palette.textSecondary,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
fun MacDesktopPreviewIllustration(
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color.White.copy(alpha = 0.96f),
        shadowElevation = 0.dp,
        modifier = modifier.iosSoftShadow(cornerRadius = 14.dp, elevation = 10.dp, isDark = false)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Subtle macOS title bar with traffic lights
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(accent.copy(alpha = 0.14f))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFFFF5F56)))
                Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFFFFBD2E)))
                Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFF27C93F)))
            }
            // Inner split window blocks
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(0.32f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFFF0EFEA))
                )
                Column(
                    modifier = Modifier
                        .weight(0.68f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(0.45f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(accent.copy(alpha = 0.18f))
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(0.55f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFFF4F4F6))
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyMacsShowcase(
    isZh: Boolean,
    onAddMac: () -> Unit,
    onRefresh: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Surface(
        shape = RoundedCornerShape(26.dp),
        color = palette.cardSurface,
        border = BorderStroke(1.dp, palette.borderSubtle),
        modifier = Modifier.width(440.dp)
    ) {
        Column(
            modifier = Modifier.padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (isZh) "正在查找附近的 Mac…" else "Looking for nearby Macs…",
                color = palette.textPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = if (isZh) "请确保 Mac 上已打开 Yosei，并与平板处于同一局域网、USB 桥接或 Tailscale 网络。"
                else "Make sure Yosei is open on your Mac on the same Wi-Fi, USB bridge, or Tailscale.",
                color = palette.textSecondary,
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onRefresh, shape = CircleShape) {
                    Text(if (isZh) "重新扫描" else "Scan Again", color = palette.textPrimary)
                }
                Button(
                    onClick = onAddMac,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White)
                ) {
                    Text(if (isZh) "手动添加 Mac" else "Add Mac Manually")
                }
            }
        }
    }
}

@Composable
private fun AddMacDialog(
    discoveredMacs: List<DiscoveredMac>,
    isZh: Boolean,
    onDismiss: () -> Unit,
    onConnect: (host: String, port: Int, name: String, mode: SessionMode) -> Unit
) {
    val palette = LocalYoseiPalette.current
    var host by remember { mutableStateOf("10.0.2.2") }
    var port by remember { mutableStateOf(YoseiWire.DEFAULT_PORT.toString()) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = palette.surfaceElevated,
            border = BorderStroke(1.dp, palette.borderSubtle),
            modifier = Modifier.width(460.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (isZh) "添加 Mac" else "Add Mac",
                        color = palette.textPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close",
                        tint = palette.textSecondary,
                        modifier = Modifier.clickable(onClick = onDismiss)
                    )
                }

                if (discoveredMacs.isNotEmpty()) {
                    Text(
                        text = if (isZh) "此网络上的 Mac" else "Macs on this network",
                        color = palette.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    discoveredMacs.forEach { mac ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = palette.bgBase,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onConnect(mac.host, mac.port, mac.name, SessionMode.DESKTOP) }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(mac.name, color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    Text("${mac.host}:${mac.port} · ${mac.model}", color = palette.textSecondary, fontSize = 11.sp)
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(if (isZh) "连接" else "Connect", color = palette.accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    Icon(YoseiIcons.ChevronRight, contentDescription = null, tint = palette.accent, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = palette.borderSubtle)
                }

                Text(
                    text = if (isZh) "通过 IP 或 Tailscale 地址连接" else "Connect by IP or Tailscale address",
                    color = palette.textSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        singleLine = true,
                        label = { Text("IP / Tailscale") },
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = palette.accent,
                            unfocusedBorderColor = palette.borderSubtle
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit).take(5) },
                        singleLine = true,
                        label = { Text(if (isZh) "端口" else "Port") },
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = palette.accent,
                            unfocusedBorderColor = palette.borderSubtle
                        ),
                        modifier = Modifier.width(96.dp)
                    )
                }

                Button(
                    onClick = {
                        val h = host.trim()
                        if (h.isNotEmpty()) {
                            onConnect(h, port.toIntOrNull() ?: YoseiWire.DEFAULT_PORT, h, SessionMode.DESKTOP)
                        }
                    },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                    modifier = Modifier.fillMaxWidth().height(46.dp)
                ) {
                    Text(if (isZh) "连接" else "Connect", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun AwayTailscaleDialog(
    mac: HomeMacCardModel,
    isZh: Boolean,
    onDismiss: () -> Unit,
    onConnectDirect: (String, Int) -> Unit
) {
    val palette = LocalYoseiPalette.current
    var ip by remember { mutableStateOf(mac.host) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = palette.surfaceElevated,
            border = BorderStroke(1.dp, palette.borderSubtle),
            modifier = Modifier.width(430.dp)
        ) {
            Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = if (isZh) "外出时连接 · ${mac.name}" else "Away from Home · ${mac.name}",
                    color = palette.textPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (isZh) "离开本地 Wi-Fi 时，可通过 Tailscale (100.x.x.x) 或内网穿透地址安全端对端直连这台 Mac。"
                    else "Away from local Wi-Fi, connect end-to-end encrypted via Tailscale (100.x.x.x) or direct VPN IP.",
                    color = palette.textSecondary,
                    fontSize = 13.sp
                )
                OutlinedTextField(
                    value = ip,
                    onValueChange = { ip = it },
                    singleLine = true,
                    label = { Text("Tailscale / VPN IP") },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = onDismiss, shape = CircleShape) {
                        Text(if (isZh) "取消" else "Cancel", color = palette.textPrimary)
                    }
                    Spacer(Modifier.width(10.dp))
                    Button(
                        onClick = { if (ip.isNotBlank()) onConnectDirect(ip.trim(), mac.port) },
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White)
                    ) {
                        Text(if (isZh) "连接" else "Connect")
                    }
                }
            }
        }
    }
}
