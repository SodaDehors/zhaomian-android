package com.zhaomian.oslab

import android.Manifest
import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
    background = Color(0xFFF1F3FA),
    surface = Color(0xFFFAFBFF),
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
                            .clickable { destination = item },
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

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { facing = facing.reversed(); detectionState = DetectionState.Waiting }) {
            Text("切换前后摄像头")
        }
        TextButton(onClick = { imageTool = ImageTool.RECOGNITION }) { Text("相册图片识别") }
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
    Surface(color = SoftColor, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("联合推理实验", style = MaterialTheme.typography.titleSmall)
            Text(
                "实验阈值：活体 0.90、连续 3 帧，身份余弦 0.55；尚未校准。仅匹配已授权的本地模板，不保存相机图像。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = {
                detectionState = DetectionState.Waiting
                experimentalInference = !experimentalInference
            }) { Text(if (experimentalInference) "关闭实验推理" else "开启实验推理") }
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("演示场景", style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = togglePaused, enabled = hasPermission) {
            Text(if (paused) "恢复识别" else "暂停识别")
        }
    }
    Text(
        "实验匹配不代表身份认证结论；场景回放待接入。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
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
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(template.displayName, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "模型 ${template.modelVersion}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { templatePendingDeletion = template }) { Text("删除") }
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
    fun ms(value: Double?): String = value?.let { "%.1f ms".format(it) } ?: "尚无数据"
    var modelAssets by remember { mutableStateOf<List<ModelAssetReport>?>(null) }
    LaunchedEffect(context) {
        modelAssets = withContext(Dispatchers.IO) { ModelAssetInventory.inspect(context) }
    }
    var showExperimentInfo by rememberSaveable { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(LineColor).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            ModeOption("单进程", selected = runtime.mode == InferenceMode.LOCAL, enabled = true, modifier = Modifier.weight(1f)) { InferenceRuntime.setMode(context, InferenceMode.LOCAL) }
            ModeOption("双进程", selected = runtime.mode == InferenceMode.REMOTE, enabled = true, modifier = Modifier.weight(1f)) { InferenceRuntime.setMode(context, InferenceMode.REMOTE) }
        }

        SystemCard("实验配置", trailing = "下次采集生效") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1, 2).forEach { count ->
                    ModeOption("$count 线程", selected = runtime.config.intraThreads == count,
                        enabled = true, modifier = Modifier.weight(1f)) {
                        InferenceRuntime.update { it.copy(config = it.config.copy(intraThreads = count)) }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CameraBackpressure.entries.forEach { policy ->
                    ModeOption(if (policy == CameraBackpressure.KEEP_ONLY_LATEST) "最新帧" else "阻塞队列 2",
                        selected = runtime.config.backpressure == policy, enabled = true, modifier = Modifier.weight(1f)) {
                        InferenceRuntime.update { it.copy(config = it.config.copy(backpressure = policy)) }
                    }
                }
            }
            Text("固定一次采集的三模型线程数与摄像头策略；切换后重新采集。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MetricCard(Modifier.weight(1f), "分析 FPS", measurements.analysisFps?.let { "%.1f".format(java.util.Locale.ROOT, it) } ?: "—", "非预览帧率")
            MetricCard(Modifier.weight(1f), "回调→UI P95", formatMs(measurements.p95Ms).removeSuffix(" ms"), "ms · 有效提交样本")
            MetricCard(Modifier.weight(1f), "IPC 往返", formatMs(runtime.roundTripMs).removeSuffix(" ms"), "ms · 含服务处理")
        }

        MeasurementPanel(measurements)

        BenchmarkEntry()

        SystemCard("进程与线程", trailing = runtime.connection) {
            SystemDetailRow("主进程", "PID ${Process.myPid()}")
            SystemDetailRow("推理进程", runtime.servicePid?.let { "PID $it" } ?: "未连接独立服务")
            SystemDetailRow("最近分析线程", runtime.thread)
            if (runtime.mode == InferenceMode.REMOTE) {
                Row {
                    TextButton(onClick = { InferenceRuntime.remote(context).disconnect() }) { Text("断开") }
                    TextButton(onClick = { val client = InferenceRuntime.remote(context); client.disconnect(); client.connect() }) { Text("重连") }
                    TextButton(onClick = { InferenceRuntime.remote(context).terminateForDebug() }) { Text("模拟进程终止") }
                }
            }
        }

        SystemCard("最近一次耗时", trailing = "诊断样本，非统计结果") {
            SystemDetailRow("人脸检测", ms(runtime.detectionMs))
            SystemDetailRow("下游推理调用", ms(runtime.inferenceMs))
            SystemDetailRow("服务端处理", ms(runtime.serverMs))
            SystemDetailRow("完成请求", "${runtime.completed}/${runtime.requests}")
        }

        SystemCard("信号量与背压", trailing = "单帧保留") {
            SystemDetailRow("下次 CameraX 队列", runtime.config.backpressure.name)
            SystemDetailRow("Semaphore 可用许可", "${runtime.permits}/1")
            SystemDetailRow("在途任务", runtime.inFlight.toString())
            SystemDetailRow("请求编号", runtime.lastRequest.toString())
            SystemDetailRow("繁忙/失败请求", runtime.rejected.toString())
            SystemDetailRow("超时请求", runtime.timeouts.toString())
            SystemDetailRow("分析完成帧", runtime.frameCount.toString())
        }

        SystemCard("摄像头 I/O", trailing = "阶段链路") {
            Text(
                "采集回调 → 图像分析线程 → SCRFD → UI 更新",
                style = MaterialTheme.typography.labelMedium,
                color = Color(0xFF4335A6),
            )
            Text(
                if (runtime.mode == InferenceMode.REMOTE) "SCRFD 在主进程；活体与特征模型在 :inference 服务。IPC 仅传小尺寸预处理图像。" else "模型在主进程后台分析线程中执行。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SystemCard("模型文件", trailing = "本机安装包") {
            val reports = modelAssets
            if (reports == null) {
                Text("正在检查模型文件…", style = MaterialTheme.typography.bodySmall)
            } else {
                reports.forEach { report ->
                    SystemDetailRow(report.label, when (report.state) {
                        ModelAssetState.MISSING -> "未包含"
                        ModelAssetState.VERIFIED_FILE -> "文件校验通过"
                        ModelAssetState.UNVERIFIED_FILE -> "待核对版本"
                        ModelAssetState.INVALID_FILE -> "文件校验异常"
                        ModelAssetState.READ_ERROR -> "读取失败"
                    })
                }
            }
            Text(
                "文件检查通过后，仍需验证模型输出和真机推理效果。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Surface(
            modifier = Modifier.fillMaxWidth().clickable { showExperimentInfo = true },
            color = SoftColor,
            shape = RoundedCornerShape(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("实验对照", style = MaterialTheme.typography.titleSmall, color = Color(0xFF4335A6))
                    Text("进程 · 线程 · 背压 · 模型", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("›", style = MaterialTheme.typography.headlineSmall, color = Color(0xFF4335A6))
            }
        }
    }

    if (showExperimentInfo) {
        ExperimentScreen(FrameMeasurements.store.experimentSnapshot()) { showExperimentInfo = false }
    }
}

@Composable
private fun ModeOption(label: String, selected: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) Color.White else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick),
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
            Text(value, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Medium), color = Color(0xFF4335A6))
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
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun StagePlaceholder(label: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("— ms", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Color(0xFFE6EAF4)))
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
        else -> Triple("检测中", Color(0xFFDDF7EC), Color(0xFF155D4C))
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
                drawRect(color, Offset(3 * u, 4 * u), Size(18 * u, 16 * u), style = Stroke(1.6f * u))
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
