package com.nekoyaku.ss.ai

import kotlinx.serialization.json.Json
import java.util.Base64

/**
 * 翻譯提示詞。內容不寫在原始碼裡：建置時由 `generatePrompts`（app/build.gradle.kts）讀提示詞檔、
 * 編碼成 [PromptData]，這裡在第一次用到時解開。各段的名稱與格式見 app/prompts.sample.txt。
 */
internal object Prompts {
    private val all: Map<String, String> by lazy {
        val mixed = Base64.getDecoder().decode(PromptData.CHUNKS.joinToString(""))
        val key = PromptData.KEY
        val bytes = ByteArray(mixed.size) { (mixed[it].toInt() xor key[it % key.size].toInt()).toByte() }
        Json.decodeFromString<Map<String, String>>(bytes.toString(Charsets.UTF_8))
    }

    operator fun get(name: String): String = all[name] ?: error("提示詞檔缺少：$name")

    /** 依原文語言取 `名稱.ko`／`名稱.ja`。 */
    fun forLang(name: String, srcLang: String): String = get(name + if (srcLang == "ja") ".ja" else ".ko")

    /** 取 [name] 這一段，把裡面的 {{名稱}} 換成對應的值。 */
    fun fill(name: String, vararg values: Pair<String, String>): String =
        values.fold(get(name)) { text, (placeholder, value) -> text.replace("{{$placeholder}}", value) }
}
