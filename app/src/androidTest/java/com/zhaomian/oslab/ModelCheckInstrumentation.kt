package com.zhaomian.oslab

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

/** On-device checks with generated pixels only; no camera permission or external test dependency. */
class ModelCheckInstrumentation : Instrumentation() {
    private var suite: String? = null
    private var fixtureId: String? = null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        suite = arguments?.getString("suite")
        fixtureId = arguments?.getString("fixture-id")
        start()
    }

    override fun onStart() {
        val specialized = when (suite) {
            "thread-benchmark" -> runThreadBenchmark(targetContext)
            "graph-benchmark" -> runThreadBenchmark(targetContext, optimization = true)
            "fixed-image" -> runFixedImageCheck(targetContext)
            "photo-tools" -> runImageToolsChecks(targetContext)
            "detector-batch" -> runDetectorBatch(targetContext)
            "model-retry" -> runModelRetry(this)
            "face-scale" -> runFaceScale(targetContext, fixtureId)
            "camera-pairs" -> runCameraPairs(this)
            "camera-process-pairs" -> runCameraPairs(this, processComparison = true)
            else -> null
        }
        if (specialized != null) {
            val report = specialized
            finish(if (report.getInt("failed") == 0) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("stream", "\n" + report.toString(2) + "\n") })
            return
        }
        val checks = JSONArray()
        fun verify(name: String, action: () -> Unit) {
            val result = JSONObject().put("name", name)
            try {
                action()
                result.put("passed", true)
            } catch (failure: Throwable) {
                result.put("passed", false).put("error", failure.javaClass.simpleName + ": " + failure.message)
            }
            checks.put(result)
        }
        val bitmap = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        for (y in 0 until 160) for (x in 0 until 160) {
            bitmap.setPixel(x, y, Color.rgb(x * 255 / 159, y * 255 / 159, (x + y) * 255 / 318))
        }
        val landmarks = listOf(
            FacePoint(38.2946f, 51.6963f), FacePoint(73.5318f, 51.5014f),
            FacePoint(56.0252f, 71.7366f), FacePoint(41.5493f, 92.3655f), FacePoint(70.7299f, 92.2041f),
        )
        try {
            verify("Frame statistics exclude errors and compute nearest-rank percentiles") {
                val rows = (1L..20L).map { id ->
                    FrameSample("stats", id, "LOCAL", false, (id - 1) * 100_000_000,
                        detectionEndNs = (id - 1) * 100_000_000 + id * 1_000_000 - 2,
                        analysisEndNs = (id - 1) * 100_000_000 + id * 1_000_000 - 1,
                        uiPublishedNs = (id - 1) * 100_000_000 + id * 1_000_000)
                }
                val excluded = rows.last().copy(frameId = 21, outcome = "error", uiPublishedNs = 99_000_000_000)
                val summary = summarizeFrames(rows + excluded)
                check(summary.displayed == 20 && summary.errors == 1)
                check(summary.p50Ms == 10.0 && summary.p95Ms == 19.0 && summary.meanMs == 10.5)
                check(abs(requireNotNull(summarizeFrames(rows).analysisFps) - 20e9 / 1_919_999_999) < 1e-6)
                check(summarizeFrames(emptyList()).p95Ms == null)
                check(rows.first().copy(uiPublishedNs = 0).callbackToUiMs == null)
                check(rows.first().copy(outcome = "discarded").callbackToUiMs == null)
            }
            verify("Frame window isolates sessions bounds memory and exports raw CSV") {
                val store = FrameMeasurementStore(2)
                store.begin("new")
                val row = FrameSample("new", 1, "REMOTE", true, 1, analysisEndNs = 2, uiPublishedNs = 3)
                store.add(row.copy(session = "old"))
                check(store.state.value.samples.isEmpty())
                store.add(row); store.add(row)
                check(store.state.value.samples.size == 1)
                store.add(row.copy(frameId = 2)); store.add(row.copy(frameId = 3))
                check(store.state.value.samples.map { it.frameId } == listOf(2L, 3L))
                check(store.state.value.evicted == 1L)
                val csv = frameSamplesCsv(store.state.value.samples)
                check(csv.split("\r\n").filter { it.isNotEmpty() }.size == 3)
                check(csv.startsWith("session,frame_id,mode,joint,callback_ns"))
                check(csv.contains("\"REMOTE\",\"true\""))
                check(frameSamplesCsv(listOf(row.copy(session = "quoted,\"field"))).contains("\"quoted,\"\"field\""))
                check(!csv.contains("embedding") && !csv.contains("pixels"))
                store.begin("next")
                store.add(row)
                check(store.state.value.samples.isEmpty() && store.state.value.evicted == 0L)
            }
            val ipcPolicy = FaceInferencePolicy(0.9f, 3, 1_500, 0.5f)
            fun remoteCheck(action: (RemoteInferenceClient, String) -> Unit) {
                val client = RemoteInferenceClient(targetContext)
                val session = java.util.UUID.randomUUID().toString()
                InferenceRuntime.beginSession(session)
                client.connect()
                try {
                    check(client.infer(PreparedFaceFrame(0, 1), ipcPolicy, session, session) == FaceInferenceResult.NoFace)
                    Thread.sleep(50)
                    action(client, session)
                } finally { client.disconnect() }
            }
            verify("IPC protocol bounds payloads and preserves prepared pixels") {
                val face = DetectedFace(FaceBox(20f, 20f, 100f, 120f), landmarks, 0.99f)
                val frame = prepareFaceFrame(bitmap, listOf(face), 1)
                try {
                    val bundle = frame.toBundle("fixture", ipcPolicy)
                    val parcel = android.os.Parcel.obtain()
                    try {
                        parcel.writeBundle(bundle)
                        check(parcel.dataSize() in 75_000..100_000)
                        parcel.setDataPosition(0)
                        val restored = PreparedFaceFrame.fromBundle(requireNotNull(parcel.readBundle(javaClass.classLoader)))
                        check(restored.livenessPixels.contentEquals(frame.livenessPixels))
                        check(restored.recognitionPixels.contentEquals(frame.recognitionPixels))
                        restored.clear()
                    } finally { parcel.recycle() }
                    bundle.putIntArray("livePixels", IntArray(6_401))
                    var rejected = false
                    try { PreparedFaceFrame.fromBundle(bundle) } catch (_: IllegalArgumentException) { rejected = true }
                    check(rejected)
                } finally { frame.clear() }
            }
            verify("Remote Binder uses distinct PID and matches local synthetic inference") {
                remoteCheck { client, session ->
                    val face = DetectedFace(FaceBox(20f, 20f, 100f, 120f), landmarks, 0.99f)
                    val frame = prepareFaceFrame(bitmap, listOf(face), 2)
                    try {
                        FaceInferencePipeline.open(targetContext, ipcPolicy).use { local ->
                            val expected = local.analyzePrepared(frame)
                            val actual = client.infer(frame, ipcPolicy, session, session)
                            check(actual !is FaceInferenceResult.Unavailable)
                            val a = expected.toBundle(); val b = actual.toBundle()
                            check(a.getString("kind") == b.getString("kind"))
                            val aScores = requireNotNull(a.getFloatArray("scores"))
                            val bScores = requireNotNull(b.getFloatArray("scores"))
                            check(aScores.indices.all { abs(aScores[it] - bScores[it]) < 1e-5f })
                            (expected as? FaceInferenceResult.FeatureReady)?.embedding?.fill(0f)
                            (actual as? FaceInferenceResult.FeatureReady)?.embedding?.fill(0f)
                        }
                        val pid = requireNotNull(InferenceRuntime.state.value.servicePid)
                        check(pid > 0 && pid != android.os.Process.myPid())
                        check(client.availablePermits == 1)
                    } finally { frame.clear() }
                }
            }
            verify("Remote timeout ignores late callback and releases single permit") {
                remoteCheck { client, session ->
                    val empty = PreparedFaceFrame(0, 3)
                    val malformed = PreparedFaceFrame(1, 3, FaceBox(0f, 0f, 10f, 10f))
                    check(client.infer(malformed, ipcPolicy, session, session) is FaceInferenceResult.Unavailable)
                    check(client.availablePermits == 1)
                    Thread.sleep(50)
                    check(client.infer(empty, ipcPolicy, session, session, timeoutMs = 50, debugDelayMs = 500) is FaceInferenceResult.Unavailable)
                    check(client.availablePermits == 1 && InferenceRuntime.state.value.timeouts == 1L)
                    check(client.infer(empty, ipcPolicy, session, session) is FaceInferenceResult.Unavailable)
                    check(client.availablePermits == 1 && InferenceRuntime.state.value.timeouts == 1L)
                    val completed = InferenceRuntime.state.value.completed
                    Thread.sleep(650)
                    check(InferenceRuntime.state.value.completed == completed)
                    check(client.infer(empty, ipcPolicy, session, session) == FaceInferenceResult.NoFace)
                    Thread.sleep(50)
                    val outcome = java.util.concurrent.atomic.AtomicReference<FaceInferenceResult?>()
                    val worker = Thread { outcome.set(client.infer(empty, ipcPolicy, session, session, debugDelayMs = 1_000)) }
                    worker.start()
                    val deadline = android.os.SystemClock.elapsedRealtime() + 2_000
                    while (client.availablePermits != 0 && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(5)
                    check(client.availablePermits == 0)
                    check(client.infer(empty, ipcPolicy, session, session) is FaceInferenceResult.Unavailable)
                    check(client.availablePermits == 0)
                    client.disconnect()
                    worker.join(3_000)
                    check(!worker.isAlive && outcome.get() is FaceInferenceResult.Unavailable)
                    check(client.availablePermits == 1 && InferenceRuntime.state.value.inFlight == 0)
                }
            }
            verify("Remote process death and explicit reconnect recover inference") {
                // Let the preceding delayed service job finish before starting this isolated connection.
                Thread.sleep(1_100)
                remoteCheck { client, session ->
                    val oldPid = requireNotNull(InferenceRuntime.state.value.servicePid)
                    client.terminateForDebug()
                    val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
                    while (InferenceRuntime.state.value.servicePid == oldPid && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(10)
                    client.disconnect()
                    client.connect()
                    check(client.infer(PreparedFaceFrame(0, 4), ipcPolicy, session, session) == FaceInferenceResult.NoFace)
                    val newPid = requireNotNull(InferenceRuntime.state.value.servicePid)
                    check(newPid > 0 && newPid != oldPid && newPid != android.os.Process.myPid())
                    check(client.availablePermits == 1)
                }
            }
            verify("Identity matching rejects unknown ambiguous and incompatible templates") {
                val first = FloatArray(512).apply { this[0] = 1f }
                val other = FloatArray(512).apply { this[1] = 1f }
                val alice = FaceTemplate("alice", "fixture-alice", EDGEFACE_TEMPLATE_VERSION, 1, first)
                check(matchFace(first, emptyList(), EDGEFACE_TEMPLATE_VERSION, 0.55f) == FaceMatch.NoTemplates)
                check(matchFace(first, listOf(alice), EDGEFACE_TEMPLATE_VERSION, 0.55f) is FaceMatch.Matched)
                check(matchFace(other, listOf(alice), EDGEFACE_TEMPLATE_VERSION, 0.55f) is FaceMatch.Unknown)
                check(matchFace(first, listOf(alice, alice.copy(id = "bob")), EDGEFACE_TEMPLATE_VERSION, 0.55f) is FaceMatch.Ambiguous)
                check(matchFace(first, listOf(alice.copy(modelVersion = "other-model")), EDGEFACE_TEMPLATE_VERSION, 0.55f) == FaceMatch.IncompatibleTemplates)
                check(validEnrollmentName(" Alice ") && !validEnrollmentName("  ") && !validEnrollmentName("bad\nname"))
            }
            verify("Isolated encrypted template registration duplicate checks deletion and tamper rejection") {
                val prefix = "synthetic_check_${java.util.UUID.randomUUID()}_"
                val isolated = object : ContextWrapper(targetContext) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                        super.getSharedPreferences(prefix + name, mode)
                }
                val store = FaceTemplateStore(isolated)
                val first = FloatArray(512).apply { this[0] = 1f }
                val other = FloatArray(512).apply { this[1] = 1f }
                try {
                    check(store.register("fixture-alice", EDGEFACE_TEMPLATE_VERSION, first, 0.55f) is EnrollmentResult.Saved)
                    check(store.register("fixture-alice", EDGEFACE_TEMPLATE_VERSION, other, 0.55f) is EnrollmentResult.DuplicateName)
                    check(store.register("fixture-bob", EDGEFACE_TEMPLATE_VERSION, first, 0.55f) is EnrollmentResult.SimilarTemplate)
                    val saved = store.list().single()
                    check(saved.displayName == "fixture-alice" && saved.embedding.contentEquals(first))
                    check(store.delete(saved.id) && !store.delete(saved.id) && store.list().isEmpty())
                    store.register("fixture-alice", EDGEFACE_TEMPLATE_VERSION, first, 0.55f)
                    val preferences = isolated.getSharedPreferences("face_template_store", Context.MODE_PRIVATE)
                    val original = requireNotNull(preferences.getString("encrypted_templates_v1", null))
                    val sealed = android.util.Base64.decode(original, android.util.Base64.NO_WRAP)
                    sealed[sealed.lastIndex] = (sealed.last().toInt() xor 1).toByte()
                    val corrupted = android.util.Base64.encodeToString(sealed, android.util.Base64.NO_WRAP)
                    check(preferences.edit().putString("encrypted_templates_v1", corrupted).commit())
                    var rejected = false
                    try { store.list() } catch (_: java.io.IOException) { rejected = true }
                    check(rejected && preferences.getString("encrypted_templates_v1", null) == corrupted)
                } finally {
                    store.clear()
                    targetContext.deleteSharedPreferences(prefix + "face_template_store")
                }
            }
            verify("Equivalent preview transforms stay stable") {
                val original = Matrix().apply { setScale(-2f, 2f); postTranslate(320f, 0f) }
                val sameValues = Matrix(original)
                check(original !== sameValues && sameTransform(original, sameValues))
                sameValues.postRotate(90f)
                check(!sameTransform(original, sameValues))
                check(sameTransform(null, null))
                check(!sameTransform(original, null))
                check(!sameTransform(null, original))
            }
            verify("Orientation skips unused pixels and preserves caller ownership") {
                val face = DetectedFace(FaceBox(20f, 20f, 100f, 120f), landmarks, 0.99f)
                val unused = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { recycle() }
                for (faces in listOf(emptyList(), listOf(face, face))) {
                    for (rotation in listOf(0, 90, 180, 270)) {
                        // A recycled source cannot be read or rotated: the count-only
                        // path must pass it through untouched and preserve all faces.
                        withInferenceOrientation(unused, faces, rotation) { source, unchanged ->
                            check(source === unused && unchanged === faces)
                            val prepared = prepareFaceFrame(source, unchanged, 1)
                            check(prepared.faceCount == faces.size)
                            check(prepared.livenessPixels.isEmpty() && prepared.recognitionPixels.isEmpty())
                        }
                    }
                }
                withInferenceOrientation(bitmap, listOf(face), 0) { source, unchanged ->
                    check(source === bitmap && unchanged.single() === face)
                }
                check(!bitmap.isRecycled)
            }
            verify("Orientation maps rectangular frames and releases rotated copies on failure") {
                val source = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
                val points = listOf(FacePoint(30f, 20f), FacePoint(80f, 20f), FacePoint(55f, 35f),
                    FacePoint(35f, 50f), FacePoint(75f, 50f))
                points.forEachIndexed { index, point ->
                    source.setPixel(point.x.toInt(), point.y.toInt(), Color.rgb(40 * index, 255 - 40 * index, 100))
                }
                val face = DetectedFace(FaceBox(20f, 10f, 100f, 60f), points, 0.99f)
                var temporary: Bitmap? = null
                try {
                    for (rotation in listOf(90, 180, 270)) {
                        withInferenceOrientation(source, listOf(face), rotation) { upright, mapped ->
                            temporary = upright
                            check(upright !== source && !upright.isRecycled)
                            check(upright.width == (if (rotation == 180) 160 else 80))
                            check(upright.height == (if (rotation == 180) 80 else 160))
                            val expected = when (rotation) {
                                90 -> FaceBox(20f, 20f, 70f, 100f)
                                180 -> FaceBox(60f, 20f, 140f, 70f)
                                else -> FaceBox(10f, 60f, 60f, 140f)
                            }
                            val box = mapped.single().box
                            check(abs(box.left - expected.left) < 1e-3f && abs(box.top - expected.top) < 1e-3f)
                            check(abs(box.right - expected.right) < 1e-3f && abs(box.bottom - expected.bottom) < 1e-3f)
                            mapped.single().points.zip(points).forEach { (actual, original) ->
                                val x = when (rotation) { 90 -> 80f - original.y; 180 -> 160f - original.x; else -> original.y }
                                val y = when (rotation) { 90 -> original.x; 180 -> 80f - original.y; else -> 160f - original.x }
                                check(abs(actual.x - x) < 1e-3f && abs(actual.y - y) < 1e-3f)
                                // Pixel indices rotate around centers; edge coordinates
                                // above use width/height rather than width-1/height-1.
                                val px = when (rotation) { 90 -> 79 - original.y.toInt(); 180 -> 159 - original.x.toInt(); else -> original.y.toInt() }
                                val py = when (rotation) { 90 -> original.x.toInt(); 180 -> 79 - original.y.toInt(); else -> 159 - original.x.toInt() }
                                check(upright.getPixel(px, py) == source.getPixel(original.x.toInt(), original.y.toInt()))
                            }
                            check(mapped.single().score == face.score)
                        }
                        check(requireNotNull(temporary).isRecycled && !source.isRecycled)
                    }
                    var propagated = false
                    try {
                        withInferenceOrientation(source, listOf(face), 90) { rotated, _ ->
                            temporary = rotated
                            throw IllegalStateException("orientation fixture failure")
                        }
                    } catch (_: IllegalStateException) { propagated = true }
                    check(propagated && requireNotNull(temporary).isRecycled && !source.isRecycled)
                } finally { source.recycle() }
            }
            fun experimentFixture(session: String = "fixture", mode: String = "LOCAL"): ExperimentRun {
                val rows = (0..51).map { index ->
                    val ns = 1_000_000_000L + index * 1_000_000_000L
                    FrameSample(session, index + 1L, mode, true, ns, ns + 1_000_000,
                        ns + 2_000_000, ns + 3_000_000, ns + 5_000_000,
                        if (mode == "REMOTE") 1_000_000 else 0, if (mode == "REMOTE") index + 1L else 0,
                        ns + 6_000_000, ns + 7_000_000, ns + 10_000_000)
                }
                return ExperimentRun(1, 1, "fixture-device", rows)
            }
            verify("Experiment windows validate coverage and keep configuration boundaries") {
                val run = experimentFixture()
                validateExperiment(run)
                check(run.summary.displayed == 30 && run.summary.meanMs == 10.0 && run.summary.p95Ms == 10.0)
                check(run.summary.analysisFps == 1.0 && run.publishedFps == 1.0)
                check(experimentReadiness(MeasurementSummary(run.samples.take(40))) != null)
                check(experimentReadiness(MeasurementSummary(run.samples.drop(1))) != null)
                check(experimentReadiness(MeasurementSummary(run.samples, evicted = 1)) != null)
                check(experimentReadiness(MeasurementSummary(run.samples.map { it.copy(joint = false) })) != null)
                val remote = experimentFixture("remote", "REMOTE")
                check(experimentComparisonIssue(run, remote) == null)
                check(experimentComparisonIssue(run, remote.copy(installation = 2)) != null)
                check(experimentComparisonIssue(run, remote.copy(device = "other")) != null)
                check(experimentComparisonIssue(run, null) != null)
                var rejected = false
                try { validateExperiment(run.copy(samples = run.samples.map { if (it.frameId == 21L) it.copy(uiPublishedNs = 1) else it })) }
                catch (_: IllegalArgumentException) { rejected = true }
                check(rejected)
            }
            verify("Experiment archive persists raw frames bounds history and preserves unreadable data") {
                val directory = java.io.File(targetContext.cacheDir, "archive_fixture_${java.util.UUID.randomUUID()}")
                check(directory.mkdirs())
                val file = java.io.File(directory, "sessions.json")
                try {
                    val store = ExperimentArchiveStore(file)
                    check(store.load().isEmpty())
                    for (index in 0..7) store.save(experimentFixture("fixture-$index"))
                    val restored = ExperimentArchiveStore(file).load()
                    check(restored.size == 6 && restored.first().session == "fixture-7" && restored.last().session == "fixture-2")
                    check(restored.first().samples == experimentFixture("fixture-7").samples)
                    check(frameSamplesCsv(restored.first().samples) == frameSamplesCsv(experimentFixture("fixture-7").samples))
                    val bytes = file.readBytes()
                    var duplicateRejected = false
                    try { store.save(experimentFixture("fixture-7")) } catch (_: IllegalArgumentException) { duplicateRejected = true }
                    check(duplicateRejected && file.readBytes().contentEquals(bytes))
                    file.writeText("unreadable fixture")
                    var corruptionRejected = false
                    try { store.save(experimentFixture("new")) } catch (_: Exception) { corruptionRejected = true }
                    check(corruptionRejected && file.readText() == "unreadable fixture")
                } finally { directory.deleteRecursively() }
            }
            verify("High-rate acquisition keeps a complete fixed window after the live buffer rolls over") {
                val acquisition = FrameMeasurementStore(capacity = 10)
                val fixture = experimentFixture("high-rate")
                val first = fixture.samples.first().copy(config = ExperimentConfig(), models = ModelTimings(100_000))
                val step = 16_000_000L
                val frames = (0..3_000).map { index ->
                    val delta = index * step
                    first.copy(frameId = index + 1L, callbackNs = first.callbackNs + delta,
                        detectionEndNs = first.detectionEndNs + delta, preprocessingEndNs = first.preprocessingEndNs + delta,
                        inferenceStartNs = first.inferenceStartNs + delta, inferenceEndNs = first.inferenceEndNs + delta,
                        analysisEndNs = first.analysisEndNs + delta, uiQueuedNs = first.uiQueuedNs + delta,
                        uiPublishedNs = first.uiPublishedNs + delta)
                }
                acquisition.begin(first.session)
                // A newer worker error can arrive before an older main-thread result.
                val boundary = frames.indexOfFirst { it.callbackNs >= first.callbackNs + 45_000_000_000L }
                frames.take(boundary - 1).forEach(acquisition::add)
                acquisition.add(frames[boundary + 1])
                check(experimentReadiness(acquisition.experimentSnapshot()) != null)
                acquisition.add(frames[boundary - 1])
                acquisition.add(frames[boundary])
                frames.drop(boundary + 2).forEach(acquisition::add)
                val capture = acquisition.experimentSnapshot()
                check(acquisition.state.value.samples.size == 10 && acquisition.state.value.evicted > 600)
                check(capture.samples == frames.take(boundary + 1))
                validateExperiment(fixture.copy(samples = capture.samples))
                acquisition.begin("another")
                acquisition.add(first)
                check(acquisition.experimentSnapshot().samples.isEmpty())
            }
            verify("Three packaged model hashes") {
                check(ModelAssetInventory.inspect(targetContext).all { it.state == ModelAssetState.VERIFIED_FILE })
            }
            verify("SCRFD session loads") {
                ScrfdDetector.open(targetContext).use { /* Actual frame inference is covered by camera tests. */ }
            }
            verify("MiniFASNet finite probabilities and deterministic output") {
                MiniFasNetClassifier.open(targetContext).use { model ->
                    val box = FaceBox(30f, 25f, 100f, 120f)
                    val first = model.classify(bitmap, box)
                    val second = model.classify(bitmap, box)
                    check(abs(first.live - second.live) < 1e-5f)
                    check(abs(first.attackClass0 - second.attackClass0) < 1e-5f)
                    check(abs(first.attackClass2 - second.attackClass2) < 1e-5f)
                    // Exercises shifted, non-square edge crop as well as the centered case.
                    model.classify(bitmap, FaceBox(0f, 0f, 40f, 70f))
                }
            }
            verify("EdgeFace 512D normalized and deterministic embedding") {
                EdgeFaceRecognizer.open(targetContext).use { model ->
                    val first = model.embedding(bitmap, landmarks)
                    val second = model.embedding(bitmap, landmarks)
                    check(first.size == 512 && first.all(Float::isFinite))
                    val norm = sqrt(first.sumOf { it.toDouble() * it })
                    check(abs(norm - 1.0) < 1e-4)
                    check(abs(cosineSimilarity(first, first) - 1f) < 1e-4f)
                    check(first.indices.all { abs(first[it] - second[it]) < 1e-5f })
                    first.fill(0f)
                    second.fill(0f)
                }
            }
            verify("Pipeline rejects missing, multiple and out-of-frame faces") {
                val policy = FaceInferencePolicy(0.9f, 3, 1_500, 0.5f)
                FaceInferencePipeline.open(targetContext, policy).use { pipeline ->
                    val face = DetectedFace(FaceBox(20f, 20f, 100f, 120f), landmarks, 0.99f)
                    check(pipeline.analyze(bitmap, emptyList(), 1) == FaceInferenceResult.NoFace)
                    check(pipeline.analyze(bitmap, listOf(face, face), 2) == FaceInferenceResult.MultipleFaces)
                    val outside = face.copy(box = FaceBox(-10f, 20f, 100f, 120f))
                    check(pipeline.analyze(bitmap, listOf(outside), 3) == FaceInferenceResult.FaceOutOfFrame)
                }
            }
            verify("Experiment configuration rejects invalid values and stamps frame CSV") {
                val config = ExperimentConfig(1, CameraBackpressure.BLOCK_PRODUCER_2)
                val bundle = Bundle().also(config::write)
                check(ExperimentConfig.read(bundle) == config)
                for (invalid in listOf(Bundle(), Bundle(bundle).apply { putInt("ortIntraThreads", 9) },
                    Bundle(bundle).apply { putString("cameraBackpressure", "unbounded") })) {
                    var rejected = false
                    try { ExperimentConfig.read(invalid) } catch (_: IllegalArgumentException) { rejected = true }
                    check(rejected)
                }
                val timing = FrameTiming("config", 1, InferenceMode.LOCAL, true, config)
                check(timing.snapshot(timing.callbackNs + 1).config == config)
                val configured = experimentFixture().samples.map { it.copy(config = config) }
                val csv = frameSamplesCsv(configured)
                check(csv.lineSequence().first().endsWith("ort_intra_threads,camera_backpressure"))
                check(csv.contains("\"1\",\"BLOCK_PRODUCER_2\""))
                var rejected = false
                try { frameSamplesCsv(configured + configured.first().copy(config = null)) }
                catch (_: IllegalArgumentException) { rejected = true }
                check(rejected)
                val a = experimentFixture().copy(samples = configured)
                val b = experimentFixture(mode = "REMOTE")
                check(experimentComparisonIssue(a, b) != null)
            }
            verify("Archive reads legacy schema and preserves unknown configuration through migration") {
                val directory = java.io.File(targetContext.cacheDir, "config_archive_${java.util.UUID.randomUUID()}")
                check(directory.mkdirs())
                val file = java.io.File(directory, "sessions.json")
                try {
                    val store = ExperimentArchiveStore(file)
                    val old = experimentFixture("legacy")
                    store.save(old)
                    val legacy = JSONObject(file.readText()).put("schema", 1)
                    file.writeText(legacy.toString())
                    val legacyBytes = file.readBytes()
                    check(store.load().single().samples == old.samples)
                    check(file.readBytes().contentEquals(legacyBytes))
                    val config = ExperimentConfig(1, CameraBackpressure.BLOCK_PRODUCER_2)
                    val previous = experimentFixture("already-configured").let { run ->
                        run.copy(samples = run.samples.map { it.copy(config = config) })
                    }
                    store.save(previous)
                    file.writeText(JSONObject(file.readText()).put("schema", 2).toString())
                    check(store.load().first().samples == previous.samples)
                    val fresh = experimentFixture("new").let { run ->
                        run.copy(samples = run.samples.map { it.copy(config = config, models = ModelTimings(100_000, 100_000, 100_000)) })
                    }
                    store.save(fresh)
                    val restored = store.load()
                    check(restored.first().config == config && restored.last().config == null)
                    check(restored.first().samples == fresh.samples && restored[1].samples == previous.samples)
                    check(frameSamplesCsv(restored.first().samples).lineSequence().first().endsWith("scrfd_run_ns,minifas_run_ns,edgeface_run_ns"))
                    check(restored.last().samples == old.samples)
                    val root = JSONObject(file.readText())
                    check(root.getInt("schema") == 3)
                    root.getJSONArray("runs").getJSONObject(0).getJSONArray("samples").getJSONArray(0).put(15, 99)
                    file.writeText(root.toString())
                    val corrupted = file.readBytes()
                    var rejected = false
                    try { store.save(experimentFixture("other")) } catch (_: IllegalArgumentException) { rejected = true }
                    check(rejected && file.readBytes().contentEquals(corrupted))
                } finally { file.delete(); java.io.File(file.path + ".bak").delete(); directory.delete() }
            }
            verify("Remote service acknowledges thread configuration changes and matches local outputs") {
                remoteCheck { client, session ->
                    val face = DetectedFace(FaceBox(20f, 20f, 100f, 120f), landmarks, 0.99f)
                    val frame = prepareFaceFrame(bitmap, listOf(face), 20)
                    try {
                        for (config in listOf(ExperimentConfig(1), ExperimentConfig(2, CameraBackpressure.BLOCK_PRODUCER_2), ExperimentConfig(1))) {
                            FaceInferencePipeline.open(targetContext, ipcPolicy, config.intraThreads).use { local ->
                                var localModels: ModelTimings? = null
                                val expected = local.analyzePrepared(frame) { localModels = it }.toBundle()
                                val timing = FrameTiming(session, 1, InferenceMode.REMOTE, true, config)
                                val actual = client.infer(frame, ipcPolicy, session, session, timing = timing, config = config).toBundle()
                                check(requireNotNull(localModels).miniFasNs > 0 && timing.models.miniFasNs > 0)
                                check((timing.models.edgeFaceNs > 0) == (actual.getString("kind") == "feature"))
                                check(actual.getString("kind") != "error" && actual.getString("kind") == expected.getString("kind"))
                                val a = requireNotNull(expected.getFloatArray("scores"))
                                val b = requireNotNull(actual.getFloatArray("scores"))
                                check(a.indices.all { abs(a[it] - b[it]) <= 1e-4f })
                                expected.getFloatArray("embedding")?.fill(0f)
                                actual.getFloatArray("embedding")?.fill(0f)
                            }
                        }
                    } finally { frame.clear() }
                }
            }
            verify("Policy rejects unbounded live threshold") {
                var rejected = false
                try { FaceInferencePolicy(Float.NaN, 3, 1_500, 0.5f) }
                catch (_: IllegalArgumentException) { rejected = true }
                check(rejected)
            }
        } finally {
            bitmap.recycle()
        }
        val failed = (0 until checks.length()).count { !checks.getJSONObject(it).getBoolean("passed") }
        val report = JSONObject()
            .put("suite", "synthetic-model-checks-v9")
            .put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)
            .put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("failed", failed).put("checks", checks)
            .put("limits", "No reference parity, camera, accuracy, spoof resistance or lifecycle verification")
        finish(if (failed == 0) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", "\n" + report.toString(2) + "\n")
            putString("modelCheckReport", report.toString())
        })
    }
}
