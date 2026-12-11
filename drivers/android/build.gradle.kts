plugins {
    kotlin("jvm") version "2.2.20"
    kotlin("plugin.serialization") version "2.2.20"
    application
}

group = "me.uzaaft.bombadil"
version = "0.1.0"

repositories { mavenCentral() }

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation(kotlin("test"))
}

kotlin { jvmToolchain(21) }

application {
    mainClass.set("me.uzaaft.bombadil.example.CounterDriverKt")
}

val androidHome = providers.environmentVariable("ANDROID_HOME")
val androidJar = files(androidHome.map { "$it/platforms/android-35/android.jar" })

fun androidDeviceSourceSet(name: String, vararg srcDirs: String): SourceSet {
    val ss = sourceSets.create(name) { kotlin.srcDirs(*srcDirs) }
    val cap = name.replaceFirstChar(Char::uppercase)
    dependencies { "${name}CompileOnly"(androidJar) }
    tasks.named<JavaCompile>("compile${cap}Java") { options.release = 11 }
    tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compile${cap}Kotlin") {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
            noJdk = true
        }
    }
    return ss
}

val helper = androidDeviceSourceSet("helper", "android-helper/src/main/kotlin", "android-helper/src/common/kotlin")
val controller = androidDeviceSourceSet("controller", "android-controller/src/main/kotlin")
val jvmti = androidDeviceSourceSet("jvmti", "android-jvmti/src/main/kotlin", "android-helper/src/common/kotlin")

fun registerDeviceExec(
    name: String,
    script: String,
    ss: SourceSet,
    workDir: String,
    outDir: String,
    outFile: String,
    extraInputs: List<String>,
) = tasks.register<Exec>(name) {
    val classes = ss.output.classesDirs
    val libs = configurations["${ss.name}RuntimeClasspath"]
    val work = layout.buildDirectory.dir(workDir)
    val artifact = layout.buildDirectory.file(outFile)
    inputs.files(classes, libs, script, *extraInputs.toTypedArray())
    outputs.dir(layout.buildDirectory.dir(outDir))
    argumentProviders.add {
        listOf(script, work.get().asFile.path, artifact.get().asFile.path) + (classes.files + libs.files).map { it.path }
    }
    executable = "bash"
}

val helperApk = registerDeviceExec(
    "helperApk", "android-helper/build.sh", helper,
    "helper/work", "helper/apk", "helper/apk/me/uzaaft/bombadil/android/bombadil-helper.apk",
    listOf("android-helper/AndroidManifest.xml", "android-helper/rules.pro"),
)

val controllerDex = registerDeviceExec(
    "controllerDex", "android-controller/build.sh", controller,
    "controller/work", "controller/dex", "controller/dex/me/uzaaft/bombadil/android/bombadil-controller.dex",
    listOf("android-controller/rules.pro"),
)

val jvmtiHelperDex = registerDeviceExec(
    "jvmtiHelperDex", "android-jvmti/build-dex.sh", jvmti,
    "jvmti/work", "jvmti/dex", "jvmti/dex/me/uzaaft/bombadil/android/bombadil-jvmti-helper.dex",
    listOf("android-jvmti/rules.pro"),
)

val jvmtiAgent by tasks.registering(Exec::class) {
    val out = layout.buildDirectory.dir("jvmti/agent")
    inputs.files("android-jvmti/jvmti_agent.cpp", "android-jvmti/build-native.sh")
    outputs.dir(out)
    argumentProviders.add { listOf("android-jvmti/build-native.sh", out.get().asFile.path) }
    executable = "bash"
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
        kotlin.srcDir("android-helper/src/common/kotlin")
    }
}

val androidStartScripts by tasks.registering(CreateStartScripts::class) {
    applicationName = "bombadil-android"
    mainClass.set("me.uzaaft.bombadil.android.AdbAppDriverKt")
    outputDir = layout.buildDirectory.dir("android-scripts").get().asFile
    classpath = tasks.startScripts.get().classpath
}

distributions.main { contents { into("bin") { from(androidStartScripts) } } }

tasks.test { useJUnitPlatform() }
