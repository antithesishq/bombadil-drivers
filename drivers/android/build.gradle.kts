plugins {
    kotlin("jvm") version "2.2.20"
    kotlin("plugin.serialization") version "2.2.20"
    application
}

group = "me.uzaaft.bombadil"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

application {
    // The example driver; see `examples/counter.spec.ts`.
    mainClass.set("me.uzaaft.bombadil.example.CounterDriverKt")
}

// The on-device helper the adb driver talks to (`android-helper/`). It's
// Kotlin compiled against android.jar (in its own source set), shrunk
// together with the Kotlin standard library and packaged by
// `android-helper/build.sh` with the SDK's build tools, so it needs no
// Android Gradle plugin; the driver carries the APK as a resource and
// installs it on each device.
val androidHome = providers.environmentVariable("ANDROID_HOME")

val helper: SourceSet = sourceSets.create("helper") {
    kotlin.srcDirs("android-helper/src/main/kotlin", "android-helper/src/common/kotlin")
}

dependencies {
    "helperCompileOnly"(files(androidHome.map { "$it/platforms/android-35/android.jar" }))
}

tasks.named<JavaCompile>("compileHelperJava") { options.release = 11 }

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileHelperKotlin") {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
        // android.jar provides the Java library, as on the device.
        noJdk = true
    }
}

// Tier 1 GPU debug layers (GLES + Vulkan) compiled with the Android NDK into
// standalone .so libraries packaged under lib/{x86_64,arm64-v8a}/ inside the
// helper APK so Android 35 `gpu_debug_layer_app=me.uzaaft.bombadil.helper`
// can dlopen them without root.
val gpuLayers by tasks.registering(Exec::class) {
    val out = layout.buildDirectory.dir("gpu-layer/lib")
    inputs.files(
        "android-gpu-layer/bombadil_gpu_ipc.h",
        "android-gpu-layer/gles_layer.cpp",
        "android-gpu-layer/vk_layer.cpp",
        "android-gpu-layer/build.sh",
    )
    outputs.dir(out)
    argumentProviders.add {
        listOf("android-gpu-layer/build.sh", out.get().asFile.path)
    }
    executable = "bash"
}

val helperApk by tasks.registering(Exec::class) {
    dependsOn(gpuLayers)
    val classes = helper.output.classesDirs
    val libraries = configurations["helperRuntimeClasspath"]
    val nativeLibs = gpuLayers.map { it.outputs.files.singleFile }
    val work = layout.buildDirectory.dir("helper/work")
    val apk = layout.buildDirectory.file("helper/apk/me/uzaaft/bombadil/android/bombadil-helper.apk")
    inputs.files(classes, libraries)
    inputs.dir(nativeLibs)
    inputs.files("android-helper/AndroidManifest.xml", "android-helper/build.sh", "android-helper/rules.pro")
    outputs.dir(layout.buildDirectory.dir("helper/apk"))
    argumentProviders.add {
        listOf(
            "android-helper/build.sh",
            "--native-lib-dir", nativeLibs.get().path,
            work.get().asFile.path,
            apk.get().asFile.path,
        ) + (classes.files + libraries.files).map { it.path }
    }
    executable = "bash"
}

// The Tier 0 UID 2000 `app_process` IActivityController daemon (`android-controller/`).
// Compiled against android.jar and shrunk with the Kotlin standard library into a
// single self-contained DEX bundled into host resources alongside the helper APK.
val controller: SourceSet = sourceSets.create("controller") {
    kotlin.srcDirs("android-controller/src/main/kotlin")
}

dependencies {
    "controllerCompileOnly"(files(androidHome.map { "$it/platforms/android-35/android.jar" }))
}

tasks.named<JavaCompile>("compileControllerJava") { options.release = 11 }

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileControllerKotlin") {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
        // android.jar provides the Java library, as on the device.
        noJdk = true
    }
}

val controllerDex by tasks.registering(Exec::class) {
    val classes = controller.output.classesDirs
    val libraries = configurations["controllerRuntimeClasspath"]
    val work = layout.buildDirectory.dir("controller/work")
    val dex = layout.buildDirectory.file("controller/dex/me/uzaaft/bombadil/android/bombadil-controller.dex")
    inputs.files(classes, libraries)
    inputs.files("android-controller/build.sh", "android-controller/rules.pro")
    outputs.dir(layout.buildDirectory.dir("controller/dex"))
    argumentProviders.add {
        listOf("android-controller/build.sh", work.get().asFile.path, dex.get().asFile.path) +
            (classes.files + libraries.files).map { it.path }
    }
    executable = "bash"
}

// Tier 1 minimal framework-independent JVMTI agent (`android-jvmti/`):
//   - Native C++ `libbombadil_jvmti.so` (x86_64 + arm64-v8a) attached via
//     `am start --attach-agent` from the app's `code_cache/`.
//   - Public-SDK Kotlin `bombadil-jvmti-helper.dex` shrunk with R8 and loaded
//     inside the target app via `DexClassLoader` (`chmod 0444`).
val jvmti: SourceSet = sourceSets.create("jvmti") {
    kotlin.srcDirs("android-jvmti/src/main/kotlin", "android-helper/src/common/kotlin")
}

dependencies {
    "jvmtiCompileOnly"(files(androidHome.map { "$it/platforms/android-35/android.jar" }))
}

tasks.named<JavaCompile>("compileJvmtiJava") { options.release = 11 }

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileJvmtiKotlin") {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
        noJdk = true
    }
}

val jvmtiAgent by tasks.registering(Exec::class) {
    val out = layout.buildDirectory.dir("jvmti/agent")
    inputs.files("android-jvmti/jvmti_agent.cpp", "android-jvmti/build-native.sh")
    outputs.dir(out)
    argumentProviders.add {
        listOf("android-jvmti/build-native.sh", out.get().asFile.path)
    }
    executable = "bash"
}

val jvmtiHelperDex by tasks.registering(Exec::class) {
    val classes = jvmti.output.classesDirs
    val libraries = configurations["jvmtiRuntimeClasspath"]
    val work = layout.buildDirectory.dir("jvmti/work")
    val dex = layout.buildDirectory.file("jvmti/dex/me/uzaaft/bombadil/android/bombadil-jvmti-helper.dex")
    inputs.files(classes, libraries)
    inputs.files("android-jvmti/build-dex.sh", "android-jvmti/rules.pro")
    outputs.dir(layout.buildDirectory.dir("jvmti/dex"))
    argumentProviders.add {
        listOf("android-jvmti/build-dex.sh", work.get().asFile.path, dex.get().asFile.path) +
            (classes.files + libraries.files).map { it.path }
    }
    executable = "bash"
}

// The in-process agent (`android-agent/`): Kotlin against android.jar and
// the Compose version Now in Android ships, dexed without any library
// (the app provides Compose and the Kotlin standard library at run time).
// `android-agent/package.sh` turns the dex into an APK for one app.
val agent: SourceSet = sourceSets.create("agent") {
    kotlin.srcDirs("android-agent/src/main/kotlin", "android-helper/src/common/kotlin")
}

repositories {
    google()
}

val composeVersion = "1.11.0-rc01"
val agentAars: Configuration by configurations.creating { isTransitive = false }

dependencies {
    for (module in listOf("ui", "ui-geometry", "ui-text", "ui-unit", "ui-graphics")) {
        agentAars("androidx.compose.ui:$module-android:$composeVersion@aar")
    }
    agentAars("androidx.compose.runtime:runtime-android:$composeVersion@aar")
    "agentCompileOnly"(files(androidHome.map { "$it/platforms/android-35/android.jar" }))
    "agentCompileOnly"(fileTree(layout.buildDirectory.dir("agent/aars")) { builtBy("agentAarClasses") })
    "agentCompileOnly"("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.1")
    "agentCompileOnly"("androidx.collection:collection-jvm:1.5.0")
    "agentCompileOnly"("androidx.lifecycle:lifecycle-common-jvm:2.10.0")
}

/** The classes.jar of each AAR, as <name>.jar. */
val agentAarClasses by tasks.registering {
    val out = layout.buildDirectory.dir("agent/aars")
    inputs.files(agentAars)
    outputs.dir(out)
    doLast {
        delete(out)
        for (aar in agentAars.files) {
            copy {
                from(zipTree(aar)) { include("classes.jar") }
                into(out)
                rename { aar.nameWithoutExtension + ".jar" }
            }
        }
    }
}

tasks.named<JavaCompile>("compileAgentJava") { options.release = 11 }

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileAgentKotlin") {
    dependsOn(agentAarClasses)
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
        noJdk = true
    }
}

val agentDex by tasks.registering(Exec::class) {
    val classes = agent.output.classesDirs
    val out = layout.buildDirectory.dir("agent/dex")
    inputs.files(classes)
    outputs.dir(out)
    argumentProviders.add {
        listOf(
            "--release", "--min-api", "34",
            "--lib", androidHome.get() + "/platforms/android-35/android.jar",
            "--output", out.get().asFile.also { it.mkdirs() }.path,
        ) + agent.compileClasspath.files.filter { it.extension == "jar" }.flatMap { listOf("--classpath", it.path) } +
            classes.files.flatMap { dir -> dir.walk().filter { it.extension == "class" }.map { it.path }.toList() }
    }
    executable = androidHome.get() + "/build-tools/36.0.0/d8"
}

sourceSets {
    main {
        kotlin.srcDir("examples")
        resources.srcDir(helperApk.map { it.outputs.files.singleFile })
        resources.srcDir(controllerDex.map { it.outputs.files.singleFile })
        resources.srcDir(jvmtiAgent.map { it.outputs.files.singleFile })
        resources.srcDir(jvmtiHelperDex.map { it.outputs.files.singleFile })
    }
    test {
        // The helper's Android-free tree code, tested on the JVM.
        kotlin.srcDir("android-helper/src/common/kotlin")
    }
}

// `bin/bombadil-android`: the adb driver for Android apps.
val androidStartScripts by tasks.registering(CreateStartScripts::class) {
    applicationName = "bombadil-android"
    mainClass.set("me.uzaaft.bombadil.android.AdbAppDriverKt")
    outputDir = layout.buildDirectory.dir("android-scripts").get().asFile
    classpath = tasks.startScripts.get().classpath
}

distributions.main {
    contents {
        into("bin") { from(androidStartScripts) }
    }
}

tasks.test {
    useJUnitPlatform()
}
