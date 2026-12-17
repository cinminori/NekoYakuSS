import java.security.MessageDigest
import java.util.Base64
import java.util.Properties

/**
 * release 簽章：從專案根目錄的 keystore.properties（不進 repo）或環境變數讀取。
 * 兩者都沒有時 release 照樣能編，只是不簽章（app-release-unsigned.apk）。
 * keystore.properties 格式見 keystore.properties.example。
 */
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(key: String, env: String): String? =
    keystoreProps.getProperty(key)?.takeIf { it.isNotBlank() } ?: System.getenv(env)?.takeIf { it.isNotBlank() }
val releaseStoreFile = signingValue("storeFile", "NEKOYAKU_KEYSTORE")

/**
 * 翻譯提示詞檔：完整版不在這個 repo 裡。依序找 -Pnekoyakuss.prompts、local.properties 的 prompts.file、
 * 旁邊的 ../NekoYakuSS-private/prompts.txt；都沒有就用 app/prompts.sample.txt（簡化版，能編能翻）。
 */
val promptsFile: File = run {
    val local = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    val configured = (findProperty("nekoyakuss.prompts") as String?) ?: local.getProperty("prompts.file")
    if (configured != null) {
        // 明講了路徑卻找不到：直接報錯，不要默默退回簡化版
        rootProject.file(configured).also { require(it.exists()) { "找不到提示詞檔：$it" } }
    } else {
        rootProject.file("../NekoYakuSS-private/prompts.txt").takeIf { it.exists() } ?: file("prompts.sample.txt")
    }
}

/**
 * 把提示詞檔編碼成 PromptData.kt：XOR 後轉 base64，不以明文進 APK（只擋得住隨手翻看）。
 * 檔案格式：「===== 名稱」開始一段、「%%」開頭的行是註解；名稱必須跟 prompts.sample.txt 完全一樣。
 */
abstract class GeneratePrompts : DefaultTask() {
    @get:InputFile abstract val source: RegularFileProperty
    @get:InputFile abstract val sample: RegularFileProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        fun sections(file: File): Map<String, String> {
            val out = LinkedHashMap<String, MutableList<String>>()
            var current: MutableList<String>? = null
            file.readLines().filterNot { it.startsWith("%%") }.forEach { line ->
                if (line.startsWith("===== ")) current = out.getOrPut(line.removePrefix("===== ").trim()) { mutableListOf() }
                else current?.add(line) ?: require(line.isBlank()) { "${file.name}：第一個 ===== 之前有內容" }
            }
            return out.mapValues { it.value.joinToString("\n").trim('\n') }
        }
        val src = source.get().asFile
        val prompts = sections(src)
        val expected = sections(sample.get().asFile).keys
        require(prompts.keys == expected) {
            "${src.name} 的段落名稱跟 prompts.sample.txt 不一致：缺 ${expected - prompts.keys}、多 ${prompts.keys - expected}"
        }
        val bytes = groovy.json.JsonOutput.toJson(prompts).toByteArray()
        val key = MessageDigest.getInstance("SHA-256").digest(bytes).copyOf(16)
        val mixed = ByteArray(bytes.size) { (bytes[it].toInt() xor key[it % key.size].toInt()).toByte() }
        // 一個字串常數最多 65535 位元組：切成幾段
        val chunks = Base64.getEncoder().encodeToString(mixed).chunked(20000)
        val dir = outputDir.get().asFile.resolve("com/nekoyaku/ss/ai").apply { mkdirs() }
        dir.resolve("PromptData.kt").writeText(
            "package com.nekoyaku.ss.ai\n\n/** 建置時由 generatePrompts 產生，不要手改。 */\ninternal object PromptData {\n" +
                "    val KEY = byteArrayOf(${key.joinToString()})\n" +
                "    val CHUNKS = listOf(\n${chunks.joinToString(",\n") { chunk -> "        \"$chunk\"" }},\n    )\n}\n",
        )
    }
}
val generatePrompts = tasks.register<GeneratePrompts>("generatePrompts") {
    source.set(promptsFile)
    sample.set(file("prompts.sample.txt"))
    outputDir.set(layout.buildDirectory.dir("generated/prompts/kotlin"))
}
logger.lifecycle("翻譯提示詞：" + if (promptsFile.name == "prompts.sample.txt") "簡化版範例（app/prompts.sample.txt）" else "$promptsFile")

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.nekoyaku.ss"
    compileSdk = 35

    defaultConfig {
        // 獨立 applicationId
        applicationId = "com.nekoyaku.ss"
        minSdk = 26
        targetSdk = 34 // 35 在部分 e-ink ROM 上會讓 WebView 渲染子進程「process is bad」起不來
        versionCode = 22
        versionName = "0.2.7"
        vectorDrawables { useSupportLibrary = true }

        // WebView CDP 除錯（chrome://inspect）。公開版一律 false——開著等於讓 adb 端
        // 可完全操控登入中的網站 session。
        buildConfigField("boolean", "WEBVIEW_CDP_DEBUG", "false")
        // 關於頁的原始碼連結（fork 的人改成自己的 repo）
        buildConfigField("String", "SOURCE_URL", "\"https://github.com/cinminori/NekoYakuSS\"")
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile)
                storePassword = signingValue("storePassword", "NEKOYAKU_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "NEKOYAKU_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "NEKOYAKU_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // 部分 e-ink ROM 上 debuggable app 的 WebView isolated 渲染進程會「process is bad」起不來，
            // 關掉 debuggable 讓 WebView 多進程正常運作。
            isDebuggable = false
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// 產生的 PromptData.kt 跟著主程式一起編
android.sourceSets.getByName("main").kotlin.srcDir(generatePrompts.flatMap { it.outputDir })
tasks.matching { it.name.startsWith("ksp") || (it.name.startsWith("compile") && it.name.endsWith("Kotlin")) }
    .configureEach { dependsOn(generatePrompts) }

ksp {
    // Room schema 進版控：之後改資料表要寫 Migration，舊使用者升級才不會閃退
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.core)
    implementation(libs.androidx.navigation.compose)
    debugImplementation(libs.androidx.ui.tooling)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    testImplementation(libs.junit)
}
