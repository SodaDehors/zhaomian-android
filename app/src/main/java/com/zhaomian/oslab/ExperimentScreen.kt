package com.zhaomian.oslab

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val ExperimentLine = Color(0xFFE2E6F2)
private val ExperimentSoft = Color(0xFFEEEAFF)

@Composable
internal fun ExperimentScreen(current: MeasurementSummary, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { ExperimentArchiveStore(File(context.filesDir, "experiment_sessions_v1.json")) }
    var runs by remember { mutableStateOf<List<ExperimentRun>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }
    var readFailed by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        message?.let { snackbar.showSnackbar(it); message = null }
    }
    var selectedA by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedB by rememberSaveable { mutableStateOf<String?>(null) }
    var exportRows by remember { mutableStateOf<List<FrameSample>?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val rows = exportRows
        exportRows = null
        if (uri == null || rows == null) { busy = false; message = "已取消导出" }
        else scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8).use {
                        it.write(frameSamplesCsv(rows))
                    }
                }
                message = "已导出 ${rows.size} 条原始记录，含预热与尾帧"
            } catch (_: Exception) { message = "导出失败，请重试" }
            finally { busy = false }
        }
    }
    LaunchedEffect(store) {
        try { runs = withContext(Dispatchers.IO) { store.load() } }
        catch (_: Exception) { readFailed = true; message = "本机实验记录读取失败，原文件已保留。" }
        finally { busy = false }
    }
    val a = runs.firstOrNull { it.session == selectedA && it.mode == "LOCAL" } ?: runs.firstOrNull { it.mode == "LOCAL" }
    val b = runs.firstOrNull { it.session == selectedB && it.mode == "REMOTE" } ?: runs.firstOrNull { it.mode == "REMOTE" }
    val issue = experimentComparisonIssue(a, b)
    val statsA = a?.summary
    val statsB = b?.summary
    val readiness = experimentReadiness(current)
    val alreadySaved = runs.any { it.session == current.samples.firstOrNull()?.session }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(onClick = onClose, modifier = Modifier.size(44.dp), contentPadding = PaddingValues(0.dp), shape = RoundedCornerShape(13.dp)) { Text("‹", fontSize = 26.sp) }
                    Text("实验对照", Modifier.weight(1f).padding(start = 9.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Surface(color = ExperimentSoft, shape = RoundedCornerShape(24.dp)) {
                        Text("本机实测", Modifier.padding(horizontal = 9.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(ExperimentLine).padding(4.dp)) {
                        listOf("进程", "线程", "背压", "模型").forEachIndexed { index, title ->
                            Surface(Modifier.weight(1f), color = if (index == 0) Color.White else Color.Transparent, shape = RoundedCornerShape(9.dp)) {
                                TextButton(onClick = { if (index > 0) message = "${title}对照尚无测量记录，当前展示进程对照。" }, enabled = !busy, contentPadding = PaddingValues(vertical = 6.dp)) {
                                    Text(title, fontSize = 12.sp, color = if (index == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    ExperimentCard {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("单进程 / 双进程", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Text("${runs.size}/6 份", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        Text("预热 15 秒 · 测量 30 秒 · 每份至少 30 条有效帧", style = MaterialTheme.typography.labelSmall)
                        RunSelector("A", "LOCAL", a, runs, busy) { selectedA = it.session }
                        RunSelector("B", "REMOTE", b, runs, busy) { selectedB = it.session }
                    }
                    ExperimentCard {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("回调→UI P95", style = MaterialTheme.typography.titleSmall)
                            Text("毫秒 · 同比例", style = MaterialTheme.typography.labelSmall)
                        }
                        val maximum = maxOf(statsA?.p95Ms ?: 0.0, statsB?.p95Ms ?: 0.0).coerceAtLeast(1.0)
                        P95Bar("单进程", statsA?.p95Ms, maximum, Color(0xFF7762DA))
                        P95Bar("双进程", statsB?.p95Ms, maximum, MaterialTheme.colorScheme.primary)
                    }
                    ExperimentCard {
                        Text("结果明细", style = MaterialTheme.typography.titleSmall)
                        ExperimentMetric("指标", "单进程", "双进程")
                        HorizontalDivider(color = ExperimentLine)
                        ExperimentMetric("有效样本", statsA?.displayed?.toString(), statsB?.displayed?.toString())
                        ExperimentMetric("平均延迟", formatMs(statsA?.meanMs), formatMs(statsB?.meanMs))
                        ExperimentMetric("P50", formatMs(statsA?.p50Ms), formatMs(statsB?.p50Ms))
                        ExperimentMetric("分析 FPS", number(statsA?.analysisFps), number(statsB?.analysisFps))
                        ExperimentMetric("状态提交 FPS", number(a?.publishedFps), number(b?.publishedFps))
                        ExperimentMetric("错误 / 丢弃", statsA?.let { "${it.errors} / ${it.discarded}" }, statsB?.let { "${it.errors} / ${it.discarded}" })
                        ExperimentMetric("PSS 总内存", null, null)
                        ExperimentMetric("服务恢复耗时", null, null)
                    }
                    Surface(color = ExperimentSoft, shape = RoundedCornerShape(12.dp)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(issue ?: "两份会话仅作诊断对照；输入、宿主负载和执行模型阶段尚未核验。", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            if (issue == null) {
                                val delta = requireNotNull(statsB?.p95Ms) - requireNotNull(statsA?.p95Ms)
                                Text("P95 差值（双−单）${String.format(Locale.ROOT, "%+.1f ms", delta)}，不自动判断性能优劣。", style = MaterialTheme.typography.labelSmall)
                            }
                            Text("UI 为状态提交，并非屏幕显示；FPS 按固定窗口计算。空白项表示未测量。", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    ExperimentCard {
                        Text("保存当前会话", style = MaterialTheme.typography.titleSmall)
                        Text(if (alreadySaved) "当前会话已保存，切换运行模式后重新采集下一份。" else readiness ?: "窗口完整，可保存当前真实测量。", style = MaterialTheme.typography.bodySmall)
                        Button(enabled = !busy && !readFailed && !alreadySaved && readiness == null, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp), onClick = {
                            val rows = current.samples.toList()
                            busy = true
                            scope.launch {
                                try {
                                    val saved = withContext(Dispatchers.IO) {
                                        @Suppress("DEPRECATION")
                                        val installation = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
                                        val run = ExperimentRun(System.currentTimeMillis(), installation, android.os.Build.FINGERPRINT, rows)
                                        store.save(run) to run
                                    }
                                    runs = saved.first
                                    if (saved.second.mode == "LOCAL") selectedA = saved.second.session else selectedB = saved.second.session
                                    message = "已保存 ${saved.second.session.take(8)}，原始帧仅保存在本机"
                                } catch (_: Exception) { message = "保存失败，已有记录保持不变。" }
                                finally { busy = false }
                            }
                        }) { Text(if (busy) "正在处理…" else "保存当前会话") }
                        Text("保留最近 6 份，超出后替换最早记录。仅存时间和配置，无图像、人名或人脸特征。", style = MaterialTheme.typography.labelSmall)
                    }
                    Text("导出保留所选会话的全部原始帧，含预热及尾帧。", style = MaterialTheme.typography.labelSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("A" to a, "B" to b).forEach { (label, run) ->
                            OutlinedButton(modifier = Modifier.weight(1f), enabled = !busy && run != null, shape = RoundedCornerShape(13.dp), onClick = {
                                exportRows = requireNotNull(run).samples.toList(); busy = true
                                exporter.launch("zhaomian-${run.session.take(8)}.csv")
                            }) { Text("导出 $label CSV") }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
                SnackbarHost(snackbar, Modifier.fillMaxWidth().padding(vertical = 4.dp))
            }
        }
    }
}

private fun number(value: Double?) = value?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—"

@Composable private fun ExperimentCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(color = Color.White, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, ExperimentLine)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

@Composable private fun RunSelector(label: String, mode: String, selected: ExperimentRun?, runs: List<ExperimentRun>, busy: Boolean, onSelect: (ExperimentRun) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val matching = runs.filter { it.mode == mode }
    Box {
        Column {
        TextButton(enabled = matching.isNotEmpty() && !busy, onClick = { expanded = true }, contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.textButtonColors(disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
            val time = selected?.let { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(it.savedAtMs)) }
            Text("$label · ${if (mode == "LOCAL") "单进程" else "双进程"} · ${selected?.session?.take(8) ?: "尚未保存"}${time?.let { " · $it ▾" } ?: ""}", fontSize = 11.sp)
        }
        if (selected != null) Text(selected.config.displayLabel(), fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            matching.forEach { run -> DropdownMenuItem(text = { Text("${run.session.take(8)} · ${run.summary.displayed} 帧") }, onClick = { expanded = false; onSelect(run) }) }
        }
    }
}

@Composable private fun P95Bar(label: String, value: Double?, maximum: Double, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(label, Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall)
        Box(Modifier.weight(1f).height(7.dp).clip(RoundedCornerShape(4.dp)).background(ExperimentLine)) {
            if (value != null && value > 0) Box(Modifier.fillMaxWidth((value / maximum).toFloat().coerceIn(0f, 1f)).fillMaxHeight().background(color))
        }
        Text(value?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—", Modifier.width(66.dp), textAlign = TextAlign.End, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable private fun ExperimentMetric(label: String, a: String?, b: String?) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1.1f), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(a ?: "—", Modifier.weight(1f), textAlign = TextAlign.End, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        Text(b ?: "—", Modifier.weight(1f), textAlign = TextAlign.End, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
    }
}
