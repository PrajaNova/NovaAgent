import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    // The Flutter Gradle plugin must come after the Android and Kotlin plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

/** The repo root (Cargo workspace, packages/, scripts/, .env): this project is apps/flutter/nova_app/android. */
val repoRoot: File = rootProject.file("../../../..")

/**
 * Reads `key` from the git-ignored root `.env` (lines of `key=value`, `#` comments and blanks skipped).
 * Returns "" when the file or key is absent. The value is escaped for safe inlining into a Kotlin string
 * literal via buildConfigField.
 */
fun envValue(key: String): String {
    val env = File(repoRoot, ".env")
    if (!env.isFile) return ""
    val raw = env.readLines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.substringBefore('=').trim() == key }
        .map { it.substringAfter('=').trim() }
        .firstOrNull()
        ?: return ""
    // Strip one layer of surrounding single or double quotes, as .env files commonly wrap values.
    val unquoted = if (raw.length >= 2 && (raw.first() == '"' || raw.first() == '\'') && raw.last() == raw.first()) {
        raw.substring(1, raw.length - 1)
    } else {
        raw
    }
    return unquoted.replace("\\", "\\\\").replace("\"", "\\\"")
}

android {
    namespace = "com.prajanova.agent"
    compileSdk = 36
    // Same NDK as scripts/build-core-android.sh, so the packager can strip libnova_ffi.so.
    ndkVersion = "27.1.12297006"

    defaultConfig {
        applicationId = "com.prajanova.agent"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += "arm64-v8a"
        }
        // Brave Search token for web_search, read from the git-ignored root .env (key `brave_token`).
        // Absent or empty -> the tool reports it isn't set up; the build never fails for a missing token.
        buildConfigField("String", "BRAVE_TOKEN", "\"${envValue("brave_token")}\"")
    }

    buildTypes {
        debug {
            // `-PfakeAgent` swaps in a scripted engine for screenshots; the class only exists in src/debug.
            buildConfigField("boolean", "FAKE_AGENT", project.hasProperty("fakeAgent").toString())
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "gguf"
    }

    packaging {
        jniLibs {
            // llama.cpp dlopens libadreno-opencl-kernels.so by name from nativeLibraryDir.
            useLegacyPackaging = true
            // JNA ships copies for ABIs the NDK has no strip tool for; the APK is arm64-only anyway.
            excludes += setOf("lib/armeabi/**", "lib/mips/**", "lib/mips64/**")
            // `flutter build apk` asks for every Flutter ABI in debug; keep the APK arm64-only like the Rust core.
            excludes += setOf("lib/armeabi-v7a/**", "lib/x86/**", "lib/x86_64/**")
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("jna.library.path", File(repoRoot, "target/debug").absolutePath)
        }
    }

    sourceSets {
        getByName("main") {
            kotlin.srcDir(layout.buildDirectory.dir("generated/uniffi").get().asFile)
            assets.srcDir(files(layout.buildDirectory.dir("generated/skillAssets")).builtBy("syncSkillsAssets"))
            assets.srcDir(files(layout.buildDirectory.dir("generated/embedAssets")).builtBy("syncEmbedAssets"))
        }
    }
}

kotlin {
    jvmToolchain(17)
}

// sherpa-onnx AAR: not committed. fetchSherpaAar downloads it and verifies the size + SHA-256
// pinned in gradle/sherpa-aar.properties.
val sherpaProps = Properties().apply {
    rootProject.file("gradle/sherpa-aar.properties").inputStream().use { load(it) }
}
val sherpaAar = file("libs/${sherpaProps.getProperty("file")}")

val fetchSherpaAar = tasks.register<FetchVerifiedFile>("fetchSherpaAar") {
    description = "Downloads the sherpa-onnx AAR into app/libs/ and verifies its pinned SHA-256."
    url.set(sherpaProps.getProperty("url"))
    expectedSize.set(sherpaProps.getProperty("size").toLong())
    expectedSha256.set(sherpaProps.getProperty("sha256"))
    output.set(sherpaAar)
}
tasks.named("preBuild") { dependsOn(fetchSherpaAar) }

val buildRustCoreHost = tasks.register<Exec>("buildRustCoreHost") {
    description = "Builds the Rust core for the host and generates UniFFI Kotlin bindings."
    val coreDir = repoRoot
    val osName = System.getProperty("os.name").lowercase()
    val libName = when {
        osName.contains("mac") -> "libnova_ffi.dylib"
        osName.contains("win") -> "nova_ffi.dll"
        else -> "libnova_ffi.so"
    }
    val hostLib = File(coreDir, "target/debug/$libName")
    val outDir = layout.buildDirectory.dir("generated/uniffi").get().asFile
    workingDir = coreDir
    commandLine(
        "bash",
        "-c",
        """
        cargo build -p nova-ffi &&
        cargo run -p nova-ffi --features bindgen-cli --bin uniffi-bindgen -- generate --library "${hostLib.absolutePath}" --language kotlin --no-format --out-dir "${outDir.absolutePath}"
        """.trimIndent(),
    )
}
tasks.named("preBuild") { dependsOn(buildRustCoreHost) }
tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
    dependsOn(buildRustCoreHost)
}

val syncSkillsAssets = tasks.register<Sync>("syncSkillsAssets") {
    description = "Copies shared skills from packages/skills into APK assets/skills."
    from(File(repoRoot, "packages/skills"))
    into(layout.buildDirectory.dir("generated/skillAssets/skills"))
}
tasks.named("preBuild") { dependsOn(syncSkillsAssets) }

val fetchEmbedModel = tasks.register<Exec>("fetchEmbedModel") {
    description = "Ensures models/embed/bge-small-en-v1.5-q8_0.gguf is present with the pinned SHA-256."
    workingDir = repoRoot
    commandLine("bash", "scripts/fetch-embed-model.sh")
    outputs.file(File(repoRoot, "models/embed/bge-small-en-v1.5-q8_0.gguf"))
}

val syncEmbedAssets = tasks.register<Sync>("syncEmbedAssets") {
    description = "Copies the embedding model into APK assets/embed."
    dependsOn(fetchEmbedModel)
    from(File(repoRoot, "models/embed/bge-small-en-v1.5-q8_0.gguf"))
    into(layout.buildDirectory.dir("generated/embedAssets/embed"))
}
tasks.named("preBuild") { dependsOn(syncEmbedAssets) }

val buildRustCore = tasks.register<Exec>("buildRustCore") {
    description = "Builds the Rust core for arm64-v8a."
    workingDir = repoRoot
    commandLine("bash", "scripts/build-core-android.sh")
    outputs.file(file("src/main/jniLibs/arm64-v8a/libnova_ffi.so"))
    outputs.upToDateWhen { false }
}
tasks.matching {
    (it.name.startsWith("merge") && (it.name.endsWith("JniLibFolders") || it.name.endsWith("NativeLibs"))) ||
        (it.name.startsWith("strip") && it.name.endsWith("DebugSymbols"))
}.configureEach {
    dependsOn(buildRustCore)
}

dependencies {
    implementation(libs.jna) { artifact { type = "aar" } }
    testImplementation(libs.jna)
    implementation(files(sherpaAar).builtBy(fetchSherpaAar))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // BouncyCastle is only for encrypted PDFs (~8 MB); without it those fail and read_file says it can't read them.
    implementation(libs.pdfbox.android) { exclude(group = "org.bouncycastle") }

    implementation(libs.androidx.work.runtime.ktx)

    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.robolectric)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.commons.compress)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
}

/**
 * Downloads [url] to [output] via a temp file, verifying [expectedSize] and [expectedSha256] before an
 * atomic move. Skips the download when [output] already verifies; fails (deleting the temp) on mismatch.
 */
abstract class FetchVerifiedFile : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val expectedSize: Property<Long>
    @get:Input abstract val expectedSha256: Property<String>
    @get:OutputFile abstract val output: RegularFileProperty

    @TaskAction
    fun fetch() {
        val dest = output.get().asFile
        if (dest.isFile && mismatch(dest) == null) return
        dest.parentFile.mkdirs()
        val tmp = File(temporaryDir, "${dest.name}.part")
        try {
            logger.lifecycle("Downloading ${url.get()}")
            URI(url.get()).toURL().openStream().use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            mismatch(tmp)?.let { throw GradleException("Downloaded ${dest.name} failed verification: $it") }
            Files.move(
                tmp.toPath(), dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
            )
        } finally {
            tmp.delete()
        }
    }

    /** Returns a description of the mismatch, or null when [file] matches the pinned size and hash. */
    private fun mismatch(file: File): String? {
        val size = file.length()
        if (size != expectedSize.get()) return "size $size, expected ${expectedSize.get()}"
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        return if (sha == expectedSha256.get()) null else "SHA-256 $sha, expected ${expectedSha256.get()}"
    }
}

flutter {
    // The Dart app: apps/flutter/nova_app (lib/main.dart).
    source = "../.."
}
