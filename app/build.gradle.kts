import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.net.URI
import javax.inject.Inject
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
            // all-in-one: own package and name, so it installs next to the normal build
            applicationIdSuffix = ".mod.all"
            versionNameSuffix = "-all"
            resValue("string", "app_name", "@string/app_name_all")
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
    // exclude (delete immediately after install) built-in pinyin/table IMs and their large dicts:
    // mod ships Rime (白霜拼音 + 九键) + English (keyboard-us) out of the box
    excludeFiles = listOf(
        "cangjie", "erbi", "qxm", "wanfeng",
        "pinyin", "shuangpin", "wbpy", "wbx", "zrm", "db"
    ).map {
        "usr/share/fcitx5/inputmethod/$it.conf"
    } + listOf(
        "usr/share/fcitx5/addon/pinyin.conf",
        "usr/share/fcitx5/addon/pinyinhelper.conf",
        "usr/share/fcitx5/addon/table.conf",
        "usr/share/libime/zh_CN.lm",
        "usr/share/libime/sc.dict",
        "usr/share/libime/zh_CN.lm.predict",
        "usr/share/libime/extb.dict",
        "usr/share/fcitx5/table/wbpy.main.dict",
        "usr/share/fcitx5/table/wbx.main.dict",
        "usr/share/fcitx5/table/zrm.main.dict",
        "usr/share/fcitx5/table/db.main.dict",
        "usr/share/fcitx5/pinyin/chaizi.dict",
        "usr/share/fcitx5/pinyin/sp.dat.example",
        "usr/share/fcitx5/pinyin/symbols",
        // keep usr/share/fcitx5/pinyinhelper/py_table.mb (used by PreeditTone for tone marks)
        "usr/share/fcitx5/pinyinhelper/py_stroke.mb",
    )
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
            "models/reranker/reranker_ctx.int8.onnx|tools/pinyin-rerank/output/reranker_ctx.int8.onnx|https://github.com/clusflah/fcitx5-android-mod/releases/download/ai-models-v1/reranker_ctx.int8.onnx|20196418fbbc5bdcbd141289eb3f21274836926a2a13f718704d4c5a5dc7d570",
            "models/reranker/reranker_score.int8.onnx|tools/pinyin-rerank/output/reranker_score.int8.onnx|https://github.com/clusflah/fcitx5-android-mod/releases/download/ai-models-v1/reranker_score.int8.onnx|1f9e24cd0eb16ee054ca2cd9ce52e16455d9833425cf82822d32cf22e2338e12",
            "models/reranker/reranker_vocab.txt|tools/pinyin-rerank/output/reranker_vocab.txt|https://github.com/clusflah/fcitx5-android-mod/releases/download/ai-models-v1/reranker_vocab.txt|08c42ecabda241dba57c41db91c5fa04dfe8860ee866e801b7a80de3bb984fac",
            "models/reranker/reranker_meta.json|tools/pinyin-rerank/output/reranker_meta.json|https://github.com/clusflah/fcitx5-android-mod/releases/download/ai-models-v1/reranker_meta.json|c08bcdacd88fff03548cc2510dacea4cfb899cbb71879205070548ba43b93a49",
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

// ---- all-in-one: Rime, clipboard-filter and clipboard-sync built into the app (branch all-in-one, see BundledPlugins.kt) ----
// Native plugins (input method engines) are built as usual; their libraries and data files are
// taken from the plugin APKs: lib/<abi>/*.so go into the app's native libraries, assets/** into
// assets/bundled/<plugin>/ (with the plugin's descriptor.json), from where DataManager installs them.
// The Kotlin plugins are libraries (:bundle:*). Release builds only; debug builds stay plain.
val bundledNativePlugins = listOf("rime")

abstract class BundlePluginsTask : DefaultTask() {
    /** plugin name -> its build/outputs/apk/release directory */
    @get:Input
    abstract val apkDirs: MapProperty<String, File>

    @get:InputFiles
    abstract val apkFiles: ConfigurableFileCollection

    @get:InputFiles
    abstract val rootAssets: ConfigurableFileCollection

    /** a Rime configuration laid over the Rime plugin's shared data (rime-frost); may be empty */
    @get:InputFiles
    abstract val rimeData: ConfigurableFileCollection

    /** optional extra incremental Rime dictionaries copied into cn_dicts/ and imported in rime_frost.dict.yaml */
    @get:InputFiles
    abstract val extraRimeDicts: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val libsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @get:Inject
    abstract val archives: ArchiveOperations

    @TaskAction
    fun run() {
        fs.delete { delete(libsDir, assetsDir) }
        apkDirs.get().forEach { (name, dir) ->
            val apk = dir.listFiles { f -> f.extension == "apk" }?.maxByOrNull { it.lastModified() }
                ?: throw GradleException("No APK of plugin $name in $dir")
            fs.copy {
                from(archives.zipTree(apk)) { include("lib/**/*.so") }
                eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
                includeEmptyDirs = false
                duplicatesStrategy = DuplicatesStrategy.EXCLUDE
                into(libsDir)
            }
            fs.copy {
                from(archives.zipTree(apk)) { include("assets/**") }
                eachFile {
                    relativePath = RelativePath(true, "bundled", name, *relativePath.segments.drop(1).toTypedArray())
                }
                includeEmptyDirs = false
                into(assetsDir)
            }
        }
        if (!rimeData.isEmpty) addRimeData(assetsDir.get().asFile.resolve("bundled/rime"))
        fs.copy {
            from(rootAssets)
            into(assetsDir)
        }
    }

    /** Copies [rimeData] into the Rime plugin's rime-data and rewrites its data descriptor. */
    private fun addRimeData(rime: File) {
        val descriptorFile = rime.resolve("descriptor.json")
        @Suppress("UNCHECKED_CAST")
        val old = JsonSlurper().parse(descriptorFile) as Map<String, Any?>
        val rimeDataDir = rime.resolve("usr/share/rime-data")
        fs.copy {
            from(rimeData)
            // keep 白霜全拼 (rime_frost) + 九键 (rime_frost_t9) + English (melt_eng); drop unused schemas/dicts
            exclude(
                "cn_dicts_wb/**",
                "cn_dicts_common/**",
                "stroke.dict.yaml",
                "stroke.schema.yaml",
                "luna_pinyin.dict.yaml",
                "cangjie5.dict.yaml",
                "cangjie5.schema.yaml",
                "cangjie5_express.schema.yaml",
                "bopomofo*.schema.yaml",
                "rime_frost_wubi86.*",
                "rime_frost_moqi_single_xh.*",
                "rime_frost_double_pinyin*.schema.yaml",
                "en_dicts/cn_en_*double_pinyin*.txt",
                "en_dicts/cn_en_flypy.txt",
                "en_dicts/cn_en_mspy.txt",
                "en_dicts/cn_en_sogou.txt",
                "en_dicts/cn_en_abc.txt",
                "en_dicts/cn_en_ziguang.txt",
            )
            includeEmptyDirs = false
            into(rimeDataDir)
        }
        // Also prune default schemas/dicts inherited from the base Rime plugin APK
        rimeDataDir.listFiles()?.forEach { f ->
            if (f.isFile && (
                    f.name.startsWith("luna_pinyin") ||
                    f.name.startsWith("cangjie5") ||
                    f.name.startsWith("bopomofo") ||
                    f.name == "stroke.dict.yaml" ||
                    f.name == "stroke.schema.yaml"
                )) {
                f.delete()
            }
        }
        // Trim default.yaml schema_list to only the bundled 白霜 full-pinyin & T9 schemas
        val defaultYaml = rimeDataDir.resolve("default.yaml")
        if (defaultYaml.exists()) {
            val pruned = defaultYaml.readLines().filterNot { line ->
                val t = line.trimStart()
                t.startsWith("- schema: rime_frost_double_pinyin") ||
                    t.startsWith("- schema: rime_frost_wubi86") ||
                    t.startsWith("- schema: rime_frost_moqi_single_xh")
            }.joinToString("\n") + "\n"
            defaultYaml.writeText(pruned)
        }
        val added = rimeDataDir.list()?.toSet().orEmpty()
        // drop symlinks the new data replaces with real files (rime-data/opencc -> usr/share/opencc)
        @Suppress("UNCHECKED_CAST")
        val symlinks = (old["symlinks"] as? Map<String, String>).orEmpty().filterKeys { key ->
            !key.startsWith("usr/share/rime-data/") ||
                key.removePrefix("usr/share/rime-data/").substringBefore('/') !in added
        }
        if (!extraRimeDicts.isEmpty) {
            val cnDictsDir = rime.resolve("usr/share/rime-data/cn_dicts")
            cnDictsDir.mkdirs()
            fs.copy {
                from(extraRimeDicts)
                into(cnDictsDir)
            }
            val frostDict = rime.resolve("usr/share/rime-data/rime_frost.dict.yaml")
            if (!frostDict.exists()) {
                throw GradleException("Expected rime_frost.dict.yaml in ${frostDict.absolutePath}")
            }
            val text = frostDict.readText()
            if (!text.contains("cn_dicts/mod_extra")) {
                val anchor = "  - cn_dicts/ext"
                if (!text.contains(anchor)) {
                    throw GradleException("Expected '$anchor' import in rime_frost.dict.yaml")
                }
                frostDict.writeText(text.replaceFirst(anchor, "$anchor\n  - cn_dicts/mod_extra"))
            }
        }
        // same format as DataDescriptorPlugin (:build-logic): path -> sha256, "" for directories
        val files = sortedMapOf<String, String>()
        rime.walkTopDown().filter { it != rime && it != descriptorFile }.forEach { f ->
            files[f.relativeTo(rime).invariantSeparatorsPath] = if (f.isDirectory) "" else sha256(f.readBytes())
        }
        val sha = sha256((files + symlinks).entries.joinToString { it.key + it.value }.toByteArray())
        descriptorFile.writeText(
            JsonOutput.toJson(mapOf("sha256" to sha, "files" to files, "symlinks" to symlinks))
        )
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

// 白霜拼音 (gaboolic/rime-frost, GPL-3.0) as the built-in Rime configuration: downloaded at a fixed
// commit and checked against a hash of its files (archives from GitHub aren't byte-stable).
// Left out: others/ (images, word lists for maintenance), the unused Tencent dictionary, README.
// To update: change the commit, then the hash (sha256 of "path sha256\n" lines, sorted by path).
val rimeFrostCommit = "b356b525200627201730b0f13f52a6b7a1500193"
val rimeFrostContentSha256 = "d13e7e9e3e91a69158cc74b67b030504b83f2d07e129944def3639e1a0dbb5ce"

abstract class FetchRimeFrostTask : DefaultTask() {
    @get:Input
    abstract val commit: Property<String>

    @get:Input
    abstract val contentSha256: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @get:Inject
    abstract val archives: ArchiveOperations

    @TaskAction
    fun run() {
        val archive = temporaryDir.resolve("rime-frost.tar.gz")
        val url = "https://github.com/gaboolic/rime-frost/archive/${commit.get()}.tar.gz"
        logger.lifecycle("Downloading $url")
        URI(url).toURL().openStream().use { i -> archive.outputStream().use { o -> i.copyTo(o) } }
        val out = outputDir.get().asFile
        fs.delete { delete(out) }
        fs.copy {
            from(archives.tarTree(archives.gzip(archive)))
            exclude("*/others/**", "*/README.md", "*/cn_dicts/tencent.dict.yaml", "*/.*", "*/.*/**")
            eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
            includeEmptyDirs = false
            into(out)
        }
        archive.delete()
        val md = MessageDigest.getInstance("SHA-256")
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        val lines = out.walkTopDown().filter { it.isFile }
            .map { it.relativeTo(out).invariantSeparatorsPath to it }
            .sortedBy { it.first }
            .joinToString("") { (path, f) -> "$path ${hex(MessageDigest.getInstance("SHA-256").digest(f.readBytes()))}\n" }
        val actual = hex(md.digest(lines.toByteArray()))
        if (actual != contentSha256.get()) throw GradleException("rime-frost content hash mismatch: $actual")
    }
}

val fetchRimeFrost = tasks.register<FetchRimeFrostTask>("fetchRimeFrost") {
    commit.set(rimeFrostCommit)
    contentSha256.set(rimeFrostContentSha256)
    outputDir.set(layout.buildDirectory.dir("rime-frost"))
}

val extraRimeDictUrl =
    "https://github.com/clusflah/fcitx5-android-mod/releases/download/ai-models-v1/mod_extra.dict.yaml"
val extraRimeDictSha256 = "6c3a1721cc026869c7d6e3057cf02289dc1279ccc596082dcfdf80ba4fdbd164"

abstract class FetchExtraRimeDictTask : DefaultTask() {
    @get:Input
    abstract val dictUrl: Property<String>

    @get:Input
    abstract val expectedSha256: Property<String>

    @get:Internal
    abstract val repoRootDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private fun fileSha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    @TaskAction
    fun run() {
        val outDir = outputDir.get().asFile
        outDir.mkdirs()
        val dest = outDir.resolve("mod_extra.dict.yaml")
        val want = expectedSha256.get()
        if (dest.exists() && fileSha256(dest) == want) return

        val localSrc = repoRootDir.get().asFile.resolve("tools/rime-extra-dict/output/mod_extra.dict.yaml")
        if (localSrc.exists() && fileSha256(localSrc) == want) {
            localSrc.copyTo(dest, overwrite = true)
            return
        }

        val url = dictUrl.get()
        logger.lifecycle("Downloading $url")
        val tmp = outDir.resolve("mod_extra.dict.yaml.part")
        URI(url).toURL().openStream().use { input ->
            tmp.outputStream().use { out -> input.copyTo(out) }
        }
        val actual = fileSha256(tmp)
        if (actual != want) {
            tmp.delete()
            throw GradleException("mod_extra.dict.yaml checksum mismatch: expected=$want actual=$actual")
        }
        if (dest.exists()) dest.delete()
        check(tmp.renameTo(dest)) { "Failed to rename $tmp to $dest" }
    }
}

val fetchExtraRimeDict = tasks.register<FetchExtraRimeDictTask>("fetchExtraRimeDict") {
    dictUrl.set(extraRimeDictUrl)
    expectedSha256.set(extraRimeDictSha256)
    repoRootDir.set(rootProject.layout.projectDirectory)
    outputDir.set(layout.buildDirectory.dir("rime-extra-dict"))
}

val bundlePlugins = tasks.register<BundlePluginsTask>("bundlePlugins") {
    bundledNativePlugins.forEach { p ->
        dependsOn(":plugin:$p:assembleRelease")
        val dir = rootDir.resolve("plugin/$p/build/outputs/apk/release")
        apkDirs.put(p, dir)
        apkFiles.from(fileTree(dir) { include("*.apk") })
    }
    // ClearURLs rules read by the clipboard filter from the app's assets
    rootAssets.from(rootDir.resolve("plugin/clipboard-filter/ClearURLsRules/data.min.json"))
    rimeData.from(fetchRimeFrost.flatMap { it.outputDir })
    extraRimeDicts.from(fetchExtraRimeDict.flatMap { it.outputDir })
    libsDir.set(layout.buildDirectory.dir("generated/bundled/jniLibs"))
    assetsDir.set(layout.buildDirectory.dir("generated/bundled/assets"))
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(bundlePlugins, BundlePluginsTask::libsDir)
        variant.sources.assets?.addGeneratedSourceDirectory(bundlePlugins, BundlePluginsTask::assetsDir)
    }
}

dependencies {
    implementation(project(":bundle:clipboard-filter"))
    implementation(project(":bundle:clipboard-sync"))
}
