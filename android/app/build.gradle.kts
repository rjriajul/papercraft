import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.papercraft"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "org.papercraft"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }
    buildFeatures { compose = true }
    // One debug key for every machine and CI run, so a new debug APK installs over the old one.
    signingConfigs { getByName("debug") { storeFile = file("debug.keystore") } }
    // Limit: release builds use the debug key, for speed tests only; a real upload key lifts it before any store release.
    buildTypes { release { signingConfig = signingConfigs.getByName("debug") } }
}

/** Runs `cargo <cargoArgs>` in core/. Gradle skips it while [sources] and the output are unchanged. */
abstract class Cargo : DefaultTask() {
    @get:Input abstract val cargoArgs: ListProperty<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:Internal abstract val coreDir: DirectoryProperty
    @get:Internal abstract val ndkDir: DirectoryProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction fun run() {
        exec.exec {
            workingDir = coreDir.get().asFile
            environment("ANDROID_NDK_HOME", ndkDir.get().asFile)
            commandLine(listOf("cargo") + cargoArgs.get())
        }
    }
}

val core = rootProject.layout.projectDirectory.dir("../core")
val rustLibs = layout.buildDirectory.dir("rust/jniLibs")
val rustBindings = layout.buildDirectory.dir("rust/kotlin")
tasks.withType<Cargo>().configureEach {
    coreDir.set(core)
    ndkDir.set(androidComponents.sdkComponents.ndkDirectory)
}

// Fast local builds: `./gradlew installDebug -Pabi=x86_64` builds only that ABI (comma list), without LTO and
// with incremental compiling. Android Studio's Run button does the same for the device it installs on.
// CI and release builds get every ABI, fully optimized.
val rustTarget = mapOf("arm64-v8a" to "aarch64-linux-android", "x86_64" to "x86_64-linux-android")
val fastAbis = providers.gradleProperty("abi").orNull?.split(',')
    ?: providers.gradleProperty("android.injected.build.abi").orNull?.split(',')
        ?.filter { it in rustTarget }?.take(1)?.ifEmpty { null }
val abis = fastAbis ?: listOf("arm64-v8a", "x86_64")

val buildRust = tasks.register<Cargo>("buildRust") {
    sources.from(core.dir("src"), core.file("Cargo.toml"), core.file("Cargo.lock"))
    outputDir.set(rustLibs)
    cargoArgs.set(
        listOf("ndk") + abis.flatMap { listOf("-t", it) } + listOf("--platform", "26",
            "-o", rustLibs.get().asFile.path, "build", "--release") +
            (if (fastAbis == null) emptyList() else listOf(
                "--config", "profile.release.lto=false", "--config", "profile.release.codegen-units=16",
                "--config", "profile.release.incremental=true",
            ))
    )
    val libs = rustLibs.get().asFile
    // Clear libs left from an earlier build with other ABIs, so the APK never ships a stale one.
    doFirst { libs.deleteRecursively() }
    // cargo-ndk copies every .so the build makes (some engine crates are cdylibs too); the app loads only ours.
    doLast { libs.walk().filter { it.isFile && it.name != "libpapercraft_core.so" }.forEach { it.delete() } }
}

val rustKotlinBindings = tasks.register<Cargo>("rustKotlinBindings") {
    dependsOn(buildRust)
    val library = "target/${rustTarget.getValue(abis.first())}/release/libpapercraft_core.so"
    sources.from(core.file(library), core.file("uniffi.toml"))
    outputDir.set(rustBindings)
    cargoArgs.set(listOf(
        "run", "-q", "-p", "uniffi-bindgen", "--", "generate", "--library", library,
        "--language", "kotlin", "--no-format", "--out-dir", rustBindings.get().asFile.path,
    ))
}

/**
 * Downloads one bblanchon/pdfium-binaries archive per ABI, checks its SHA-256 and unpacks its libpdfium.so
 * into [outputDir]/<abi>/. Gradle skips it while the inputs and the output are unchanged.
 */
abstract class PdfiumLibs : DefaultTask() {
    /** The chromium/<release> tag; it must match the `pdfium_<release>` feature of pdfium-render in core/Cargo.toml. */
    @get:Input abstract val release: Property<String>
    /** ABI to "<archive name> <sha256>". */
    @get:Input abstract val archives: MapProperty<String, String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
    @get:Inject abstract val archiveOps: ArchiveOperations
    @get:Inject abstract val fileOps: FileSystemOperations

    @TaskAction fun run() {
        val out = outputDir.get().asFile
        fileOps.delete { delete(out) }
        for ((abi, spec) in archives.get()) {
            val (name, sha256) = spec.split(' ')
            val url = "https://github.com/bblanchon/pdfium-binaries/releases/download/chromium/${release.get()}/$name"
            val tgz = File(temporaryDir, name)
            URI(url).toURL().openStream().use { input -> tgz.outputStream().use { input.copyTo(it) } }
            val actual = MessageDigest.getInstance("SHA-256").digest(tgz.readBytes()).joinToString("") { "%02x".format(it) }
            check(actual == sha256) { "$url has SHA-256 $actual, expected $sha256" }
            fileOps.copy {
                from(archiveOps.tarTree(archiveOps.gzip(tgz)))
                include("lib/libpdfium.so")
                eachFile { path = "libpdfium.so" }
                includeEmptyDirs = false
                into(File(out, abi))
            }
        }
    }
}

val pdfiumLibs = tasks.register<PdfiumLibs>("pdfiumLibs") {
    release.set("8125")
    archives.set(mapOf(
        "arm64-v8a" to "pdfium-android-arm64.tgz 0495e57163429937caaee1bdd9b07924a7098dbd51d1b97645d124e349f097b4",
        "x86_64" to "pdfium-android-x64.tgz bd68707f29f2316c20f9d5c793b8731796a4a65408ac4d3c30bc606390354e41",
    ).filterKeys { it in abis })
    outputDir.set(layout.buildDirectory.dir("pdfium/jniLibs"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildRust, Cargo::outputDir)
        variant.sources.jniLibs?.addGeneratedSourceDirectory(pdfiumLibs, PdfiumLibs::outputDir)
        variant.sources.kotlin?.addGeneratedSourceDirectory(rustKotlinBindings, Cargo::outputDir)
    }
}

// Lists every JVM unit test in the CI log.
tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("net.java.dev.jna:jna:5.19.1@aar") // UniFFI's Kotlin code calls Rust through JNA
    testImplementation("junit:junit:4.13.2")
}
