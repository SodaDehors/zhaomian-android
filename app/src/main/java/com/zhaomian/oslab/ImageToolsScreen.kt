package com.zhaomian.oslab

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun BenchmarkEntry() {
    var showing by remember { mutableStateOf(false) }
    Button(onClick = { showing = true }, modifier = Modifier.fillMaxWidth()) { Text("一键性能对比") }
    if (showing) ImageToolsDialog(ImageTool.BENCHMARK) { showing = false }
}

@Composable
internal fun ImageToolsDialog(tool: ImageTool, onClose: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    // Snapshot settings so an entire photo request uses one configuration.
    val settings = remember { InferenceRuntime.state.value }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var result by remember { mutableStateOf<PhotoResult?>(null) }
    var groups by remember { mutableStateOf<List<BenchmarkGroup>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("选择清晰、完整的单人正脸照片。图片仅在本机内存中处理。") }
    var job by remember { mutableStateOf<Job?>(null) }
    var generation by remember { mutableStateOf(0) }
    var exportText by remember { mutableStateOf("") }

    fun stop() { generation++; job?.cancel(); busy = false; progress = "已停止" }
    fun runBenchmark() {
        val input = bitmap ?: return
        val token = ++generation
        busy = true
        groups = emptyList()
        result = null
        job = scope.launch {
            try {
                val completed = withContext(Dispatchers.Default) {
                    benchmarkPhoto(context, input) { label, rows -> withContext(Dispatchers.Main) {
                        progress = label; groups = rows
                    } }
                }
                groups = completed
                val best = completed.filter { it.error == null && it.mean != null }.minByOrNull { it.mean!! }
                message = best?.let { "本轮 ${it.label} 平均耗时最低。温度与后台负载会影响结果，可重复测试。" }
                    ?: "本轮没有完成有效对比，请查看各组原因并更换图片。"
                progress = "已完成"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (generation == token) message = error.message ?: "测试失败，请重试" }
            finally { if (generation == token) busy = false }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            stop()
            val token = generation
            busy = true
            bitmap = null
            result = null
            groups = emptyList()
            progress = "正在读取图片…"
            job = scope.launch {
                try {
                    val decoded = withContext(Dispatchers.IO) { loadPhoto(context, uri) }
                    bitmap = decoded
                    if (tool == ImageTool.RECOGNITION) {
                        progress = "正在识别图片…"
                        val analyzed = withContext(Dispatchers.Default) {
                            analyzePhoto(context, decoded, settings.mode, settings.config)
                        }
                        result = analyzed
                        message = "${analyzed.detail}\n检测 ${analyzed.faces.size} 张人脸 · ${"%.1f".format(Locale.ROOT, analyzed.elapsedMs)} ms"
                    } else { message = "图片已就绪，点击开始四组对比。" }
                    progress = "已完成"
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { if (generation == token) message = error.message ?: "图片处理失败，请更换图片" }
                finally { if (generation == token) busy = false }
            }
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))
                        .bufferedWriter(Charsets.UTF_8).use { it.write(exportText) }
                }
                message = "本轮 CSV 已导出"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { message = "导出失败：${error.message}" }
        }
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP && busy) stop() }
        owner.lifecycle.addObserver(observer)
        onDispose { job?.cancel(); owner.lifecycle.removeObserver(observer) }
    }

    Dialog(onDismissRequest = { stop(); onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()
            .verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(tool.title, style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = { stop(); onClose() }) { Text("完成") }
            }
            Text(if (tool == ImageTool.BENCHMARK)
                "四组使用同一张图片；每组预热 2 次、计时 10 次。检测输入 640×640，执行三模型，不含选图与模型加载时间。"
                else "从已授权的本地模板中匹配。请选择清晰、完整的单人正脸照片。",
                style = MaterialTheme.typography.bodyMedium)
            Text("图片测试 · 不作活体判断 · 不保存图片或新增模板", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (tool == ImageTool.RECOGNITION) Text(
                "${if (settings.mode == InferenceMode.LOCAL) "单进程" else "双进程"} · ${settings.config.intraThreads} 线程",
                style = MaterialTheme.typography.labelMedium)
            Button(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(if (bitmap == null) "选择图片" else "更换图片") }
            bitmap?.let { input ->
                PhotoOverlay(input, result?.faces ?: emptyList())
                if (tool == ImageTool.BENCHMARK) Button(onClick = ::runBenchmark, enabled = !busy) { Text("开始四组对比") }
            }
            if (busy) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator()
                    Text(progress, style = MaterialTheme.typography.bodyMedium)
                }
                TextButton(onClick = ::stop) { Text("停止测试") }
            }
            Text(message, style = MaterialTheme.typography.bodyMedium)
            groups.forEach { group ->
                Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(group.label, style = MaterialTheme.typography.titleMedium)
                        if (group.error != null) Text(group.error, style = MaterialTheme.typography.bodySmall)
                        else {
                            Text("平均 ${number(group.mean)} ms · P95 ${number(group.p95)} ms")
                            Text("每秒可分析约 ${number(group.mean?.let { 1000 / it })} 次 · ${group.samples.size} 次样本",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if (!busy && groups.any { it.samples.isNotEmpty() }) {
                Button(onClick = { exportText = benchmarkCsv(groups); exporter.launch("zhaomian-benchmark.csv") }) {
                    Text("导出本轮 CSV")
                }
                Text("每秒分析次数是固定图片串行吞吐，不是相机预览 FPS。P95 表示 95% 的样本耗时不超过此值，越低越好。",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun number(value: Double?) = value?.let { "%.1f".format(Locale.ROOT, it) } ?: "—"

@Composable
private fun PhotoOverlay(bitmap: Bitmap, faces: List<DetectedFace>) {
    Box(Modifier.fillMaxWidth().height(280.dp).clip(RoundedCornerShape(16.dp)).background(Color(0xFF141D33))) {
        Image(bitmap.asImageBitmap(), contentDescription = "所选图片和人脸检测框", contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
            val scale = minOf(size.width / bitmap.width, size.height / bitmap.height)
            val offset = Offset((size.width - bitmap.width * scale) / 2, (size.height - bitmap.height * scale) / 2)
            for (face in faces) {
                val box = face.box
                drawRect(Color(0xFF86F3CC), offset + Offset(box.left * scale, box.top * scale),
                    Size((box.right - box.left) * scale, (box.bottom - box.top) * scale), style = Stroke(2.dp.toPx()))
                face.points.forEach { drawCircle(Color(0xFF86F3CC), 2.dp.toPx(), offset + Offset(it.x * scale, it.y * scale)) }
            }
        }
    }
}
