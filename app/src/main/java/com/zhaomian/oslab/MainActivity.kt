package com.zhaomian.oslab

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val CameraBackground = Color(0xFF141D33)
private val LineColor = Color(0xFFE2E6F2)
private val SoftColor = Color(0xFFEEEAFF)

private val ZhaomianColors = lightColorScheme(
    primary = Color(0xFF4335A6),
    onPrimary = Color.White,
    secondaryContainer = Color(0xFFEEEAFF),
    onSecondaryContainer = Color(0xFF4335A6),
    background = Color(0xFFFAFBFF),
    surface = Color.White,
    onSurface = Color(0xFF151A2D),
    onSurfaceVariant = Color(0xFF515C76),
)

private enum class Destination(val label: String, val title: String) {
    Scan("识别", "实时识别"),
    People("注册", "人员注册"),
    System("系统", "系统状态"),
}

class MainActivity : ComponentActivity() {
    companion object {
        @Volatile internal var startWithJointInference = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialJointInference = startWithJointInference
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = ZhaomianColors) {
                ZhaomianApp(initialJointInference)
            }
        }
    }
}

@Composable
private fun ZhaomianApp(initialJointInference: Boolean) {
    val appContext = LocalContext.current
    val runtime by InferenceRuntime.state.collectAsState()
    DisposableEffect(appContext) { onDispose { InferenceRuntime.shutdown() } }
    var destination by rememberSaveable { mutableStateOf(Destination.Scan) }
    var cameraPaused by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                Destination.entries.forEach { item ->
                    val selected = destination == item
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                            .height(52.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) SoftColor else Color.Transparent)
                            .selectable(selected = selected, role = Role.Tab) { destination = item },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                    ) {
                        DestinationIcon(item)
                        Text(
                            item.label,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = Color(0xFF4335A6),
                        )
                    }
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(50.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        modifier = Modifier.size(40.dp),
                        color = SoftColor,
                        shape = RoundedCornerShape(13.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) { DestinationIcon(destination) }
                    }
                    Text(
                        destination.title,
                        style = MaterialTheme.typography.headlineSmall.copy(fontSize = 23.sp, fontWeight = FontWeight.Bold),
                    )
                }
                when (destination) {
                    Destination.Scan -> StatusBadge("离线运行", Color(0xFFEEEAFF), Color(0xFF4335A6))
                    Destination.System -> StatusBadge(if (runtime.mode == InferenceMode.REMOTE) "双进程" else "单进程", Color(0xFFEEEAFF), Color(0xFF4335A6))
                    Destination.People -> Unit
                }
            }

            when (destination) {
                Destination.Scan -> ScanScreen(cameraPaused, initialJointInference) { cameraPaused = !cameraPaused }
                Destination.People -> PeopleScreen()
                Destination.System -> SystemScreen()
            }
        }
    }
}

@Composable
private fun ScanScreen(paused: Boolean, initialJointInference: Boolean, togglePaused: () -> Unit) {
    val context = LocalContext.current
    var experimentalInference by rememberSaveable { mutableStateOf(initialJointInference) }
    val experimentalPolicy = remember(experimentalInference) {
        if (experimentalInference) experimentalFacePolicy() else null
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasPermission by remember(context) { mutableStateOf(context.hasCameraPermission()) }
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    var detectionState by remember { mutableStateOf<DetectionState>(DetectionState.Waiting) }
    var retryKey by remember { mutableIntStateOf(0) }
    var facing by rememberSaveable { mutableStateOf(CameraFacing.FRONT) }
    var imageTool by remember { mutableStateOf<ImageTool?>(null) }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
    }

    DisposableEffect(context, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) hasPermission = context.hasCameraPermission()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (imageTool != null) {
        ImageToolsDialog(requireNotNull(imageTool)) { imageTool = null }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(320.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(CameraBackground),
        contentAlignment = Alignment.Center,
    ) {
        if (hasPermission && !paused && imageTool == null) {
            key(retryKey) {
                FrontCameraPreview(
                Modifier.fillMaxSize(), experimentalPolicy,
                facing = facing,
                onFlip = { facing = facing.reversed(); detectionState = DetectionState.Waiting },
                onFeature = { embedding ->
                    try {
                        val stored = FaceTemplateStore(context).list()
                        try {
                            when (val match = matchFace(embedding, stored, EDGEFACE_TEMPLATE_VERSION, EXPERIMENTAL_MATCH_THRESHOLD)) {
                                FaceMatch.NoTemplates -> "活体达到实验阈值 · 尚无本地模板，请先注册"
                                FaceMatch.IncompatibleTemplates -> "模板模型版本不兼容，请重新注册"
                                is FaceMatch.Unknown -> "活体达到实验阈值 · 未知身份 · 余弦 ${"%.3f".format(match.bestScore)}"
                                is FaceMatch.Ambiguous -> "活体达到实验阈值 · 模板结果接近，暂不确认身份"
                                is FaceMatch.Matched -> "实验匹配：${match.name} · 余弦 ${"%.3f".format(match.score)}"
                            }
                        } finally { stored.forEach { it.embedding.fill(0f) } }
                    } catch (_: Exception) {
                        "本地模板读取或匹配失败，本次不判断身份"
                    }
                },
                ) { detectionState = it }
            }
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (hasPermission) "预览已暂停" else "请允许使用前置摄像头", color = Color.White)
                if (!hasPermission) {
                    Button(
                        onClick = {
                            permissionRequested = true
                            requestPermission.launch(Manifest.permission.CAMERA)
                        },
                        modifier = Modifier.padding(top = 12.dp),
                    ) { Text("开启摄像头") }
                    if (permissionRequested) {
                        TextButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            })
                        }) { Text("打开应用设置", color = Color(0xFFE0D9FF)) }
                    }
                }
            }
        }
    }

    val status = when {
        !hasPermission -> "等待摄像头授权"
        paused -> "预览与检测已暂停"
        else -> when (val current = detectionState) {
            DetectionState.Waiting -> "正在准备人脸检测"
            DetectionState.CameraUnavailable -> "摄像头尚未就绪，可切换摄像头或重试"
            DetectionState.ModelMissing -> "前摄预览可用。安装包需要包含 SCRFD 模型。"
            DetectionState.Failed -> "检测模型不可用，请检查日志和模型文件。"
            is DetectionState.Frame -> {
                val results = current.detection
                val duration = "${if (experimentalInference) "联合推理" else "检测"} ${results.durationMs.roundToInt()} ms"
                when (results.faces.size) {
                    0 -> "未检测到人脸，请正对镜头 · $duration"
                    1 -> "检测到 1 张人脸 · 置信度 ${(results.faces.single().score * 100).roundToInt()}% · $duration"
                    else -> "检测到 ${results.faces.size} 张人脸，请只保留一人在画面中 · $duration"
                }
            }
        }
    }
    DetectionResultCard(status, detectionState, hasPermission, paused)
    if (hasPermission && !paused && (detectionState == DetectionState.ModelMissing ||
            detectionState == DetectionState.Failed || detectionState == DetectionState.CameraUnavailable)) {
        TextButton(onClick = {
            detectionState = DetectionState.Waiting
            retryKey++
        }) { Text("重试检测") }
    }
    val inferenceDetail = (detectionState as? DetectionState.Frame)?.inferenceDetail
    if (experimentalInference && hasPermission && !paused && inferenceDetail != null) {
        InformationCard("实验推理结果", inferenceDetail)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        UtilityAction("相册图片", Modifier.weight(1f)) { imageTool = ImageTool.RECOGNITION }
        UtilityAction(if (paused) "恢复识别" else "暂停识别", Modifier.weight(1f), hasPermission, togglePaused)
    }
    Surface(color = SoftColor, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("活体与身份匹配", style = MaterialTheme.typography.titleSmall)
                    Text(if (experimentalInference) "检测 → 活体门控 → 本地匹配" else "开启后匹配已授权的本地模板",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = experimentalInference, onCheckedChange = {
                    detectionState = DetectionState.Waiting
                    experimentalInference = it
                })
            }
            var showThresholds by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { showThresholds = !showThresholds }) {
                Text(if (showThresholds) "收起实验阈值 −" else "实验阈值与使用说明 +", style = MaterialTheme.typography.labelMedium)
            }
            if (showThresholds) Text(
                "活体 0.90、连续 3 帧，身份余弦 0.55；尚未校准。只匹配本地授权模板，不保存相机图像。实验匹配不代表身份认证结论。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun PeopleScreen() {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var showRegistrationInfo by rememberSaveable { mutableStateOf(false) }
    var templates by remember { mutableStateOf<List<FaceTemplate>?>(null) }
    var storageError by remember { mutableStateOf(false) }
    var templatePendingDeletion by remember { mutableStateOf<FaceTemplate?>(null) }
    var enrollmentName by remember { mutableStateOf<String?>(null) }
    var proposedName by remember { mutableStateOf("") }
    var enrollmentConsent by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableStateOf(0) }
    var registrationNotice by remember { mutableStateOf<String?>(null) }

    val capturingName = enrollmentName
    if (capturingName != null) {
        EnrollmentScreen(
            name = capturingName,
            onCancel = { enrollmentName = null },
            onSaved = { name ->
                enrollmentName = null
                registrationNotice = "已将“$name”的特征模板加密保存在本机。"
                reloadKey++
            },
        )
        return
    }

    LaunchedEffect(context, reloadKey) {
        try {
            templates = withContext(Dispatchers.IO) { FaceTemplateStore(context).list() }
            storageError = false
        } catch (_: Exception) {
            storageError = true
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        registrationNotice?.let { InformationCard("注册完成", it) }
        Surface(color = SoftColor, shape = RoundedCornerShape(20.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(modifier = Modifier.size(40.dp), color = SoftColor, shape = RoundedCornerShape(13.dp)) {
                    Box(contentAlignment = Alignment.Center) { DestinationIcon(Destination.Scan) }
                }
                Text(
                    "添加人脸模板",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                )
                Text(
                    "仅在本人明确同意后录入。应用只保存加密后的人脸特征，不保存原始照片。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = {
                        proposedName = ""
                        enrollmentConsent = false
                        showRegistrationInfo = true
                    },
                    enabled = templates != null && !storageError,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(13.dp),
                ) {
                    Text("开始注册")
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("本地模板", style = MaterialTheme.typography.titleMedium)
            Text(
                templates?.let { "${it.size} 人" } ?: "读取中",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        when {
            storageError -> InformationCard(
                title = "本地模板暂时无法读取",
                detail = "加密数据已保留。请勿清理应用数据；重新打开本页可再次读取。",
            )
            templates.isNullOrEmpty() -> Surface(
                modifier = Modifier.fillMaxWidth().heightIn(min = 92.dp),
                shape = RoundedCornerShape(16.dp),
                color = Color.White,
                border = BorderStroke(1.dp, LineColor),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        if (templates == null) "正在读取本地模板" else "还没有本地模板",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "本人同意并完成采集后，可确认保存本地特征模板。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            else -> templates.orEmpty().forEach { template ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.White,
                    border = BorderStroke(1.dp, LineColor),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Surface(modifier = Modifier.size(40.dp), color = SoftColor, shape = RoundedCornerShape(12.dp)) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(template.displayName.take(1), color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.titleMedium)
                            }
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(template.displayName, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "模型 ${template.modelVersion}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { templatePendingDeletion = template }) {
                            Text("删除", color = Color(0xFF9C3347))
                        }
                    }
                }
            }
        }

        Surface(color = Color(0xFFEEF0F8), shape = RoundedCornerShape(16.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("仅保存在本机", style = MaterialTheme.typography.titleSmall, color = Color(0xFF4335A6))
                Text(
                    "删除后将无法在本地匹配该模板。原始相机画面不会被保存。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showRegistrationInfo) {
        val nameAlreadyExists = templates.orEmpty().any { it.displayName.equals(proposedName.trim(), ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { showRegistrationInfo = false },
            title = { Text("注册本地人脸模板") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("用于本机离线匹配。仅加密保存名称、模型版本和人脸特征；不保存原始照片，不上传。可在本页删除。实验活体与身份阈值尚未校准，可能误判。")
                    OutlinedTextField(
                        value = proposedName,
                        onValueChange = { proposedName = it.take(32) },
                        label = { Text("名称（1–32 字）") },
                        singleLine = true,
                        isError = nameAlreadyExists || (proposedName.isNotEmpty() && !validEnrollmentName(proposedName)),
                    )
                    if (nameAlreadyExists) Text("该名称已存在，请使用其他名称。", color = MaterialTheme.colorScheme.error)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = enrollmentConsent, onCheckedChange = { enrollmentConsent = it })
                        Text("我是被采集本人，同意上述用途和本地保存。", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("采集后还需再次确认才保存。", style = MaterialTheme.typography.bodySmall)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRegistrationInfo = false; enrollmentConsent = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = enrollmentConsent && validEnrollmentName(proposedName) && !nameAlreadyExists,
                    onClick = {
                        enrollmentName = proposedName.trim()
                        showRegistrationInfo = false
                        enrollmentConsent = false
                    },
                ) { Text("同意并开始采集") }
            },
        )
    }

    templatePendingDeletion?.let { template ->
        AlertDialog(
            onDismissRequest = { templatePendingDeletion = null },
            title = { Text("删除本地模板？") },
            text = { Text("将删除“${template.displayName}”的加密人脸特征。此操作无法撤销。") },
            dismissButton = {
                TextButton(onClick = { templatePendingDeletion = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        templatePendingDeletion = null
                        coroutineScope.launch {
                            try {
                                templates = withContext(Dispatchers.IO) {
                                    val store = FaceTemplateStore(context)
                                    store.delete(template.id)
                                    store.list()
                                }
                                storageError = false
                            } catch (_: Exception) {
                                storageError = true
                            }
                        }
                    },
                ) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}

@Composable
private fun SystemScreen() {
    val context = LocalContext.current
    val runtime by InferenceRuntime.state.collectAsState()
    val measurements by FrameMeasurements.store.state.collectAsState()
    var modelAssets by remember { mutableStateOf<List<ModelAssetReport>?>(null) }
    LaunchedEffect(context) { modelAssets = withContext(Dispatchers.IO) { ModelAssetInventory.inspect(context) } }
    var showExperimentInfo by rememberSaveable { mutableStateOf(false) }
    val latest = measurements.samples.lastOrNull { it.callbackToUiMs != null }
    val models = latest?.models
    val stages = listOf("人脸检测" to models?.scrfdNs, "活体检测" to models?.miniFasNs, "特征提取" to models?.edgeFaceNs)
    val largest = stages.mapNotNull { it.second }.maxOrNull()?.coerceAtLeast(1L) ?: 1L

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(LineColor).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            ModeOption("单进程", runtime.mode == InferenceMode.LOCAL, true, Modifier.weight(1f)) {
                InferenceRuntime.setMode(context, InferenceMode.LOCAL)
            }
            ModeOption("双进程", runtime.mode == InferenceMode.REMOTE, true, Modifier.weight(1f)) {
                InferenceRuntime.setMode(context, InferenceMode.REMOTE)
            }
        }
        Text(latest?.let { "最近采集 · ${if (it.mode == "REMOTE") "双进程" else "单进程"} · ${it.config.displayLabel()}" }
            ?: "返回识别页后开始采集；尚无测量数据。",
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MetricCard(Modifier.weight(1f), "分析帧率", measurements.analysisFps?.let { "%.1f".format(java.util.Locale.ROOT, it) } ?: "—", "FPS · 分析吞吐量")
            MetricCard(Modifier.weight(1f), "响应 P95", formatMs(measurements.p95Ms).removeSuffix(" ms"), "ms · 回调到提交")
            MetricCard(Modifier.weight(1f), "IPC 往返", formatMs(runtime.roundTripMs).removeSuffix(" ms"), "ms · 含服务处理")
        }
        ExpandableSystemCard("怎么看这些数据", "指标说明") {
            Text("分析帧率越高，单位时间处理的图像越多；响应 P95 表示 95% 的有效提交样本不超过该耗时，越低越及时。两者都不是屏幕预览帧率。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("IPC 往返包含服务处理，不能再次加到总耗时中。没有数据时显示 —；阶段未执行不填 0 ms。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SystemCard("推理耗时", "最近有效帧 · 非均值") {
            stages.forEach { (label, duration) -> StageTiming(label, duration, largest) }
        }
        SystemCard("进程与线程", runtime.connection) {
            SystemDetailRow("主进程", "PID ${Process.myPid()}")
            SystemDetailRow("推理进程", runtime.servicePid?.let { "PID $it" } ?: "未连接独立服务")
            SystemDetailRow("分析线程", runtime.thread)
        }
        SystemCard("信号量与背压", "在途上限 1") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Counter(Modifier.weight(1f), "${runtime.permits}/1", "可用许可")
                Counter(Modifier.weight(1f), runtime.inFlight.toString(), "在途任务")
                Counter(Modifier.weight(1f), runtime.completed.toString(), "完成请求")
                Counter(Modifier.weight(1f), runtime.rejected.toString(), "忙碌/失败")
            }
            Text("许可用于限制本进程中的推理调用；跨进程通信由 Binder 完成。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ExpandableSystemCard("实验配置", "下次采集生效") {
            Text("ONNX 算子内线程", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1, 2).forEach { count ->
                    ModeOption("$count 线程", runtime.config.intraThreads == count, true, Modifier.weight(1f)) {
                        InferenceRuntime.update { it.copy(config = it.config.copy(intraThreads = count)) }
                    }
                }
            }
            Text("摄像头背压", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CameraBackpressure.entries.forEach { policy ->
                    ModeOption(if (policy == CameraBackpressure.KEEP_ONLY_LATEST) "最新帧" else "阻塞队列 2",
                        runtime.config.backpressure == policy, true, Modifier.weight(1f)) {
                        InferenceRuntime.update { it.copy(config = it.config.copy(backpressure = policy)) }
                    }
                }
            }
            Text("1 / 2 线程指模型算子的并行度，不是应用的总线程数。重新采集后生效，已有记录保持原配置。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SystemCard("摄像头 I/O", "阶段链路") {
            Text("采集回调 → 图像分析 → 推理 → UI 提交",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(if (runtime.mode == InferenceMode.REMOTE)
                "SCRFD 在主进程；活体与特征模型在 :inference 服务。IPC 传递预处理图像。"
                else "模型在主进程的后台分析线程执行。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ExpandableSystemCard("运行详情与恢复", "请求 / 模型 / 调试") {
            SystemDetailRow("下游推理调用", formatMs(runtime.inferenceMs))
            SystemDetailRow("服务端处理", formatMs(runtime.serverMs))
            SystemDetailRow("请求编号", runtime.lastRequest.toString())
            SystemDetailRow("超时请求", runtime.timeouts.toString())
            SystemDetailRow("分析完成帧", runtime.frameCount.toString())
            if (runtime.mode == InferenceMode.REMOTE) {
                Row {
                    TextButton(onClick = { InferenceRuntime.remote(context).disconnect() }) { Text("断开") }
                    TextButton(onClick = { val client = InferenceRuntime.remote(context); client.disconnect(); client.connect() }) { Text("重连") }
                    if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                        TextButton(onClick = { InferenceRuntime.remote(context).terminateForDebug() }) { Text("模拟终止") }
                    }
                }
            }
            modelAssets?.forEach { report ->
                SystemDetailRow(report.label, when (report.state) {
                    ModelAssetState.MISSING -> "未包含"
                    ModelAssetState.VERIFIED_FILE -> "文件校验通过"
                    ModelAssetState.UNVERIFIED_FILE -> "待核对版本"
                    ModelAssetState.INVALID_FILE -> "文件校验异常"
                    ModelAssetState.READ_ERROR -> "读取失败"
                })
            } ?: Text("正在检查模型文件…", style = MaterialTheme.typography.bodySmall)
        }
        MeasurementPanel(measurements)
        BenchmarkEntry()
        Surface(Modifier.fillMaxWidth().clickable { showExperimentInfo = true },
            color = SoftColor, shape = RoundedCornerShape(14.dp)) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("实验对照", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    Text("进程 · 线程 · 背压 · 模型", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("›", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
    if (showExperimentInfo) ExperimentScreen(FrameMeasurements.store.experimentSnapshot()) { showExperimentInfo = false }
}

@Composable
private fun ExpandableSystemCard(title: String, trailing: String, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Surface(color = Color.White, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, LineColor)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 28.dp).clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Text("$trailing  ${if (expanded) "−" else "+"}", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (expanded) content()
        }
    }
}

@Composable
private fun Counter(modifier: Modifier, value: String, label: String) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(value, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun UtilityAction(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, action: () -> Unit) {
    Surface(modifier = modifier, color = Color.White, shape = RoundedCornerShape(13.dp), border = BorderStroke(1.dp, LineColor)) {
        TextButton(onClick = action, enabled = enabled, modifier = Modifier.heightIn(min = 44.dp)) { Text(label) }
    }
}

@Composable
private fun ModeOption(label: String, selected: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) Color.White else Color.Transparent)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) Color(0xFF4335A6) else Color(0xFF515C76),
        )
    }
}

@Composable
private fun MetricCard(modifier: Modifier, title: String, value: String, footnote: String) {
    Surface(
        modifier = modifier.heightIn(min = 78.dp),
        color = Color.White,
        shape = RoundedCornerShape(13.dp),
        border = BorderStroke(1.dp, LineColor),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleLarge.copy(fontSize = 21.sp, fontWeight = FontWeight.Medium), color = Color(0xFF4335A6))
            Text(footnote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SystemCard(title: String, trailing: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color.White,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, LineColor),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(11.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(trailing, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            content()
        }
    }
}

@Composable
private fun SystemDetailRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.weight(0.42f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(0.58f), style = MaterialTheme.typography.bodySmall,
            textAlign = androidx.compose.ui.text.style.TextAlign.End, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun StageTiming(label: String, durationNs: Long?, largest: Long) {
    val valid = durationNs?.takeIf { it > 0 }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(label, Modifier.weight(0.9f), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.weight(1.6f).height(5.dp).clip(CircleShape).background(SoftColor)) {
            if (valid != null) Box(Modifier.fillMaxWidth((valid.toFloat() / largest).coerceIn(0f, 1f))
                .height(5.dp).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)))
        }
        Text(valid?.let { "%.1f ms".format(java.util.Locale.ROOT, it / 1e6) } ?: if (durationNs == null) "—" else "未执行",
            Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
            textAlign = androidx.compose.ui.text.style.TextAlign.End, color = MaterialTheme.colorScheme.primary)
    }
}

private fun Context.hasCameraPermission(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

@Composable
private fun InformationCard(title: String, detail: String) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, LineColor),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DetectionResultCard(
    detail: String,
    state: DetectionState,
    hasPermission: Boolean,
    paused: Boolean,
) {
    val (badge, badgeBackground, badgeForeground) = when {
        !hasPermission -> Triple("需授权", Color(0xFFF1F3FA), Color(0xFF515C76))
        paused -> Triple("已暂停", Color(0xFFEEEAFF), Color(0xFF4335A6))
        state is DetectionState.CameraUnavailable || state is DetectionState.ModelMissing || state is DetectionState.Failed ->
            Triple("需处理", Color(0xFFFCE8EE), Color(0xFF9C3347))
        state is DetectionState.Frame && state.detection.faces.size == 1 ->
            Triple(if (state.inferenceDetail != null) "实验推理中" else "仅人脸检测", Color(0xFFE9EEF8), Color(0xFF515C76))
        state is DetectionState.Frame && state.detection.faces.isEmpty() -> Triple("无人脸", Color(0xFFE9EEF8), Color(0xFF515C76))
        state is DetectionState.Frame -> Triple("多人入镜", Color(0xFFFFF2DC), Color(0xFF805B16))
        else -> Triple("准备中", Color(0xFFEEEAFF), Color(0xFF4335A6))
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color.White,
        border = BorderStroke(1.dp, LineColor),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("当前识别结果", style = MaterialTheme.typography.titleMedium)
                StatusBadge(badge, badgeBackground, badgeForeground)
            }
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StatusBadge(label: String, background: Color, foreground: Color) {
    Surface(color = background, shape = RoundedCornerShape(50)) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(5.dp).clip(CircleShape).background(foreground))
            Text(label, style = MaterialTheme.typography.labelSmall, color = foreground)
        }
    }
}

@Composable
private fun DestinationIcon(destination: Destination) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(22.dp)) {
        val u = size.width / 24f
        when (destination) {
            Destination.Scan -> {
                listOf(3f to 3f, 21f to 3f, 3f to 21f, 21f to 21f).forEach { (x, y) ->
                    drawLine(color, Offset(x * u, y * u), Offset((x + if (x < 12) 5 else -5) * u, y * u), 1.8f * u)
                    drawLine(color, Offset(x * u, y * u), Offset(x * u, (y + if (y < 12) 5 else -5) * u), 1.8f * u)
                }
                drawCircle(color, radius = 3 * u, center = center)
            }
            Destination.People -> {
                drawCircle(color, radius = 3.5f * u, center = Offset(12 * u, 7 * u))
                drawOval(color, topLeft = Offset(5 * u, 13 * u), size = Size(14 * u, 8 * u))
            }
            Destination.System -> {
                listOf(8, 16, 12).forEachIndexed { index, height ->
                    drawRect(color, Offset((4 + index * 6) * u, (21 - height) * u), Size(4 * u, height * u))
                }
            }
        }
    }
}
