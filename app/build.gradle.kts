import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application") version "8.11.1"
    id("org.jetbrains.kotlin.android") version "2.2.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.20"
}

android {
    namespace = "com.zhaomian.oslab"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.zhaomian.oslab"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "com.zhaomian.oslab.ModelCheckInstrumentation"
    }

    buildFeatures {
        compose = true
        aidl = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// AGP's AIDL dependency-file reader expects UTF-8; Windows aidl emits ACP paths.
// Invoke the SDK compiler without a dependency file. Gradle tracks the full input
// directory instead, so Chinese project paths work without moving the project.
val faceAidlOutput = layout.buildDirectory.dir("generated/faceAidl")
val generateFaceAidl = tasks.register("generateFaceAidl") {
    val sources = file("src/main/aidl")
    val sdk = android.sdkDirectory
    val compiler = File(sdk, "build-tools/${android.buildToolsVersion}/aidl" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "")
    val framework = File(sdk, "platforms/android-${android.compileSdk}/framework.aidl")
    inputs.dir(sources)
    inputs.files(compiler, framework)
    outputs.dir(faceAidlOutput)
    doLast {
        val output = faceAidlOutput.get().asFile.apply { mkdirs() }
        sources.walkTopDown().filter { it.extension == "aidl" }.sortedBy { it.name }.forEach { source ->
            val process = ProcessBuilder(compiler.absolutePath, "-p${framework.absolutePath}",
                "-I${sources.relativeTo(projectDir).path}", "-o${output.relativeTo(projectDir).path}", source.relativeTo(projectDir).path)
                .directory(projectDir).redirectErrorStream(true).start()
            val message = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "AIDL compilation failed: $message" }
        }
    }
}
android.sourceSets.getByName("main").java.srcDir(faceAidlOutput)
tasks.named("preBuild").configure { dependsOn(generateFaceAidl) }

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.foundation:foundation:1.9.2")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")

    val cameraVersion = "1.5.1"
    implementation("androidx.camera:camera-camera2:$cameraVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraVersion")
    implementation("androidx.camera:camera-view:$cameraVersion")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
}
