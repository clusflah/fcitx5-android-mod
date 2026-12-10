import java.net.URI
import java.security.MessageDigest

plugins {
    id("org.fcitx.fcitx5.android.app-convention")
    id("org.fcitx.fcitx5.android.native-app-convention")
    id("org.fcitx.fcitx5.android.build-metadata")
    id("org.fcitx.fcitx5.android.data-descriptor")
    id("org.fcitx.fcitx5.android.fcitx-component")
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "org.fcitx.fcitx5.android"

    defaultConfig {
        applicationId = "org.fcitx.fcitx5.android"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        @Suppress("UnstableApiUsage")
        externalNativeBuild {
            cmake {
                targets(
                    // jni
                    "native-lib",
                    // copy fcitx5 built-in addon libraries
                    "copy-fcitx5-modules",
                    // android specific modules
                    "androidfrontend",
                    "androidkeyboard",
                    "androidnotification"
                )
            }
        }
    }

    buildFeatures {
        viewBinding = true
        resValues = true
    }

    buildTypes {
        release {
            resValue("mipmap", "app_icon", "@mipmap/ic_launcher")
            resValue("mipmap", "app_icon_round", "@mipmap/ic_launcher_round")
            resValue("string", "app_name", "@string/app_name_release")
            proguardFile("proguard-rules.pro")
        }
        debug {
            resValue("mipmap", "app_icon", "@mipmap/ic_launcher_debug")
            resValue("mipmap", "app_icon_round", "@mipmap/ic_launcher_round_debug")
            resValue("string", "app_name", "@string/app_name_debug")
        }
    }

    androidResources {
        @Suppress("UnstableApiUsage")
        generateLocaleConfig = true
    }
}

fcitxComponent {
    includeLibs = listOf(
        "fcitx5",
        "fcitx5-lua",
        "libime",
        "fcitx5-chinese-addons"
    )
    // exclude (delete immediately after install) tables that nobody would use
    excludeFiles = listOf("cangjie", "erbi", "qxm", "wanfeng").map {
        "usr/share/fcitx5/inputmethod/$it.conf"
    }
    installPrebuiltAssets = true
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    ksp(project(":codegen"))
    implementation(project(":lib:fcitx5"))
    implementation(project(":lib:fcitx5-lua"))
    implementation(project(":lib:libime"))
    implementation(project(":lib:fcitx5-chinese-addons"))
    implementation(project(":lib:common"))
    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.autofill)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.coordinatorlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.livedata)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.common)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.navigation.ui)
    implementation(libs.androidx.paging)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.recyclerview)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    implementation(libs.androidx.startup)
    implementation(libs.androidx.viewpager2)
    implementation(libs.material)
    implementation(libs.arrow.core)
    implementation(libs.arrow.functions)
    implementation(libs.imagecropper)
    implementation(libs.flexbox)
    implementation(libs.dependency)
    implementation(libs.timber)
    implementation(libs.splitties.bitflags)
    implementation(libs.splitties.dimensions)
    implementation(libs.splitties.resources)
    implementation(libs.splitties.views.dsl)
    implementation(libs.splitties.views.dsl.appcompat)
    implementation(libs.splitties.views.dsl.constraintlayout)
    implementation(libs.splitties.views.dsl.coordinatorlayout)
    implementation(libs.splitties.views.dsl.recyclerview)
    implementation(libs.splitties.views.recyclerview)
    implementation(libs.aboutlibraries.core)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.lifecycle.testing)
    androidTestImplementation(libs.junit)
}

// ---- mod: sherpa-onnx for offline voice input (SenseVoice), see OfflineVoice.kt ----
// The AAR (~48 MB, all ABIs) is downloaded once at configuration time instead of being committed,
// and verified against its SHA-256. Uses Gradle's proxy settings (systemProp.https.proxyHost …).
val sherpaOnnxVersion = "1.13.8"
val sherpaOnnxSha256 = "633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96"
val sherpaOnnxAar = file("libs/sherpa-onnx-$sherpaOnnxVersion.aar")
fun sha256Of(f: File): String = MessageDigest.getInstance("SHA-256")
    .digest(f.readBytes()).joinToString("") { b -> "%02x".format(b) }
if (!sherpaOnnxAar.exists() || sha256Of(sherpaOnnxAar) != sherpaOnnxSha256) {
    val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaOnnxVersion/sherpa-onnx-$sherpaOnnxVersion.aar"
    logger.lifecycle("Downloading $url")
    sherpaOnnxAar.parentFile.mkdirs()
    val tmp = File(sherpaOnnxAar.path + ".part")
    URI(url).toURL().openStream().use { input -> tmp.outputStream().use { out -> input.copyTo(out) } }
    check(sha256Of(tmp) == sherpaOnnxSha256) { "sherpa-onnx AAR checksum mismatch" }
    tmp.renameTo(sherpaOnnxAar)
}
dependencies {
    implementation(files(sherpaOnnxAar))
}
android {
    packaging {
        jniLibs {
            // only libsherpa-onnx-jni.so + libonnxruntime.so are used from Kotlin
            excludes += setOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
        }
    }
}

// ---- mod: built-in offline ONNX models (prediction + pinyin typo correction) ----
abstract class BundleAiModelsTask : DefaultTask() {
    @get:Input
    abstract val modelSpecs: ListProperty<String>

    @get:Internal
    abstract val cacheDir: DirectoryProperty

    @get:Internal
    abstract val repoRootDir: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    private fun streamSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @TaskAction
    fun run() {
        val outRoot = assetsDir.get().asFile
        if (outRoot.exists()) outRoot.deleteRecursively()
        outRoot.mkdirs()

        val cacheRoot = cacheDir.get().asFile
        cacheRoot.mkdirs()
        val repoRoot = repoRootDir.get().asFile

        for (spec in modelSpecs.get()) {
            val parts = spec.split("|")
            require(parts.size == 4) { "Invalid model spec: $spec" }
            val (assetRel, localRel, url, expectedSha) = parts
            val fileName = File(assetRel).name
            val cached = File(cacheRoot, fileName)
            val localSrc = File(repoRoot, localRel)

            if (!cached.exists() || streamSha256(cached) != expectedSha) {
                if (localSrc.exists() && streamSha256(localSrc) == expectedSha) {
                    localSrc.copyTo(cached, overwrite = true)
                } else {
                    logger.lifecycle("Downloading $url")
                    val tmp = File(cacheRoot, "$fileName.part")
                    URI(url).toURL().openStream().use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out) }
                    }
                    val actual = streamSha256(tmp)
                    check(actual == expectedSha) {
                        "Checksum mismatch for $fileName: expected=$expectedSha actual=$actual"
                    }
                    if (cached.exists()) cached.delete()
                    check(tmp.renameTo(cached)) { "Failed to rename $tmp to $cached" }
                }
            }

            val dest = File(outRoot, assetRel)
            dest.parentFile.mkdirs()
            cached.copyTo(dest, overwrite = true)
        }
    }
}

val bundleAiModels = tasks.register<BundleAiModelsTask>("bundleAiModels") {
    cacheDir.set(layout.projectDirectory.dir("libs/ai-models"))
    repoRootDir.set(rootProject.layout.projectDirectory)
    assetsDir.set(layout.buildDirectory.dir("generated/ai-models/assets"))
    modelSpecs.set(
        listOf(
            "models/ime_predict/model.int8.onnx|tools/offline-predict/output/model.int8.onnx|https://github.com/clusflah/fcitx5-android-mod/releases/download/ai-models-v1/model.int8.onnx|dc49ce290e6a3334d8c3d816e4c09a0b1cbd1ac23d79c1cf98cd617f438d898a",
            "models/ime_predict/vocab.tsv|tools/offline-predict/output/vocab.tsv|https://github.com/clusflah/fcitx5-android-mod/releases/download/ai-models-v1/vocab.tsv|8b2bcb1b3741eed8fb0a7b6214c8aff5983fea7d5b0ce1ed6791870b7c4ba939",
            "models/pinyin_typo/typo_model.int8.onnx|tools/pinyin-typo/output/typo_model.int8.onnx|https://github.com/clusflah/fcitx5-android-mod/releases/download/ai-models-v1/typo_model.int8.onnx|fa5ee24e15404943647b458ab3971538cf937f7f1b1f58e7766228ecd829e6c9",
        )
    )
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(bundleAiModels, BundleAiModelsTask::assetsDir)
    }
}

configurations {
    all {
        // remove Baseline Profile Installer or whatever it is...
        exclude(group = "androidx.profileinstaller", module = "profileinstaller")
        // remove unwanted splitties libraries...
        exclude(group = "com.louiscad.splitties", module = "splitties-appctx")
        exclude(group = "com.louiscad.splitties", module = "splitties-systemservices")
    }
}
