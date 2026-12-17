package com.xiaoxi.mypush.sample

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.xiaoxi.mypush.sdk.ConnectionState
import com.xiaoxi.mypush.sdk.MyPush
import com.xiaoxi.mypush.sdk.internal.MyPushDiagnostics
import com.xiaoxi.mypush.sdk.internal.MyPushOemHelper

private val MgsoShellBg = Color(0xFFF1F1F4)
private val MgsoCardBg = Color(0xFFFFFFFF)
private val MgsoAccent = Color(0xFF007AFF)
private val MgsoGreen = Color(0xFF248A3D)
private val MgsoAmber = Color(0xFFB45309)
private val MgsoRed = Color(0xFFD93838)
private val MgsoTextPrimary = Color(0xFF1C1C1E)
private val MgsoTextMuted = Color(0xFF6E6E73)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MyPush.handleIntent(intent)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = MgsoAccent,
                    background = MgsoShellBg,
                    surface = MgsoCardBg,
                ),
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = MgsoShellBg) {
                    MyPushDemoScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        MyPush.handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        SampleBus.isAppInForeground = true
    }

    override fun onPause() {
        SampleBus.isAppInForeground = false
        super.onPause()
    }
}

@Composable
private fun MyPushDemoScreen() {
    val ctx = LocalContext.current
    val state by SampleBus.state.collectAsState()
    var diag by remember { mutableStateOf(MyPush.diagnose(ctx)) }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        diag = MyPush.diagnose(ctx)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        diag = MyPush.diagnose(ctx)
    }

    LaunchedEffect(Unit) {
        diag = MyPush.diagnose(ctx)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header + live connection status
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "MyPush SDK 真机验证",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MgsoTextPrimary,
                )
                Text(
                    text = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}",
                    fontSize = 12.sp,
                    color = MgsoTextMuted,
                )
            }
            StatusPill(state.connectionState)
        }

        // Notification Click DeepLink Banner
        state.clickedBanner?.let { clicked ->
            Card(
                shape = RoundedCornerShape(13.dp),
                colors = CardDefaults.cardColors(containerColor = MgsoAccent.copy(alpha = 0.12f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("锁屏点击回跳成功", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MgsoAccent)
                        Text("${clicked.title} · ${clicked.deepLink.ifBlank { clicked.msgId }}", fontSize = 12.sp, color = MgsoTextPrimary)
                    }
                    OutlinedButton(onClick = { SampleBus.update { it.copy(clickedBanner = null) } }) {
                        Text("关闭", fontSize = 12.sp)
                    }
                }
            }
        }

        // 1. Server & SDK Credentials Card
        DemoCard(title = "1. 推送中心接入配置（仅需 clientKey）") {
            OutlinedTextField(
                value = state.serverUrl,
                onValueChange = { v -> SampleBus.update { it.copy(serverUrl = v) } },
                label = { Text("Server URL（如 http://192.168.1.10:8430）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.appId,
                onValueChange = { v -> SampleBus.update { it.copy(appId = v) } },
                label = { Text("AppID（如 app_xxxx）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.clientKey,
                onValueChange = { v -> SampleBus.update { it.copy(clientKey = v) } },
                label = { Text("ClientKey（mpc_xxxx，非 Server Secret）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = state.alias,
                    onValueChange = { v -> SampleBus.update { it.copy(alias = v) } },
                    label = { Text("绑定 Alias") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = state.tagsText,
                    onValueChange = { v -> SampleBus.update { it.copy(tagsText = v) } },
                    label = { Text("标签（逗号分隔）") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("前台停留时拦截系统弹窗", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MgsoTextPrimary)
                    Text("演示 onMessageReceived 返回 true（锁屏/后台始终正常弹窗）", fontSize = 11.sp, color = MgsoTextMuted)
                }
                Switch(
                    checked = state.suppressInForeground,
                    onCheckedChange = { on -> SampleBus.update { it.copy(suppressInForeground = on) } },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { SampleBus.saveAndStart(ctx) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = MgsoAccent),
                ) {
                    Text(if (state.running) "重启长连服务" else "启动推送服务")
                }
                OutlinedButton(
                    onClick = {
                        MyPush.stop()
                        SampleBus.update { it.copy(running = false, statusNote = "已停止推送服务") }
                    },
                ) {
                    Text("停止")
                }
                OutlinedButton(
                    onClick = {
                        MyPush.syncNow()
                        SampleBus.update { it.copy(statusNote = "已触发离线信箱 /pull 补拉") }
                    },
                ) {
                    Text("补拉")
                }
            }

            if (state.deviceId.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MgsoShellBg)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "DeviceID: ${state.deviceId}",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MgsoTextPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("deviceId", state.deviceId))
                            SampleBus.update { it.copy(statusNote = "已复制 DeviceID") }
                        },
                    ) {
                        Text("复制", fontSize = 11.sp)
                    }
                }
            }
            if (state.statusNote.isNotBlank()) {
                Text(state.statusNote, fontSize = 12.sp, color = MgsoAccent)
            }
        }

        // 2. vivo / Android 15 Keep-Alive & Lockscreen Diagnostics Card
        DemoCard(title = "2. vivo / OriginOS 锁屏与后台保活体检") {
            DiagRow("系统通知总开关", diag.notificationsEnabled)
            DiagRow("Android 13+ POST_NOTIFICATIONS 权限", diag.postNotificationPermissionGranted)
            DiagRow("后台电池无限制（忽略电池优化）", diag.batteryUnrestricted)
            DiagRow("锁屏通知公开显示（VISIBILITY_PUBLIC）", diag.lockscreenPublic)

            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !diag.postNotificationPermissionGranted) {
                    Button(
                        onClick = { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("授予通知权限", fontSize = 12.sp)
                    }
                }
                OutlinedButton(
                    onClick = { MyPushOemHelper.openBatteryOptimizationSettings(ctx) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("电池无限制", fontSize = 12.sp)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { MyPushOemHelper.openOemAutoStartSettings(ctx) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("vivo 自启动/高耗电", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { MyPushOemHelper.openNotificationSettings(ctx) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("锁屏通知设置", fontSize = 12.sp)
                }
            }
        }

        // 3. Incoming Message Feed
        DemoCard(title = "3. 实时收到消息 (${state.messages.size})") {
            if (state.messages.isEmpty()) {
                Text(
                    text = "暂未收到消息。启动服务后可锁屏手机，并在 MyPush 控制台「推送调试」发送一条高优/紧急推送验证锁屏秒弹。",
                    fontSize = 12.sp,
                    color = MgsoTextMuted,
                )
            } else {
                state.messages.forEachIndexed { idx, msg ->
                    if (idx > 0) HorizontalDivider(color = Color.Black.copy(alpha = 0.06f))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(msg.title.ifBlank { "无标题" }, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MgsoTextPrimary)
                            Text("#${msg.seq} · ${msg.priority}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MgsoAccent)
                        }
                        Text(msg.body, fontSize = 12.5.sp, color = MgsoTextPrimary)
                        if (msg.deepLink.isNotBlank()) {
                            Text("DeepLink: ${msg.deepLink}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MgsoTextMuted)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun DemoCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(13.dp),
        colors = CardDefaults.cardColors(containerColor = MgsoCardBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MgsoTextPrimary)
            content()
        }
    }
}

@Composable
private fun StatusPill(state: ConnectionState) {
    val (label, col) = when (state) {
        ConnectionState.CONNECTED -> "WSS 在线" to MgsoGreen
        ConnectionState.CONNECTING -> "连接中…" to MgsoAmber
        ConnectionState.DISCONNECTED -> "未连接" to MgsoRed
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(col.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(col))
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = col)
    }
}

@Composable
private fun DiagRow(label: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, fontSize = 12.5.sp, color = MgsoTextPrimary, modifier = Modifier.weight(1f))
        Text(
            text = if (ok) "已就绪" else "待开启",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (ok) MgsoGreen else MgsoAmber,
        )
    }
}
