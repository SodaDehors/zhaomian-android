package com.zhaomian.oslab

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Entered only after the name and consent dialog. Feature remains in memory until explicit save. */
@Composable
internal fun EnrollmentScreen(name: String, onCancel: () -> Unit, onSaved: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val active = remember { AtomicBoolean(true) }
    val captureArmed = remember { AtomicBoolean(true) }
    val policy = remember { experimentalFacePolicy() }
    var candidate by remember { mutableStateOf<FloatArray?>(null) }
    var message by remember { mutableStateOf("请正对镜头，保持画面中只有本人。") }
    var saving by remember { mutableStateOf(false) }
    var facing by rememberSaveable { mutableStateOf(CameraFacing.FRONT) }
    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
        if (!granted) message = "摄像头权限未授予，无法采集；可取消后重试。"
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) onCancel()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            active.set(false)
            captureArmed.set(false)
            candidate?.fill(0f)
            owner.lifecycle.removeObserver(observer)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("为“$name”录入模板", style = MaterialTheme.typography.titleLarge)
        Text(
            "实验参数：活体分数 ≥ 0.90、连续 3 帧；身份余弦阈值 0.55，均未校准。采集后还需确认保存。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (candidate == null && !saving && hasPermission) {
            TextButton(onClick = { facing = facing.reversed() }) { Text("切换前后摄像头 · ${facing.label}") }
            FrontCameraPreview(
                modifier = Modifier.fillMaxWidth().height(300.dp).clip(RoundedCornerShape(24.dp)),
                experimentalPolicy = policy,
                facing = facing,
                onFeature = { embedding ->
                    if (captureArmed.compareAndSet(true, false)) {
                        val copy = embedding.copyOf()
                        ContextCompat.getMainExecutor(context).execute {
                            if (active.get()) {
                                candidate = copy
                                message = "已完成临时采集，相机已停止。确认后加密保存到本机。"
                            } else copy.fill(0f)
                        }
                    }
                    "采集已完成，等待本人确认保存"
                },
            ) { state ->
                message = when (state) {
                    DetectionState.Waiting -> "正在加载模型，请稍候…"
                    DetectionState.CameraUnavailable -> "摄像头不可用，请切换后重试。"
                    DetectionState.ModelMissing -> "模型文件缺失，无法注册。"
                    DetectionState.Failed -> "推理失败，请取消后重试。"
                    is DetectionState.Frame -> state.inferenceDetail ?: "正在检测人脸…"
                }
            }
        } else if (!hasPermission && candidate == null) {
            Button(onClick = { permission.launch(Manifest.permission.CAMERA) }) { Text("允许摄像头并采集") }
        }
        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(16.dp)) {
            Box(Modifier.fillMaxWidth().padding(16.dp)) { Text(message, style = MaterialTheme.typography.bodyMedium) }
        }
        if (candidate != null) {
            Button(
                enabled = !saving,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val captured = candidate?.copyOf() ?: return@Button
                    saving = true
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                FaceTemplateStore(context).register(name, EDGEFACE_TEMPLATE_VERSION, captured, EXPERIMENTAL_MATCH_THRESHOLD)
                            }
                            when (result) {
                                is EnrollmentResult.Saved -> {
                                    candidate?.fill(0f)
                                    candidate = null
                                    onSaved(result.name)
                                }
                                is EnrollmentResult.DuplicateName -> message = "名称“${result.name}”已存在，请取消后使用其他名称。"
                                is EnrollmentResult.SimilarTemplate -> message = "与“${result.name}”的模板过于相似，未重复保存；实验阈值可能误判。"
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            message = "模板保存失败，原数据未主动清除；请重试或取消。"
                        } finally {
                            captured.fill(0f)
                            saving = false
                        }
                    }
                },
            ) { Text(if (saving) "正在加密保存…" else "确认保存本地模板") }
            TextButton(enabled = !saving, onClick = {
                candidate?.fill(0f)
                candidate = null
                captureArmed.set(true)
                message = "请重新正对镜头。"
            }) { Text("重新采集") }
        }
        TextButton(enabled = !saving, onClick = onCancel) { Text("取消注册") }
    }
}
