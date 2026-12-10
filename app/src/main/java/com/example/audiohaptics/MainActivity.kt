package com.example.audiohaptics

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private var isMultiWindowState by mutableStateOf(false)
    private var pendingImportJson by mutableStateOf<String?>(null)

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, HapticCaptureService::class.java).apply {
                action = HapticCaptureService.ACTION_START
                putExtra(HapticCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(HapticCaptureService.EXTRA_DATA, result.data)
            }
            startForegroundService(serviceIntent)
        } else {
            HapticState.statusMessage = "已取消系统内录授权"
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val audioOk = grants[Manifest.permission.RECORD_AUDIO] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (audioOk) {
            requestScreenCapture()
        } else {
            HapticState.statusMessage = "缺少音频权限，Android 内录接口强制要求授予此权限"
        }
    }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val json = AudioAutoClassifier.exportBackupJson()
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            }
            HapticState.learnFeedback = "导出成功（含全部风格配置与 ${HapticState.learnedSampleCount} 条学习样本）"
        } catch (e: Exception) {
            HapticState.learnFeedback = "导出失败: ${e.message}"
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val content = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            if (content.isNullOrBlank()) {
                HapticState.learnFeedback = "导入失败：所选文件为空"
            } else {
                pendingImportJson = content
            }
        } catch (e: Exception) {
            HapticState.learnFeedback = "读取文件失败: ${e.message}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isMultiWindowState = isInMultiWindowMode
        HapticState.init(this)
        val ready = RichHapticEngine.init()

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(
                        richReady = ready,
                        isMultiWindow = isMultiWindowState,
                        pendingImportJson = pendingImportJson,
                        onDismissImportDialog = { pendingImportJson = null },
                        onConfirmImport = { merge ->
                            val raw = pendingImportJson
                            pendingImportJson = null
                            if (raw != null) {
                                try {
                                    val msg = AudioAutoClassifier.importBackupJson(raw, merge)
                                    HapticState.refreshProfilesAndStats()
                                    HapticState.applyProfile(AudioAutoClassifier.getProfileById(HapticState.currentProfile.id))
                                    HapticState.learnFeedback = msg
                                    sendServiceAction(HapticCaptureService.ACTION_SYNC_NOTIF)
                                } catch (e: Exception) {
                                    HapticState.learnFeedback = "解析 JSON 失败: ${e.message}"
                                }
                            }
                        },
                        onToggleCapture = {
                            if (HapticState.isRunning) stopCaptureService() else startCaptureFlow()
                        },
                        onTogglePause = { sendServiceAction(HapticCaptureService.ACTION_TOGGLE_PAUSE) },
                        onSelectProfile = { profile ->
                            HapticState.onUserSelectProfile(profile, learnFromCurrent = true)
                            sendServiceAction(HapticCaptureService.ACTION_SYNC_NOTIF)
                        },
                        onAddCustomProfile = { name, arch ->
                            val created = AudioAutoClassifier.addCustomProfile(name, arch)
                            HapticState.refreshProfilesAndStats()
                            HapticState.onUserSelectProfile(created, learnFromCurrent = false)
                            HapticState.learnFeedback = "已新建「${created.name}」，播放对应音频时点它即可开始学习"
                            sendServiceAction(HapticCaptureService.ACTION_SYNC_NOTIF)
                        },
                        onDeleteCustomProfile = { id ->
                            val ok = AudioAutoClassifier.deleteCustomProfile(id)
                            if (ok) {
                                HapticState.refreshProfilesAndStats()
                                HapticState.applyProfile(HapticState.profileList.first())
                                HapticState.learnFeedback = "已删除自定义风格及其关联样本"
                                sendServiceAction(HapticCaptureService.ACTION_SYNC_NOTIF)
                            }
                        },
                        onResumeAuto = {
                            HapticState.releaseTempOverride("已立即恢复自动识别")
                            sendServiceAction(HapticCaptureService.ACTION_SYNC_NOTIF)
                        },
                        onToggleAuto = { enabled ->
                            HapticState.setAutoEnabled(enabled)
                            sendServiceAction(HapticCaptureService.ACTION_SYNC_NOTIF)
                        },
                        onExportJson = { exportLauncher.launch("audio_haptics_pack.json") },
                        onImportJson = { importLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                        onConfirmResetLearning = {
                            AudioAutoClassifier.resetLearning()
                            HapticState.refreshProfilesAndStats()
                            HapticState.learnFeedback = "已清空全部学习样本，恢复初始声学权重"
                        }
                    )
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        isMultiWindowState = isInMultiWindowMode
    }

    private fun sendServiceAction(actionName: String) {
        if (!HapticState.isRunning) return
        val intent = Intent(this, HapticCaptureService::class.java).apply { action = actionName }
        startService(intent)
    }

    private fun startCaptureFlow() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun requestScreenCapture() {
        val pm = getSystemService(MediaProjectionManager::class.java)
        mediaProjectionLauncher.launch(pm.createScreenCaptureIntent())
    }

    private fun stopCaptureService() {
        val stopIntent = Intent(this, HapticCaptureService::class.java).apply {
            action = HapticCaptureService.ACTION_STOP
        }
        startService(stopIntent)
    }
}

@Composable
private fun MainScreen(
    richReady: Boolean,
    isMultiWindow: Boolean,
    pendingImportJson: String?,
    onDismissImportDialog: () -> Unit,
    onConfirmImport: (merge: Boolean) -> Unit,
    onToggleCapture: () -> Unit,
    onTogglePause: () -> Unit,
    onSelectProfile: (HapticProfile) -> Unit,
    onAddCustomProfile: (String, EngineArchetype) -> Unit,
    onDeleteCustomProfile: (String) -> Unit,
    onResumeAuto: () -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onExportJson: () -> Unit,
    onImportJson: () -> Unit,
    onConfirmResetLearning: () -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }
    var showDeleteProfileConfirm by remember { mutableStateOf(false) }

    // 避让荣耀小窗顶部悬浮圆按钮（38dp）
    val topAvoid = if (isMultiWindow) 38.dp else 8.dp
    val sidePad = if (isMultiWindow) 10.dp else 14.dp

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = sidePad, end = sidePad, top = topAvoid, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "音频震动 v7 · ${if (richReady) "宽频就绪" else "传统回退"}",
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        // 卡片 1：自动识别、动态分类网格与新建入口
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("1. 智能识别与风格切换", style = MaterialTheme.typography.titleSmall)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("自动", fontSize = 12.sp)
                        Switch(
                            checked = HapticState.autoModeEnabled,
                            onCheckedChange = onToggleAuto
                        )
                    }
                }

                val badge = when {
                    !HapticState.autoModeEnabled -> "手动锁定：${HapticState.currentProfile.name}"
                    HapticState.isTempOverride -> "临时接管：${HapticState.currentProfile.name}（换视频自动回弹）"
                    else -> "自动追踪：${HapticState.currentProfile.name}"
                }
                Text(badge, fontSize = 13.sp)
                Text("实时判断：${HapticState.liveAutoHint}", style = MaterialTheme.typography.bodySmall)

                if (HapticState.autoModeEnabled && HapticState.isTempOverride) {
                    FilledTonalButton(
                        onClick = onResumeAuto,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 6.dp)
                    ) {
                        Text("立即回弹至自动识别", fontSize = 13.sp)
                    }
                }

                // 每行 3 列紧凑布局，末尾附带「+新建」
                val items: List<HapticProfile?> = HapticState.profileList + listOf(null)
                items.chunked(3).forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowItems.forEach { profile ->
                            if (profile != null) {
                                CompactModeButton(
                                    label = profile.name,
                                    selected = HapticState.currentProfile.id == profile.id,
                                    modifier = Modifier.weight(1f),
                                    onClick = { onSelectProfile(profile) }
                                )
                            } else {
                                FilledTonalButton(
                                    onClick = { showAddDialog = true },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                                ) {
                                    Text("+ 新建", fontSize = 12.sp, maxLines = 1)
                                }
                            }
                        }
                        repeat(3 - rowItems.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }

                Text(HapticState.learnFeedback, style = MaterialTheme.typography.bodySmall)
            }
        }

        // 卡片 2：服务开关与能量监控
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("2. 服务控制与实时监控", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                Text("状态：${HapticState.statusMessage} · ${HapticState.liveEvent}", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onToggleCapture,
                        modifier = Modifier.weight(1.3f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        colors = if (HapticState.isRunning) {
                            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        } else {
                            ButtonDefaults.buttonColors()
                        }
                    ) {
                        Text(if (HapticState.isRunning) "停止服务" else "开启全局震动", fontSize = 13.sp, maxLines = 1)
                    }

                    if (HapticState.isRunning) {
                        FilledTonalButton(
                            onClick = onTogglePause,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Text(if (HapticState.isPaused) "恢复输出" else "暂停输出", fontSize = 13.sp, maxLines = 1)
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Text("低频 / 高频 / 人声 实时监测", fontSize = 12.sp)
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(progress = { HapticState.liveBass }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(progress = { HapticState.liveHigh }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(progress = { HapticState.liveVoice }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                Text("输出强度：${HapticState.liveAmplitude}% (AGC ${"%.2f".format(HapticState.liveAgcScale)}x)", fontSize = 12.sp)
                LinearProgressIndicator(progress = { HapticState.liveAmplitude / 100f }, modifier = Modifier.fillMaxWidth())
            }
        }

        // 卡片 3：发烧友震动风格调试器（实时生效 + 保存回配置）
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("3. 调试「${HapticState.currentProfile.name}」的震动风格", style = MaterialTheme.typography.titleSmall)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("自动响度均衡 (AGC)", fontSize = 12.sp)
                    Switch(
                        checked = HapticState.enableAgc,
                        onCheckedChange = {
                            HapticState.enableAgc = it
                            HapticState.savePrefs()
                        }
                    )
                }

                Text("全局手劲总缩放：${"%.2f".format(HapticState.masterScale)}x", fontSize = 12.sp)
                Slider(
                    value = HapticState.masterScale,
                    onValueChange = {
                        HapticState.masterScale = it
                        HapticState.savePrefs()
                    },
                    valueRange = 0.5f..1.4f
                )

                Text("底层引擎原型：", fontSize = 12.sp)
                EngineArchetype.entries.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        pair.forEach { arch ->
                            CompactModeButton(
                                label = arch.label,
                                selected = HapticState.editArchetype == arch,
                                modifier = Modifier.weight(1f),
                                onClick = { HapticState.editArchetype = arch }
                            )
                        }
                    }
                }

                if (HapticState.editArchetype != EngineArchetype.SILENT) {
                    Text("灵敏度 (Gain)：${"%.1f".format(HapticState.gain)}", fontSize = 12.sp)
                    Slider(value = HapticState.gain, onValueChange = { HapticState.gain = it }, valueRange = 0.5f..10.0f)

                    Text("触发门限 (Threshold)：${"%.3f".format(HapticState.threshold)}", fontSize = 12.sp)
                    Slider(value = HapticState.threshold, onValueChange = { HapticState.threshold = it }, valueRange = 0.005f..0.12f)

                    Text("强度上限 (Cap)：${HapticState.maxCap.toInt()}%", fontSize = 12.sp)
                    Slider(value = HapticState.maxCap, onValueChange = { HapticState.maxCap = it }, valueRange = 25f..100f)

                    Text("主震基础频率 (BaseFreq)：${HapticState.baseFreq.toInt()}", fontSize = 12.sp)
                    Slider(value = HapticState.baseFreq, onValueChange = { HapticState.baseFreq = it }, valueRange = 10f..75f)

                    Text("冷却间隔 (Cooldown)：${HapticState.cooldownMs.toInt()} ms", fontSize = 12.sp)
                    Slider(value = HapticState.cooldownMs, onValueChange = { HapticState.cooldownMs = it }, valueRange = 55f..220f)

                    Text("人声屏蔽强度 (VoiceReject)：${"%.2f".format(HapticState.voiceReject)}", fontSize = 12.sp)
                    Slider(value = HapticState.voiceReject, onValueChange = { HapticState.voiceReject = it }, valueRange = 0.0f..1.5f)

                    if (HapticState.editArchetype == EngineArchetype.DUAL_PUNCH) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("启用高频脆击（频率 ${HapticState.crispFreq.toInt()}）", fontSize = 12.sp)
                            Switch(checked = HapticState.enableCrisp, onCheckedChange = { HapticState.enableCrisp = it })
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { HapticState.saveEditsToCurrentProfile() },
                        modifier = Modifier.weight(1.3f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Text("保存参数到本风格", fontSize = 12.sp, maxLines = 1)
                    }
                    if (!HapticState.currentProfile.isBuiltIn) {
                        OutlinedButton(
                            onClick = { showDeleteProfileConfirm = true },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("删除此风格", fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }

        // 卡片 4：模型数据传承（JSON 导出/导入）与安全重置
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("4. 模型记忆与配置分享 (JSON)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "已存样本（${HapticState.learnedSampleCount} 条）：${HapticState.learnedSampleDetail}",
                    style = MaterialTheme.typography.bodySmall
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = onExportJson,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                    ) {
                        Text("导出数据包", fontSize = 12.sp, maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = onImportJson,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                    ) {
                        Text("导入数据包", fontSize = 12.sp, maxLines = 1)
                    }
                }

                if (HapticState.learnedSampleCount > 0) {
                    OutlinedButton(
                        onClick = { showResetConfirm = true },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 6.dp)
                    ) {
                        Text("重置学习记忆（需二次确认）", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    // 弹窗 1：新建自定义风格分类
    if (showAddDialog) {
        var newName by remember { mutableStateOf("") }
        var selectedArch by remember { mutableStateOf(EngineArchetype.DUAL_PUNCH) }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("新建自定义分类", fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.take(8) },
                        label = { Text("分类简称（建议2-4字）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("选择震动引擎原型：", fontSize = 12.sp)
                    EngineArchetype.entries.chunked(2).forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            pair.forEach { arch ->
                                CompactModeButton(
                                    label = arch.label,
                                    selected = selectedArch == arch,
                                    modifier = Modifier.weight(1f),
                                    onClick = { selectedArch = arch }
                                )
                            }
                        }
                    }
                    Text(selectedArch.desc, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (newName.isNotBlank()) {
                            onAddCustomProfile(newName, selectedArch)
                            showAddDialog = false
                        }
                    }
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("取消") }
            }
        )
    }

    // 弹窗 2：重置学习记忆二次确认保护
    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("确认清空学习记忆？", fontSize = 16.sp) },
            text = {
                Text(
                    "当前已累计 ${HapticState.learnedSampleCount} 条个人音色样本，清空后无法撤销。" +
                            "建议先点击「导出数据包」做本地备份，自定义风格本身不会被删除。"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showResetConfirm = false
                        onConfirmResetLearning()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("确认清空") }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text("先留着") }
            }
        )
    }

    // 弹窗 3：删除自定义风格确认
    if (showDeleteProfileConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteProfileConfirm = false },
            title = { Text("删除「${HapticState.currentProfile.name}」？", fontSize = 16.sp) },
            text = { Text("删除后该自定义风格及其名下的学习样本将一并移除。") },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteProfileConfirm = false
                        onDeleteCustomProfile(HapticState.currentProfile.id)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("确认删除") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteProfileConfirm = false }) { Text("取消") }
            }
        )
    }

    // 弹窗 4：导入数据包选择（合并追加 vs 覆盖替换）
    if (pendingImportJson != null) {
        AlertDialog(
            onDismissRequest = onDismissImportDialog,
            title = { Text("选择导入方式", fontSize = 16.sp) },
            text = {
                Text(
                    "合并追加：保留你现有的记忆和配置，把文件里的新风格和去重后的样本并入。\n" +
                            "覆盖替换：完全用导入的数据包替换当前配置和记忆库。"
                )
            },
            confirmButton = {
                Button(onClick = { onConfirmImport(true) }) { Text("合并追加") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = onDismissImportDialog) { Text("取消") }
                    OutlinedButton(onClick = { onConfirmImport(false) }) { Text("覆盖替换") }
                }
            }
        )
    }
}

@Composable
private fun CompactModeButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val pad = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
    if (selected) {
        Button(onClick = onClick, modifier = modifier, contentPadding = pad) {
            Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        OutlinedButton(onClick = onClick, modifier = modifier, contentPadding = pad) {
            Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}