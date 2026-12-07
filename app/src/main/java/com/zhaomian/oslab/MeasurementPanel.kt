package com.zhaomian.oslab

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun formatMs(value: Double?): String = value?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"

@Composable
internal fun MeasurementPanel(summary: MeasurementSummary) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<FrameSample?>(null) }
    var exportRows by remember { mutableStateOf<List<FrameSample>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val rows = exportRows
        exportRows = null
        if (uri == null || rows == null) {
            exporting = false; message = "已取消导出"
        } else scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8).use {
                        it.write(frameSamplesCsv(rows))
                    }
                }
                message = "已导出 ${rows.size} 条记录"
            } catch (_: Exception) { message = "导出失败，请重试" }
            finally { exporting = false }
        }
    }
    Surface(color = Color.White, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, Color(0xFFE2E6F2))) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("测量记录", style = MaterialTheme.typography.titleSmall)
            // Leaving the camera page may discard one final in-flight result.
            // Prefer the latest submitted frame so the default timeline is complete.
            val last = summary.samples.lastOrNull { it.callbackToUiMs != null } ?: summary.samples.lastOrNull()
            Text(last?.let { "${if (it.mode == "REMOTE") "双进程" else "单进程"} · ${if (it.joint) "三模型" else "仅检测"} · 会话 ${it.session.take(8)}" }
                ?: "开启识别后自动采集", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (last != null) Text(last.config.displayLabel(), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("均值 ${formatMs(summary.meanMs)} · P50 ${formatMs(summary.p50Ms)}", style = MaterialTheme.typography.bodySmall)
            Text("有效 ${summary.displayed} · 丢弃 ${summary.discarded} · 错误 ${summary.errors}", style = MaterialTheme.typography.bodySmall)
            Text("最近 600 条；回调到 UI 状态提交，不含采集前等待及屏幕绘制。FPS 为窗口内分析吞吐量，包含暂停间隔。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (summary.evicted > 0) Text("已滚动移出 ${summary.evicted} 条，导出当前窗口。", style = MaterialTheme.typography.labelSmall)
            Row {
                TextButton(enabled = last != null, onClick = { selected = last }) { Text("单帧时序") }
                TextButton(enabled = summary.samples.isNotEmpty() && !exporting, onClick = {
                    exportRows = summary.samples.toList(); exporting = true
                    exporter.launch("zhaomian-${last?.session?.take(8)}.csv")
                }) { Text(if (exporting) "正在导出…" else "导出 CSV") }
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
    selected?.let { frame ->
        AlertDialog(onDismissRequest = { selected = null }, title = { Text("单帧 #${frame.frameId}") }, text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                val status = when (frame.outcome) { "displayed" -> "已提交界面"; "discarded" -> "已丢弃"; else -> "推理异常" }
                Text("会话 ${frame.session.take(8)} · ${if (frame.mode == "REMOTE") "双进程" else "单进程"} · $status", style = MaterialTheme.typography.labelSmall)
                val events = listOf("分析回调" to frame.callbackNs, "检测结束" to frame.detectionEndNs,
                    "预处理结束" to frame.preprocessingEndNs, "推理调用开始" to frame.inferenceStartNs,
                    "推理调用返回" to frame.inferenceEndNs, "分析结束" to frame.analysisEndNs,
                    "UI 任务入队" to frame.uiQueuedNs, "UI 状态提交" to frame.uiPublishedNs)
                events.filter { it.second > 0 }.forEach { (label, time) ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(label, style = MaterialTheme.typography.bodySmall)
                        Text(formatMs((time - frame.callbackNs) / 1e6), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (frame.requestId > 0) Text("IPC 请求 #${frame.requestId} · 服务处理 ${formatMs(frame.serverNs.takeIf { it > 0 }?.div(1e6))}", style = MaterialTheme.typography.bodySmall)
                Text("事件相对分析回调；IPC 调用包含服务处理。系统 Trace 使用相同会话与帧号关联。", style = MaterialTheme.typography.labelSmall)
            }
        }, confirmButton = { TextButton(onClick = { selected = null }) { Text("关闭") } })
    }
}
