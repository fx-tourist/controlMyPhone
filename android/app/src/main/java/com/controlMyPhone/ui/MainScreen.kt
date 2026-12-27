package com.controlMyPhone.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.controlMyPhone.BuildConfig
import com.controlMyPhone.R
import com.controlMyPhone.data.LogItem
import com.controlMyPhone.data.LogLevel
import com.controlMyPhone.network.ConnectionState
import com.controlMyPhone.ui.theme.BorderLight
import com.controlMyPhone.ui.theme.ErrorBg
import com.controlMyPhone.ui.theme.ErrorRed
import com.controlMyPhone.ui.theme.PrimaryBlue
import com.controlMyPhone.ui.theme.PureWhite
import com.controlMyPhone.ui.theme.SuccessBg
import com.controlMyPhone.ui.theme.SuccessGreen
import com.controlMyPhone.ui.theme.SurfaceLight
import com.controlMyPhone.ui.theme.SurfaceVariantLight
import com.controlMyPhone.ui.theme.TextMuted
import com.controlMyPhone.ui.theme.TextPrimary
import com.controlMyPhone.ui.theme.TextSecondary
import com.controlMyPhone.ui.theme.WarningBg
import com.controlMyPhone.ui.theme.WarningYellow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

@Composable
fun MainScreen(
    viewModel: MainViewModel,
    openSettingsRequested: Boolean = false,
    onSettingsRequestConsumed: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsState()

    val pagerState = rememberPagerState(pageCount = { 3 })
    val coroutineScope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var showSettingsDialog by remember { mutableStateOf(false) }

    LaunchedEffect(openSettingsRequested) {
        if (openSettingsRequested) {
            showSettingsDialog = true
            onSettingsRequestConsumed()
        }
    }

    if (showSettingsDialog) {
        SettingsDialog(
            uiState = uiState,
            viewModel = viewModel,
            onDismiss = { showSettingsDialog = false }
        )
    }

    val update = uiState.availableUpdate
    if (uiState.showUpdateDialog && update != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissUpdateDialog,
            containerColor = PureWhite,
            shape = RoundedCornerShape(20.dp),
            title = { Text("发现新版本 v${update.versionName}") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("当前版本 v${BuildConfig.VERSION_NAME}，可前往官网下载更新。")
                    if (update.releaseNotes.isNotBlank()) Text(update.releaseNotes)
                    Text("下载后请按系统提示安装。", color = TextSecondary)
                    uiState.updateDownloadError?.let { Text(it, color = ErrorRed) }
                }
            },
            confirmButton = {
                Button(onClick = viewModel::openUpdateDownload) { Text("前往下载") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissUpdateDialog) { Text("稍后") }
            }
        )
    }

    uiState.authorizationRequest?.let { request ->
        var remaining by remember(request.requestId) { mutableStateOf(((request.expiresAtMs - System.currentTimeMillis()) / 1000).coerceAtLeast(0)) }
        LaunchedEffect(request.requestId) {
            while (remaining > 0) {
                delay(1000)
                remaining = ((request.expiresAtMs - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            }
        }
        AlertDialog(
            onDismissRequest = { viewModel.respondToAuthorization(false) },
            containerColor = PureWhite,
            shape = RoundedCornerShape(20.dp),
            title = { Text("${request.agentName} 请求首次授权") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("客户端：${uiState.clientName}")
                    Text("请核对下面的校验码是否与 Agent 显示的一致。")
                    Text(
                        request.displayCode,
                        style = MaterialTheme.typography.headlineLarge,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = PrimaryBlue
                    )
                    Text("允许后记住此设备，后续自动连接。Agent 操作仍需设备密码。", color = TextSecondary)
                    Text("${remaining} 秒后失效", style = MaterialTheme.typography.bodySmall, color = TextMuted)
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.respondToAuthorization(true) }, enabled = remaining > 0) { Text("一致，允许") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.respondToAuthorization(false) }) { Text("拒绝") }
            }
        )
    }

    Scaffold(
        containerColor = PureWhite,
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
                .background(PureWhite)
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { focusManager.clearFocus() })
                }
                .systemBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header (含右上角设置按钮)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(SurfaceVariantLight),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_phone_control),
                            contentDescription = null,
                            tint = PrimaryBlue,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary
                            )
                        )
                        Text(
                            text = "Android MCP 远程控制端 v${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary)
                        )
                    }
                }

                // 右上角设置图标按钮
                IconButton(
                    onClick = { showSettingsDialog = true },
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(SurfaceVariantLight)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_settings),
                        contentDescription = "设置",
                        tint = PrimaryBlue,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // Connection Status Banner
            ConnectionStatusCard(
                connectionState = uiState.connectionState,
                errorMessage = uiState.errorMessage
            )

            // 三个板块切换标签页（连接 / 权限 / 日志）
            TabSegmentBar(
                selectedIndex = pagerState.currentPage,
                onTabSelected = { page ->
                    coroutineScope.launch {
                        pagerState.animateScrollToPage(page, animationSpec = tween(220))
                    }
                }
            )

            // Pager Content
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 2,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(PureWhite)
                    .clipToBounds()
            ) { page ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PureWhite)
                ) {
                    when (page) {
                        0 -> PageConnection(
                            uiState = uiState,
                            viewModel = viewModel,
                            onGoToPermissions = {
                                coroutineScope.launch {
                                    pagerState.animateScrollToPage(1, animationSpec = tween(220))
                                }
                            }
                        )
                        1 -> PagePermissions(uiState = uiState, viewModel = viewModel)
                        2 -> PageLiveLogs(viewModel = viewModel)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsDialog(
    uiState: MainUiState,
    viewModel: MainViewModel,
    onDismiss: () -> Unit
) {
    var timeoutInput by remember { mutableStateOf(uiState.inactivityTimeoutMinutes.toString()) }
    var reconnectInput by remember { mutableStateOf(uiState.maxReconnectAttempts.toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PureWhite,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = "偏好设置",
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                SettingRowItem(
                    title = "显示 Agent 调用提示",
                    description = "显示 Agent 操作完成后的底部胶囊提示，默认开启"
                ) {
                    Switch(
                        checked = uiState.showAgentPrompts,
                        modifier = Modifier.semantics { contentDescription = "显示 Agent 调用提示" },
                        onCheckedChange = viewModel::toggleShowAgentPrompts,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = PureWhite,
                            checkedTrackColor = PrimaryBlue,
                            uncheckedThumbColor = PureWhite,
                            uncheckedTrackColor = SurfaceVariantLight,
                            uncheckedBorderColor = BorderLight
                        )
                    )
                }

                SettingRowItem(
                    title = "连接后自动开启免打扰",
                    description = if (uiState.autoDoNotDisturb && !uiState.isDoNotDisturbAccessGranted)
                        "需要系统免打扰授权；授权前不会更改系统状态"
                    else "连接成功后开启，断开时恢复；连接前已开启则保持原样，默认关闭"
                ) {
                    Switch(checked = uiState.autoDoNotDisturb,
                        modifier = Modifier.semantics { contentDescription = "连接后自动开启免打扰" },
                        onCheckedChange = viewModel::toggleAutoDoNotDisturb)
                }
                if (uiState.autoDoNotDisturb && !uiState.isDoNotDisturbAccessGranted) {
                    TextButton(onClick = viewModel::openDoNotDisturbSettings) { Text("授权免打扰访问") }
                }

                SettingRowItem(
                    title = "连接后保持屏幕唤醒",
                    description = "连接、重连和等待授权期间保持亮屏，断开后恢复系统熄屏策略，默认开启"
                ) {
                    Switch(checked = uiState.keepScreenAwake,
                        modifier = Modifier.semantics { contentDescription = "连接后保持屏幕唤醒" },
                        onCheckedChange = viewModel::toggleKeepScreenAwake)
                }

                // 1. Agent 获取组件时显示绿框（默认开启）
                SettingRowItem(
                    title = "Agent 获取组件时显示绿框",
                    description = "Agent 提取屏幕 UI 控件树时在屏幕上圈出绿框高亮（持续 1 秒）"
                ) {
                    Switch(
                        checked = uiState.showBoundsHighlight,
                        onCheckedChange = { viewModel.toggleShowBoundsHighlight(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = PureWhite,
                            checkedTrackColor = PrimaryBlue,
                            uncheckedThumbColor = PureWhite,
                            uncheckedTrackColor = SurfaceVariantLight,
                            uncheckedBorderColor = BorderLight
                        )
                    )
                }

                // 2. 熄屏保持连接（默认关闭）
                SettingRowItem(
                    title = "熄屏保持连接",
                    description = if (uiState.keepConnectedOnScreenOff) "设备熄屏后长连接在后台保持待命" else "设备熄屏后自动断开长连接（默认关闭，安全省电）"
                ) {
                    Switch(
                        checked = uiState.keepConnectedOnScreenOff,
                        onCheckedChange = { viewModel.toggleKeepConnectedOnScreenOff(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = PureWhite,
                            checkedTrackColor = PrimaryBlue,
                            uncheckedThumbColor = PureWhite,
                            uncheckedTrackColor = SurfaceVariantLight,
                            uncheckedBorderColor = BorderLight
                        )
                    )
                }

                // 3. Agent 空闲断开 (分钟, 0表示不断开)
                SettingRowItem(
                    title = "Agent 空闲断开 (min)",
                    description = "连续无 Agent 指令交互时的自动超时断开分钟数（输入 0 表示永不断开，默认 5min）"
                ) {
                    OutlinedTextField(
                        value = timeoutInput,
                        onValueChange = { input ->
                            val digits = input.filter { it.isDigit() }
                            timeoutInput = digits
                            val valInt = digits.toIntOrNull() ?: 0
                            viewModel.updateInactivityTimeoutMinutes(valInt)
                        },
                        modifier = Modifier.width(80.dp),
                        shape = RoundedCornerShape(10.dp),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = PrimaryBlue,
                            unfocusedBorderColor = BorderLight,
                            focusedContainerColor = PureWhite,
                            unfocusedContainerColor = PureWhite
                        )
                    )
                }

                // 4. 服务器重连次数 (次, 0表示不重连)
                SettingRowItem(
                    title = "服务器重连次数 (次)",
                    description = "网络意外中断时的自动尝试重连次数（输入 0 表示不自动重连，默认 3次）"
                ) {
                    OutlinedTextField(
                        value = reconnectInput,
                        onValueChange = { input ->
                            val digits = input.filter { it.isDigit() }
                            reconnectInput = digits
                            val valInt = digits.toIntOrNull() ?: 0
                            viewModel.updateMaxReconnectAttempts(valInt)
                        },
                        modifier = Modifier.width(80.dp),
                        shape = RoundedCornerShape(10.dp),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = PrimaryBlue,
                            unfocusedBorderColor = BorderLight,
                            focusedContainerColor = PureWhite,
                            unfocusedContainerColor = PureWhite
                        )
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "应用更新 · v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                    Text(uiState.updateStatus, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = viewModel::checkForUpdates,
                            enabled = !uiState.isCheckingForUpdate
                        ) {
                            Text(if (uiState.isCheckingForUpdate) "检查中…" else "检查更新")
                        }
                        TextButton(onClick = viewModel::openUpdateWebsite) { Text("访问官网") }
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp),
                border = ButtonDefaults.outlinedButtonBorder.copy(brush = androidx.compose.ui.graphics.SolidColor(PrimaryBlue))
            ) {
                Text(
                    text = "完成",
                    style = MaterialTheme.typography.labelMedium.copy(color = PrimaryBlue)
                )
            }
        }
    )
}

@Composable
private fun SettingRowItem(
    title: String,
    description: String,
    content: @Composable () -> Unit
) {
    var showInfoBubble by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                )
                Spacer(modifier = Modifier.width(6.dp))
                // 圆圈感叹号 (!), 点击显示说明气泡
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(if (showInfoBubble) PrimaryBlue else SurfaceVariantLight)
                        .clickable { showInfoBubble = !showInfoBubble },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "!",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            color = if (showInfoBubble) PureWhite else TextSecondary,
                            fontSize = 11.sp
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.width(10.dp))
            content()
        }

        // 说明气泡卡片 (点击 ! 图标后展开)
        AnimatedVisibility(visible = showInfoBubble) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(SurfaceVariantLight)
                    .padding(10.dp)
            ) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                )
            }
        }
    }
}

@Composable
private fun TabSegmentBar(
    selectedIndex: Int,
    onTabSelected: (Int) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceVariantLight)
            .padding(4.dp)
    ) {
        val animatedIndex by animateFloatAsState(
            targetValue = selectedIndex.toFloat(),
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow
            ),
            label = "tabSlider"
        )

        val tabWidthFraction = 1f / 3f

        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(tabWidthFraction)
                .graphicsLayer {
                    translationX = animatedIndex * size.width
                }
                .clip(RoundedCornerShape(9.dp))
                .background(PureWhite)
        )

        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            listOf("连接", "权限", "日志").forEachIndexed { index, title ->
                val isSelected = selectedIndex == index
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) PrimaryBlue else TextSecondary,
                    animationSpec = tween(150),
                    label = "tabText"
                )

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(9.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onTabSelected(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = textColor
                        )
                    )
                }
            }
        }
    }
}

// =========================================================================
// 第一板块：连接配置页面
// =========================================================================
@Composable
private fun PageConnection(
    uiState: MainUiState,
    viewModel: MainViewModel,
    onGoToPermissions: () -> Unit
) {
    val focusManager = LocalFocusManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PureWhite)
            .pointerInput(Unit) {
                detectTapGestures(onTap = { focusManager.clearFocus() })
            }
            .imePadding()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 无障碍权限开启提示或禁止提示 Card
        if (!uiState.isAccessibilityGranted) {
            Card(
                colors = CardDefaults.cardColors(containerColor = ErrorBg),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onGoToPermissions() }
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_warning),
                            contentDescription = null,
                            tint = ErrorRed,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "【禁止连接】未开启无障碍服务",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontWeight = FontWeight.Bold,
                                    color = ErrorRed
                                )
                            )
                            Text(
                                text = "应用无法获取控件或执行操控，请先前往【权限】板块开启授权",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    color = ErrorRed,
                                    fontSize = 11.sp
                                )
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onGoToPermissions,
                        shape = RoundedCornerShape(8.dp),
                        border = ButtonDefaults.outlinedButtonBorder.copy(brush = androidx.compose.ui.graphics.SolidColor(ErrorRed))
                    ) {
                        Text(
                            text = "去授权",
                            style = MaterialTheme.typography.labelSmall.copy(color = ErrorRed)
                        )
                    }
                }
            }
        }

        // Server Config Card
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceLight),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = stringResource(R.string.section_server_config),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                )

                // Server URL Input
                OutlinedTextField(
                    value = uiState.clientName,
                    onValueChange = viewModel::updateClientName,
                    label = { Text("客户端名称") },
                    supportingText = {
                        Text(uiState.clientNameError ?: if (uiState.isClientNameSaved) {
                            "名称已保存，连接时由服务器检查重名"
                        } else {
                            "Agent 通过此名称选择本机；名称不能重复"
                        })
                    },
                    isError = uiState.clientNameError != null,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )
                if (uiState.connectionState == ConnectionState.CONNECTED) {
                    TextButton(onClick = viewModel::saveConfigAndConnect) { Text("保存名称并重新连接") }
                } else {
                    TextButton(onClick = viewModel::saveClientName) { Text("保存名称") }
                }

                // Server URL Input
                OutlinedTextField(
                    value = uiState.serverUrl,
                    onValueChange = { viewModel.updateServerUrl(it) },
                    label = { Text(stringResource(R.string.label_server_url)) },
                    placeholder = { Text(stringResource(R.string.hint_server_url)) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PrimaryBlue,
                        unfocusedBorderColor = BorderLight,
                        focusedContainerColor = PureWhite,
                        unfocusedContainerColor = PureWhite
                    )
                )

                // Device Password Input
                OutlinedTextField(
                    value = uiState.devicePassword,
                    onValueChange = { viewModel.updateDevicePassword(it) },
                    label = { Text(stringResource(R.string.label_device_password)) },
                    placeholder = { Text(stringResource(R.string.hint_device_password)) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PrimaryBlue,
                        unfocusedBorderColor = BorderLight,
                        focusedContainerColor = PureWhite,
                        unfocusedContainerColor = PureWhite
                    ),
                    trailingIcon = {
                        Row(modifier = Modifier.padding(end = 4.dp)) {
                            OutlinedButton(
                                onClick = { viewModel.generateRandomPassword() },
                                shape = RoundedCornerShape(8.dp),
                                border = ButtonDefaults.outlinedButtonBorder.copy(brush = androidx.compose.ui.graphics.SolidColor(BorderLight))
                            ) {
                                Text(
                                    text = stringResource(R.string.btn_regenerate_pwd),
                                    style = MaterialTheme.typography.labelSmall.copy(color = PrimaryBlue)
                                )
                            }
                        }
                    }
                )

                if (uiState.connectionState == ConnectionState.WAITING_AUTHORIZATION) {
                    Text("等待 Agent 发起首次授权。收到提示后，请核对校验码并允许。", color = TextSecondary)
                }

                // Action Buttons
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (uiState.connectionState in setOf(ConnectionState.CONNECTED, ConnectionState.CONNECTING, ConnectionState.WAITING_AUTHORIZATION)) {
                        Button(
                            onClick = { viewModel.disconnectService() },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = ErrorRed)
                        ) {
                            Text(
                                text = when (uiState.connectionState) {
                                    ConnectionState.WAITING_AUTHORIZATION -> "取消等待"
                                    ConnectionState.CONNECTING -> "停止重连"
                                    else -> stringResource(R.string.btn_disconnect)
                                },
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                            )
                        }
                    } else {
                        Button(
                            onClick = { viewModel.saveConfigAndConnect() },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (uiState.isAccessibilityGranted) PrimaryBlue else Color.Gray
                            )
                        ) {
                            Text(
                                text = if (uiState.isAccessibilityGranted) stringResource(R.string.btn_connect) else "禁止连接 (未授权无障碍)",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                            )
                        }
                    }
                }
            }
        }

        // 控件抓取测试卡片：倒计时结束后采集当前界面并显示边框
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceLight),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
        ) {
            Row(
                modifier = Modifier
                    .padding(16.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "控件抓取调试测试",
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimary
                        )
                    )
                    Text(
                        text = "点击后倒计时 5 秒，请快速切到目标 App，5 秒后将自动抓取并高亮屏幕绿框",
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Button(
                    onClick = { viewModel.startUiTreeDebug() },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (viewModel.debugCountdown > 0) WarningYellow else PrimaryBlue
                    )
                ) {
                    Text(
                        text = if (viewModel.debugCountdown > 0) "${viewModel.debugCountdown}s..." else "测试抓取",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.Bold,
                            color = PureWhite
                        )
                    )
                }
            }
        }

        // ADB / Shell 指令调试卡片
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceLight),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "ADB / Shell 指令执行调试",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                )

                OutlinedTextField(
                    value = viewModel.shellDebugCommand,
                    onValueChange = { viewModel.shellDebugCommand = it },
                    label = { Text("要执行的 Shell 指令") },
                    placeholder = { Text("例如: pm list packages -3 或 getprop") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PrimaryBlue,
                        unfocusedBorderColor = BorderLight,
                        focusedContainerColor = PureWhite,
                        unfocusedContainerColor = PureWhite
                    )
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = viewModel.shellDebugUseRoot,
                            onCheckedChange = { viewModel.shellDebugUseRoot = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = PureWhite,
                                checkedTrackColor = PrimaryBlue,
                                uncheckedThumbColor = PureWhite,
                                uncheckedTrackColor = SurfaceVariantLight,
                                uncheckedBorderColor = BorderLight
                            )
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (viewModel.shellDebugUseRoot) "使用 Root (su) 提权" else "普通 Shell (sh)",
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                color = TextPrimary
                            )
                        )
                    }

                    Button(
                        onClick = { viewModel.runShellDebug() },
                        enabled = !viewModel.shellDebugRunning && viewModel.shellDebugCommand.isNotBlank(),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue)
                    ) {
                        Text(
                            text = if (viewModel.shellDebugRunning) "执行中..." else "执行指令",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = FontWeight.Bold,
                                color = PureWhite
                            )
                        )
                    }
                }

                // 执行输出结构展现 Box
                viewModel.shellDebugResult?.let { res ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(SurfaceVariantLight)
                            .padding(12.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "退出码 (exitCode): ${res.exitCode}",
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = FontWeight.Bold,
                                        color = if (res.exitCode == 0) SuccessGreen else ErrorRed
                                    )
                                )
                                Text(
                                    text = if (viewModel.shellDebugUseRoot) "su (Root)" else "sh (Shell)",
                                    style = MaterialTheme.typography.labelSmall.copy(color = TextSecondary)
                                )
                            }

                            if (res.stdout.isNotBlank()) {
                                Text(
                                    text = "[stdout]\n${res.stdout}",
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = TextPrimary
                                    )
                                )
                            }

                            if (res.stderr.isNotBlank()) {
                                Text(
                                    text = "[stderr]\n${res.stderr}",
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = ErrorRed
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

// =========================================================================
// 第二板块：权限中心页面
// =========================================================================
@Composable
private fun PagePermissions(
    uiState: MainUiState,
    viewModel: MainViewModel
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PureWhite)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "运行所需权限配置",
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary
            ),
            modifier = Modifier.padding(top = 4.dp)
        )

        // 1. 无障碍服务权限（必须）
        PermissionItemCard(
            title = stringResource(R.string.perm_accessibility),
            description = stringResource(R.string.perm_accessibility_desc),
            isGranted = uiState.isAccessibilityGranted,
            onGrantClick = { viewModel.openAccessibilitySettings() }
        )

        // 2. 后台打开应用 / 链式启动权限
        PermissionItemCard(
            title = stringResource(R.string.perm_background_start),
            description = stringResource(R.string.perm_background_start_desc),
            isGranted = uiState.isBackgroundStartGranted,
            onGrantClick = { viewModel.openBackgroundStartSettings() }
        )

        // 3. 应用列表获取权限
        PermissionItemCard(
            title = stringResource(R.string.perm_query_packages),
            description = stringResource(R.string.perm_query_packages_desc),
            isGranted = true,
            onGrantClick = { viewModel.openBackgroundStartSettings() }
        )

        // 4. 通知显示权限
        PermissionItemCard(
            title = stringResource(R.string.perm_notification),
            description = stringResource(R.string.perm_notification_desc),
            isGranted = uiState.isNotificationGranted,
            onGrantClick = { viewModel.openNotificationSettings() }
        )

        // 5. 悬浮窗 / 前台弹出权限
        PermissionItemCard(
            title = stringResource(R.string.perm_overlay),
            description = stringResource(R.string.perm_overlay_desc),
            isGranted = uiState.isOverlayGranted,
            onGrantClick = { viewModel.openOverlaySettings() }
        )

        // 6. 忽略电池优化
        PermissionItemCard(
            title = stringResource(R.string.perm_battery_opt),
            description = stringResource(R.string.perm_battery_opt_desc),
            isGranted = uiState.isBatteryOptIgnored,
            onGrantClick = { viewModel.openBatteryOptimizationSettings() }
        )

        // 7. Root 超级用户权限 (su)
        PermissionItemCard(
            title = "Root 超级用户权限 (su)",
            description = "允许 Agent 和 App 执行高级 ADB 指令与 Root 特权操作（仅适用于已 Root 设备，可选）",
            isGranted = uiState.isRootGranted,
            onGrantClick = { viewModel.requestRootPermission() }
        )

        Spacer(modifier = Modifier.height(16.dp))
    }
}

// =========================================================================
// 第三板块：详细运行日志页面
// =========================================================================
@Composable
private fun PageLiveLogs(
    viewModel: MainViewModel
) {
    val logs by viewModel.logs.collectAsState()
    val listState = rememberLazyListState()

    // 新日志到达时自动平滑置顶 (Index 0)
    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(0)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PureWhite),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "实时日志 (${logs.size})",
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
            )

            OutlinedButton(
                onClick = { viewModel.clearLogs() },
                shape = RoundedCornerShape(8.dp),
                border = ButtonDefaults.outlinedButtonBorder.copy(brush = androidx.compose.ui.graphics.SolidColor(BorderLight))
            ) {
                Text(
                    text = "清空日志",
                    style = MaterialTheme.typography.labelMedium.copy(color = TextSecondary)
                )
            }
        }

        if (logs.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(14.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "暂无日志记录",
                    style = MaterialTheme.typography.bodyMedium.copy(color = TextMuted)
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(14.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(14.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(logs, key = { it.id }) { item ->
                    LogItemCard(item)
                }
            }
        }
    }
}

@Composable
private fun LogItemCard(item: LogItem) {
    val (tagBg, tagText, tagLabel) = when (item.level) {
        LogLevel.INFO -> Triple(SurfaceVariantLight, TextSecondary, "INFO")
        LogLevel.COMMAND -> Triple(Color(0xFFEDE9FE), Color(0xFF6D28D9), "COMMAND")
        LogLevel.SUCCESS -> Triple(SuccessBg, SuccessGreen, "SUCCESS")
        LogLevel.ERROR -> Triple(ErrorBg, ErrorRed, "ERROR")
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = PureWhite),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderLight, RoundedCornerShape(10.dp))
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(tagBg)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = tagLabel,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.Bold,
                                color = tagText,
                                fontSize = 10.sp
                            )
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimary
                        )
                    )
                }

                Text(
                    text = item.timeStr,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = TextMuted,
                        fontSize = 10.sp
                    )
                )
            }

            if (!item.details.isNullOrBlank()) {
                Text(
                    text = item.details,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = TextSecondary,
                        fontSize = 11.sp
                    ),
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun ConnectionStatusCard(
    connectionState: ConnectionState,
    errorMessage: String?
) {
    val (statusBg, statusText, statusColor, statusLabel) = when (connectionState) {
        ConnectionState.CONNECTED -> Quadruple(SuccessBg, SuccessGreen, SuccessGreen, stringResource(R.string.status_connected))
        ConnectionState.CONNECTING -> Quadruple(WarningBg, WarningYellow, WarningYellow, stringResource(R.string.status_connecting))
        ConnectionState.WAITING_AUTHORIZATION -> Quadruple(WarningBg, WarningYellow, WarningYellow, "等待首次授权")
        ConnectionState.DISCONNECTED -> Quadruple(SurfaceVariantLight, TextSecondary, TextMuted, stringResource(R.string.status_disconnected))
        ConnectionState.AUTH_FAILED -> Quadruple(ErrorBg, ErrorRed, ErrorRed, "认证失败")
        ConnectionState.ERROR -> Quadruple(ErrorBg, ErrorRed, ErrorRed, "连接异常")
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = statusBg),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusColor)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "服务器连接状态: $statusLabel",
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.Bold,
                        color = statusText
                    )
                )
            }

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall.copy(color = ErrorRed),
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun PermissionItemCard(
    title: String,
    description: String,
    isGranted: Boolean,
    onGrantClick: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceLight),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderLight, RoundedCornerShape(14.dp))
    ) {
        Row(
            modifier = Modifier
                .padding(14.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(
                        if (isGranted) R.drawable.ic_check_circle else R.drawable.ic_warning
                    ),
                    contentDescription = null,
                    tint = if (isGranted) SuccessGreen else WarningYellow,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimary
                        )
                    )
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    )
                }
            }

            if (!isGranted) {
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(
                    onClick = onGrantClick,
                    shape = RoundedCornerShape(8.dp),
                    border = ButtonDefaults.outlinedButtonBorder.copy(brush = androidx.compose.ui.graphics.SolidColor(PrimaryBlue))
                ) {
                    Text(
                        text = stringResource(R.string.btn_grant),
                        style = MaterialTheme.typography.labelSmall.copy(color = PrimaryBlue)
                    )
                }
            }
        }
    }
}

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)
