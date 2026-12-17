package com.nekoyaku.ss.ai

import com.nekoyaku.ss.net.Http
import com.nekoyaku.ss.util.DebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** AI 抽取的名詞候選。 */
/**
 * [gender]＝「男」「女」或空（只有人名有）。
 * [genderFill]＝true：已在名詞表裡的人名補上性別（needGender 通道），不是新詞。
 */
data class GlossaryCandidate(
    val term: String,
    val zh: String,
    val type: String,
    val gender: String = "",
    val genderFill: Boolean = false,
)

/** 模型有回覆，但內容不是可安全寫入快取的結構化翻譯。 */
internal class TranslationFormatException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * HTTP 200 但 `content` 是空的（0.5.16 實案：deepseek 跑 97 秒回空字串）。
 * 典型成因＝**thinking 模型把 max_tokens 全花在推理**（`finish_reason=length`、
 * `reasoning_content` 有一大坨而 `content` 空）。呼叫端據此**加大預算重試**，
 * 不要跟一般格式錯誤混在一起（拆批對這型無效——每半批照樣被推理吃光）。
 */
internal class EmptyContentException(message: String) : IllegalStateException(message)

/**
 * 走 OpenAI 相容 `/chat/completions` 的翻譯服務。
 *
 * 重點：**分批翻譯**——整章一次送會超過模型輸出上限導致後段沒翻到（「翻不全」），
 * 故按累積字數切批，每批獨立請求並設較大 max_tokens，再依段落標記合併回對齊的譯文。
 */
/**
 * 翻譯注入用名詞（名詞表分級）。type：人名／地名／組織／設定＝照表固定翻，稱呼＝依上下文靈活；
 * note＝背景說明（有填才送）。type/note 為空時不編碼進 JSON（encodeDefaults=false），不佔 prompt。
 */
@kotlinx.serialization.Serializable
data class GlossaryTerm(val term: String, val zh: String, val type: String = "", val note: String = "")

/** 問譯法（梗詞諮詢）的回覆：建議譯名＋簡短譯注（入名詞表 note，之後翻譯自動注入）。 */
@kotlinx.serialization.Serializable
data class TermAdvice(val zh: String, val note: String = "")

@kotlinx.serialization.Serializable
private data class ConsultPayload(val term: String, val sentence: String)

/**
 * profile 勾了「關閉思考模式」才送 `"thinking":{"type":"disabled"}`（DeepSeek 式），否則整個欄位不出現。
 * Groq／OpenAI／Gemini 端點不認 thinking 物件 → 改送 [reasoningEffortParam]，這裡回 null。
 */
private fun AiProfile.thinkingParam(): TranslationService.ThinkingConfig? =
    if (disableThinking && !usesReasoningEffort) TranslationService.ThinkingConfig("disabled") else null

/**
 * OpenAI 式關思考參數 `"reasoning_effort":"none"`：Groq qwen3 系預設 thinking、`<think>` 吐在 content
 * 把 max_tokens 吃光（2026-07-19 評比實錄）；gpt-6-luna 不關思考就只收 temperature=1。
 * 不支援此參數的模型（gpt-4o-mini 等）由 [TranslationService.postChatAdaptive] 拿掉重試。
 * Gemini 4 的思考關不掉，不指定會用預設的 medium／high（思考也照輸出計費），一律送最低的 low。
 */
internal fun AiProfile.reasoningEffortParam(): String? = when {
    baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true) && model.contains("gemini-4", ignoreCase = true) -> "low"
    disableThinking && usesReasoningEffort -> "none"
    else -> null
}

private val OPTIONAL_PARAMS = listOf("temperature", "reasoning_effort", "thinking")

/** 400 錯誤指名 [bodyJson] 裡有送的選配欄位就回它的名字（拿掉重試），否則 null。 */
internal fun rejectedOptionalParam(errorMessage: String, bodyJson: String): String? {
    if (!errorMessage.contains("HTTP 400")) return null
    val sent = Json.parseToJsonElement(bodyJson).jsonObject.keys
    return OPTIONAL_PARAMS.firstOrNull { it in sent && errorMessage.contains(it) }
}

internal fun withoutParams(bodyJson: String, params: Set<String>): String {
    if (params.isEmpty()) return bodyJson
    val obj = Json.parseToJsonElement(bodyJson).jsonObject
    return kotlinx.serialization.json.JsonObject(obj - params).toString()
}

class TranslationService {
    private val json = Json { ignoreUnknownKeys = true }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val lenientJson = Json { ignoreUnknownKeys = true; allowTrailingComma = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    // 全域 LLM 請求限流：前景整章翻譯＋背景預載共用同一個閥，同時在飛的請求總數不超過上限。
    // 保守設 2——Gemini 免費層 RPM 撐得住；自架 proxy 單帳號也不至於被打爆。
    private val llmSlots = Semaphore(MAX_CONCURRENT_LLM)

    // 互動單發（單段重翻）獨立通道（0.5.14）：整章批次一佔滿 llmSlots，單段重翻就排在
    // **所有未完成批次之後**——慢模型一批 5 分鐘 × 數十批＝使用者眼中的「按了沒反應／卡住」
    // （實案：段#122 按下到完成隔 3 分鐘）。比照詞典（v0.4.43）與問譯法（v0.5.2）自走一條，
    // 讓「我現在就要這一段」永遠不必等背景工作。
    private val interactiveSlots = Semaphore(MAX_CONCURRENT_INTERACTIVE)

    private fun buildSystemPrompt(bookNote: String? = null, srcLang: String = "ko", glossary: List<GlossaryTerm> = emptyList()): String {
        // 規則裡跟原文語言有關的幾段各有 .ko／.ja 兩版，其餘共用
        val base = Prompts.fill(
            "system.base",
            "langName" to Prompts.forLang("langName", srcLang),
            "taiwanVocabRules" to TAIWAN_VOCAB_RULES,
            "subjectHint" to Prompts.forLang("system.subjectHint", srcLang),
            "voiceHint" to Prompts.forLang("system.voiceHint", srcLang),
            "wordChoiceExamples" to Prompts.forLang("system.wordChoiceExamples", srcLang),
            "unknownHint" to Prompts.forLang("system.unknownHint", srcLang),
        )
        // 本書專屬提示詞（book_meta.promptNote，使用者在書籍詳情頁填）：題材背景／用語領域／文風指示。
        // 例：「棒球題材，커브 譯『曲球』不是『曲線』」。是使用者本人的指示，放 system 層級。
        val note = bookNote?.trim()?.takeIf { it.isNotEmpty() }?.take(1500)
        val withNote = if (note == null) base else "$base\n\n${Prompts["noteLead.follow"]}\n$note"
        // 名詞表放 system 尾端（0.5.56）：整本書每一批的 system 都一字不差 → DeepSeek／Gemini 等
        // 前綴快取整段命中（命中價約原價 1/30～1/50，2026-11 官方價）。排在 note 之後：改名詞表只讓尾段失效。
        if (glossary.isEmpty()) return withNote
        return "$withNote\n\n${Prompts["system.glossaryLead"]}\n${systemGlossaryBlock(glossary)}"
    }

    /**
     * system 尾端的名詞表 JSON（0.5.56）。**排序固定**（type→term→zh）：DB 回來的順序掛
     * `updatedAt DESC`，任何一筆被碰過整份就換位 → 前綴快取全滅；按內容排序後只有真的改了才變。
     * 已消毒（同 user 端）。純函式、可測。
     */
    internal fun systemGlossaryBlock(glossary: List<GlossaryTerm>): String =
        json.encodeToString(
            sanitizeGlossary(glossary)
                .distinct()
                .sortedWith(compareBy({ it.type }, { it.term }, { it.zh })),
        )

    /**
     * 分批翻譯一章。每翻完一批就透過 [onBatch] 回傳該批的全域索引與譯文（讓 UI 即時逐批顯示），
     * 逐批容錯：某批失敗不影響其他批。回傳 null 表全成功，非 null 為錯誤摘要。
     */
    suspend fun translate(
        paragraphs: List<String>,
        profile: AiProfile,
        glossary: List<GlossaryTerm> = emptyList(),
        bookNote: String? = null,
        srcLang: String = "ko",
        /** token 消耗累計（0.5.55）：呼叫端給一個 tally，批次＋重試＋拆批的 usage 都會進來。 */
        tally: UsageTally? = null,
        /**
         * 第一批之前的前文（原文，唯讀脈絡、不翻譯）。網頁疊翻是「捲到哪送到哪」，
         * 送出的這批段落前面那幾段已經翻過、不在 [paragraphs] 裡，靠這個把主詞指涉接上。
         */
        leadingContext: List<String> = emptyList(),
        onBatch: (indices: List<Int>, translated: List<String>) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        if (paragraphs.isEmpty()) return@withContext null
        // 先把段落切成批（解決超長單段：超過上限的段再用單行細切，避免一巨段塞爆輸出）
        val batches = buildBatches(paragraphs)
        DebugLog.i(
            "trans",
            "start ${paragraphs.size} 段 → ${batches.size} 批（併發≤$MAX_CONCURRENT_LLM） model=${profile.model} glossary=${glossary.size}",
        )
        val tAll = System.currentTimeMillis()
        // 併發跑批：實際同時在飛的請求數由 llmSlots 全域限流（含背景預載），
        // 各批獨立退避重試／拆批補救；每批回傳自己的錯誤清單（成功＝空），最後彙總。
        val errorsPerBatch: List<List<String>> = coroutineScope {
            suspend fun runBatch(bi: Int, idx: List<Int>): List<String> {
                    val batch = idx.map { paragraphs[it] }
                    val batchChars = batch.sumOf { it.length }
                    // 跨批上下文：附本批前 2 段「原文」當唯讀脈絡（開跑前就有＝併發安全）——
                    // 韓文省主詞，批次交界沒前文時模型只能瞎猜動作者（DeepSeek 尤其明顯）
                    val ctx = idx.first().let { f ->
                        (leadingContext.takeLast(CONTEXT_PARAS) + paragraphs.subList(0, f)).takeLast(CONTEXT_PARAS)
                    }.map { it.take(300) }
                    return try {
                        val t0 = System.currentTimeMillis()
                        val out = translateBatch(batch, profile, glossary, bookNote, ctx, srcLang, tally = tally)
                        val dt = System.currentTimeMillis() - t0
                        DebugLog.d(
                            "trans",
                            "批 ${bi + 1}/${batches.size} OK ${dt}ms 段=${idx.size} 字=$batchChars",
                        )
                        onBatch(idx, out)
                        emptyList()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e // 停止翻譯：讓 coroutineScope 整組收掉
                        if (e is TranslationFormatException && idx.size > 1) {
                            val mid = idx.size / 2
                            DebugLog.w(
                                "trans",
                                "批 ${bi + 1}/${batches.size} 格式異常，改拆 ${mid}+${idx.size - mid} 段補救",
                            )
                            val splitErrors = translateSplit(
                                indices = idx.subList(0, mid),
                                allParagraphs = paragraphs,
                                profile = profile,
                                glossary = glossary,
                                bookNote = bookNote,
                                srcLang = srcLang,
                                tally = tally,
                                onBatch = onBatch,
                            ) + translateSplit(
                                indices = idx.subList(mid, idx.size),
                                allParagraphs = paragraphs,
                                profile = profile,
                                glossary = glossary,
                                bookNote = bookNote,
                                srcLang = srcLang,
                                tally = tally,
                                onBatch = onBatch,
                            )
                            if (splitErrors.isEmpty()) {
                                DebugLog.i("trans", "批 ${bi + 1}/${batches.size} 已由拆批完整救回")
                            } else {
                                DebugLog.e(
                                    "trans",
                                    "批 ${bi + 1}/${batches.size} 拆批後仍有 ${splitErrors.size} 組失敗：${splitErrors.last().take(120)}",
                                )
                            }
                            splitErrors
                        } else {
                            DebugLog.e(
                                "trans",
                                "批 ${bi + 1}/${batches.size} 失敗 段=${idx.size} 字=$batchChars: ${e.message?.take(160)}",
                            )
                            listOf(e.message ?: "翻譯失敗")
                        }
                    }
            }
            // 暖快取（0.5.56）：第一批先單獨跑完，其餘再併發。前綴快取在第一個請求結束後才建好，
            // 同時起跑的批全都 miss；併發上限只有 2，代價＝第二批晚一批的時間，換整章其餘批命中。
            if (batches.size > 1) {
                val first = runBatch(0, batches[0])
                listOf(first) + batches.drop(1).mapIndexed { i, idx -> async { runBatch(i + 1, idx) } }.awaitAll()
            } else {
                batches.mapIndexed { bi, idx -> async { runBatch(bi, idx) } }.awaitAll()
            }
        }
        val failed = errorsPerBatch.count { it.isNotEmpty() }
        val lastError = errorsPerBatch.lastOrNull { it.isNotEmpty() }?.last()
        val totalDt = System.currentTimeMillis() - tAll
        DebugLog.i("trans", "done 失敗=$failed/${batches.size} 總耗時=${totalDt}ms")
        if (failed > 0) "有 $failed/${batches.size} 批翻譯失敗：${lastError?.take(120)}" else null
    }

    /** 依累積字數切批；單段超過上限時，該段獨立成批（translateBatch 內仍會送，但加重試）。 */
    private fun buildBatches(paragraphs: List<String>): List<List<Int>> {
        val batches = mutableListOf<List<Int>>()
        var i = 0
        while (i < paragraphs.size) {
            val idx = mutableListOf<Int>()
            var chars = 0
            while (i < paragraphs.size && (idx.isEmpty() || chars + paragraphs[i].length <= MAX_BATCH_CHARS)) {
                idx.add(i); chars += paragraphs[i].length; i++
            }
            batches.add(idx)
        }
        return batches
    }

    /** 單段重翻：帶指定前文脈絡（同跨批上下文機制），含格式重試／退避。失敗拋例外由呼叫端處理。 */
    suspend fun translateOne(
        paragraph: String,
        profile: AiProfile,
        glossary: List<GlossaryTerm>,
        bookNote: String? = null,
        context: List<String> = emptyList(),
        srcLang: String = "ko",
    ): String = withContext(Dispatchers.IO) {
        // interactive＝走獨立限流通道，不排整章批次的隊（見 interactiveSlots）
        translateBatch(listOf(paragraph), profile, glossary, bookNote, context, srcLang, interactive = true).first()
    }

    private suspend fun translateBatch(paragraphs: List<String>, profile: AiProfile, glossary: List<GlossaryTerm>, bookNote: String? = null, context: List<String> = emptyList(), srcLang: String = "ko", interactive: Boolean = false, tally: UsageTally? = null): List<String> {
        // 名詞表按批注入（0.4.54 字面過濾 → 0.5.11 加人名/稱呼骨幹保底）：
        // 設定/地名/組織只在「本批原文＋context 字面出現」才注入（省 token 有效）；
        // **人名/稱呼每批必帶**——章節後段正文常只剩代詞/稱呼/省略主詞（實案：整章批次
        // 到後面譯名開始飄），字面比對到 0 詞但模型仍需人物表判斷誰是誰（規則 7 骨幹）。
        //
        // 0.5.56 起預設改走「整份名詞表放 system 尾端」：system 整本書不變 → 前綴快取命中，
        // 快取價比 miss 便宜 120 倍，帶全表反而比每批重算的過濾表省錢（實帳：08/09～09/07
        // DeepSeek 命中率只有 48%＝只有系統規則被快取到，名詞表跟段落一起全額計價）。
        // 名詞表超過 SYSTEM_GLOSSARY_CAP、或供應商回 413（Groq 把請求大小算配額）時，
        // 退回舊的按批過濾模式（名詞表塞 user 訊息）。Claude 官方 API 上限放寬（0.5.76，見 [systemGlossaryCap]）。
        var glossaryInSystem = glossary.isNotEmpty() && glossary.size <= systemGlossaryCap(profile)
        val relevant by lazy {
            glossaryForBatch(glossary, buildString {
                context.forEach { append(it).append('\n') }
                paragraphs.forEach { append(it).append('\n') }
            }).also {
                if (glossary.size > it.size) DebugLog.d("trans", "glossary 按批過濾 ${it.size}/${glossary.size}")
            }
        }
        // 送模型的副本：韓文 ASCII 引號→「」『』（0.5.58）；存檔／畫面／hash 都仍是原文
        val sentContext = context.map(::cjkQuotes)
        val inputs = paragraphs.mapIndexed { i, text -> TranslationInput(i, cjkQuotes(text)) }
        // max_tokens 隨批次大小自適應：Groq 等供應商把 max_tokens 算進請求配額，寫死 8192 會讓小批
        // 在小模型上直接 413（Request too large）。保底 4096 留 thinking 模型推理空間（v0.1.31 教訓），
        // 滿批（MAX_BATCH_CHARS=900）×6 ≈ 5400、上限 8192。
        val batchChars = paragraphs.sumOf { it.length }
        // thinking 模型可能把整個預算花在推理上（content 空）→ 每次重試翻倍（見 EmptyContentException）
        var tokenBudget = (batchChars * 6).coerceIn(4096, 8192)
        // 限流(429)/伺服器忙(5xx)/連線問題/空回應 → 退避重試；
        // Groq 型「請求本身太大」(413/too large)＝prompt＋max_tokens 的估算超過 TPM 上限，
        // 等再久也不會過 → 縮 max_tokens 立即重試。第 4 輪只留給「供應商明講等多久」的限流。
        var lastErr: Exception? = null
        repeat(4) { attempt ->
            val body = translateRequest(
                profile, inputs, sentContext, bookNote, srcLang,
                systemGlossary = if (glossaryInSystem) glossary else emptyList(),
                userGlossary = if (glossaryInSystem) emptyList() else sanitizeGlossary(relevant),
                maxTokens = tokenBudget,
            )
            try {
                // 只在實際發請求時佔限流名額；退避等待（catch 裡的 delay）不佔
                val slots = if (interactive) interactiveSlots else llmSlots
                val response = slots.withPermit { postChat(profile, body, tally) }
                return try {
                    parseTranslationJson(response, paragraphs)
                } catch (e: TranslationFormatException) {
                    DebugLog.w(
                        "trans",
                        "回應格式異常 attempt=${attempt + 1} ${responseShape(response)}：${e.message?.take(80)}",
                    )
                    throw e
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e // 停止翻譯：不進重試
                lastErr = e
                // 413 要先判：Groq 的 413 訊息含 rate_limit_exceeded，會被 isRetryableApiError
                // 誤認成「等了就好」的限流——實際上不縮 max_tokens 重發幾次都一樣
                val tooLarge = isRequestTooLarge(e.message)
                val retryableNetwork = isTransientNetworkError(e) || isRetryableApiError(e.message)
                val retryableFormat = e is TranslationFormatException && attempt < 1
                // 空回應＝推理吃光預算：翻倍再試（拆批對這型無效，別走拆批路徑）
                val retryableEmpty = e is EmptyContentException && attempt < 2
                val serverWait = retryAfterMs(e.message)
                if (tooLarge && glossaryInSystem) {
                    // 整份名詞表撐大了請求：先退回按批過濾（不動 max_tokens、不吃重試額度的減半）
                    glossaryInSystem = false
                    DebugLog.w("trans", "請求超過供應商上限→名詞表改回按批過濾重試（${e.message?.take(80)}）")
                    delay(600L)
                } else if (tooLarge && attempt < 2) {
                    tokenBudget = (tokenBudget / 2).coerceAtLeast(MIN_TOKEN_BUDGET)
                    DebugLog.w("trans", "請求超過供應商 TPM 上限→max_tokens 降到 $tokenBudget 重試（${e.message?.take(80)}）")
                    delay(600L)
                } else if (retryableEmpty) {
                    tokenBudget = (tokenBudget * 2).coerceAtMost(MAX_TOKEN_BUDGET)
                    DebugLog.w("trans", "空回應→max_tokens 提高到 $tokenBudget 重試（${e.message?.take(60)}）")
                    delay(1200L)
                } else if (retryableNetwork && serverWait != null && attempt < 3) {
                    // 供應商明講了要等幾秒（Groq「Please try again in Xs」）——照等；
                    // 盲退避 3/6 秒對 60 秒滾動窗只會連環撞
                    DebugLog.w("trans", "限流：供應商要求等 ${serverWait / 1000} 秒後重試（attempt=${attempt + 1}）")
                    delay(serverWait)
                } else if ((retryableNetwork && attempt < 2) || retryableFormat) {
                    DebugLog.w("trans", "批重試 ${attempt + 1}（${e.message?.take(80)}）")
                    delay(if (retryableFormat) 1200L else 3000L * (attempt + 1))
                } else {
                    throw e
                }
            }
        }
        throw lastErr ?: RuntimeException("翻譯失敗")
    }

    /** 翻譯請求 body。 */
    private fun translateRequest(
        profile: AiProfile,
        inputs: List<TranslationInput>,
        sentContext: List<String>,
        bookNote: String?,
        srcLang: String,
        systemGlossary: List<GlossaryTerm>,
        userGlossary: List<GlossaryTerm>,
        maxTokens: Int,
    ) = ChatRequest(
        model = profile.model,
        thinking = profile.thinkingParam(),
        reasoningEffort = profile.reasoningEffortParam(),
        messages = listOf(
            Message("system", buildSystemPrompt(bookNote, srcLang, systemGlossary)),
            Message(
                "user",
                json.encodeToString(
                    TranslationPayload(glossary = userGlossary, paragraphs = inputs, context = sentContext),
                ),
            ),
        ),
        temperature = 0.3,
        maxTokens = maxTokens,
    )

    /**
     * 結構化回應連續失敗時，把問題批次二分；成功的半批立即寫入，失敗的半批繼續拆到單段。
     * 這避免一小段模型拒答／跑版時拖累整批，也不會把不完整回應寫進快取。
     */
    private suspend fun translateSplit(
        indices: List<Int>,
        allParagraphs: List<String>,
        profile: AiProfile,
        glossary: List<GlossaryTerm>,
        bookNote: String? = null,
        srcLang: String = "ko",
        tally: UsageTally? = null,
        onBatch: (indices: List<Int>, translated: List<String>) -> Unit,
    ): List<String> {
        if (indices.isEmpty()) return emptyList()
        delay(SPLIT_REQUEST_GAP_MS)
        return try {
            val ctx = indices.first().let { f -> allParagraphs.subList(maxOf(0, f - CONTEXT_PARAS), f) }
                .map { it.take(300) }
            val out = translateBatch(indices.map(allParagraphs::get), profile, glossary, bookNote, ctx, srcLang, tally = tally)
            onBatch(indices, out)
            DebugLog.d(
                "trans",
                "拆批 OK 段=${indices.size} 字=${indices.sumOf { allParagraphs[it].length }}",
            )
            emptyList()
        } catch (e: Exception) {
            if (e is CancellationException) throw e // 停止翻譯：不再往下拆
            if (e is TranslationFormatException && indices.size > 1) {
                val mid = indices.size / 2
                DebugLog.w("trans", "拆批 ${indices.size} 段仍格式異常，再拆 ${mid}+${indices.size - mid}")
                translateSplit(indices.subList(0, mid), allParagraphs, profile, glossary, bookNote, srcLang, tally, onBatch) +
                    translateSplit(indices.subList(mid, indices.size), allParagraphs, profile, glossary, bookNote, srcLang, tally, onBatch)
            } else {
                listOf(e.message ?: "翻譯失敗")
            }
        }
    }

    /**
     * 從段落抽取專有名詞候選（auto-glossary）。
     *
     * v0.1.19 起加 [knownGlossary] 參數：把已採用的詞列給 AI 看、要求**只抽新名詞**。
     * 解決舊版的 silent 0 問題——AI 重抽同個人名後被 IGNORE 過濾，看起來像「沒抽到」。
     */
    suspend fun extractGlossary(
        paragraphs: List<String>,
        profile: AiProfile,
        knownGlossary: Map<String, String> = emptyMap(),
        bookNote: String? = null,
        srcLang: String = "ko",
        tally: UsageTally? = null,
        stableKnown: Map<String, String>? = null,
        /** 已在名詞表裡但還不知道性別的人名：出現在視窗裡的才問，模型有證據就回補。 */
        needGender: Set<String> = emptySet(),
        onWindow: ((index: Int, total: Int) -> Unit)? = null,
    ): List<GlossaryCandidate> =
        withContext(Dispatchers.IO) {
            if (paragraphs.isEmpty()) return@withContext emptyList()
            // 視窗化取樣：ebook 合集 part 可達數萬字，只抽「前 4000 字」會漏掉後段才登場的角色
            // （名詞不入表→併發各批自由發揮→譯名批批不同，2026-07-13 外傳實錄）。
            // 全文均勻取樣多視窗、已知詞跨視窗累積餵給下一窗防重抽；一般章（≤15K 字）維持單窗＝原成本。
            // 樣式標籤（<mN>）對抽詞沒有意義，還會讓模型把標籤當成詞的一部分
            val full = paragraphs.joinToString("\n") { com.nekoyaku.ss.data.SpanTags.strip(it) }
            val nWindows = (full.length / WINDOW_STRIDE + 1).coerceIn(1, MAX_EXTRACT_WINDOWS)
            if (nWindows > 1) DebugLog.i("trans", "glossary 取樣 $nWindows 視窗（全文 ${full.length} 字）")
            val known = knownGlossary.toMutableMap()
            val out = mutableListOf<GlossaryCandidate>()
            val pendingGender = needGender.toMutableSet()
            val step = if (nWindows == 1) 0 else (full.length - EXTRACT_WINDOW_CHARS).coerceAtLeast(0) / (nWindows - 1)
            for (w in 0 until nWindows) {
                onWindow?.invoke(w + 1, nWindows)
                val start = w * step
                val text = full.substring(start, (start + EXTRACT_WINDOW_CHARS).coerceAtMost(full.length))
                val askGender = pendingGender.filter(text::contains).take(MAX_NEED_GENDER)
                val cands = runCatching { extractGlossaryWindow(text, profile, known, bookNote, srcLang, tally, stableKnown, askGender) }
                    .getOrElse { e ->
                        if (e is CancellationException) throw e
                        DebugLog.w("trans", "glossary 視窗 ${w + 1}/$nWindows 失敗（略過）：${e.message?.take(80)}")
                        emptyList()
                    }
                cands.forEach { cnd ->
                    if (cnd.term in askGender) {
                        if (cnd.gender.isNotEmpty() && pendingGender.remove(cnd.term)) out.add(cnd.copy(genderFill = true))
                    } else if (!known.containsKey(cnd.term)) {
                        known[cnd.term] = cnd.zh
                        out.add(cnd)
                    }
                }
            }
            out
        }

    private suspend fun extractGlossaryWindow(
        text: String,
        profile: AiProfile,
        knownGlossary: Map<String, String>,
        bookNote: String? = null,
        srcLang: String = "ko",
        tally: UsageTally? = null,
        stableKnown: Map<String, String>? = null,
        needGender: List<String> = emptyList(),
    ): List<GlossaryCandidate> =
        withContext(Dispatchers.IO) {
            val base = Prompts.fill(
                "extract.base",
                "langName" to Prompts.forLang("langName", srcLang),
                "taiwanVocabRules" to TAIWAN_VOCAB_RULES,
                "honorifics" to Prompts.forLang("extract.honorifics", srcLang),
                "nickRule" to Prompts.forLang("extract.nickRule", srcLang),
                "genderEvidence" to Prompts.forLang("extract.genderEvidence", srcLang),
            )
            // 本書背景設定（使用者提供）：讓建議譯名貼合題材領域（如棒球題材 커브→曲球）
            val note = bookNote?.trim()?.takeIf { it.isNotEmpty() }?.take(800)
            val withNote = if (note == null) base else "$base\n${Prompts["noteLead.domain"]}$note"
            // 快取（0.5.77）：[stableKnown]＝批次送出當下的名詞表，整輪不變 → 放 system 尾端吃前綴快取；
            // 這輪新抽到的詞（knownGlossary − stableKnown）才放 user。原本整份已知表都在 user，
            // 每話約 11K token 全價計費（430 條的書實帳：抽名詞占批次總費用約 25%）。
            val stable = stableKnown?.let { st -> sanitizeGlossary(st).toList().sortedBy { it.first }.toMap() }
            val sys = if (stable.isNullOrEmpty()) withNote else
                "$withNote\n${Prompts["extract.knownLead"]}\n" +
                    json.encodeToString(stable)
            val payload = GlossaryPayload(
                knownGlossary = sanitizeGlossary(
                    if (stable.isNullOrEmpty()) knownGlossary else knownGlossary.filterKeys { it !in stableKnown.orEmpty() },
                ),
                novelText = text,
                needGender = needGender,
            )
            // thinking 模型推理 token 算在上限內（2048 曾被吃光、截斷在陣列前——v0.1.31）；
            // 但 8192 會讓 Groq 小模型 413（max_tokens 算進請求配額）→ 起手 4096，
            // 真的被推理吃光（content 空）再翻倍重試（0.5.16 deepseek 實案）
            var tokenBudget = 4096
            // 格式重試一次：模型偶發回 prose 或截斷（翻譯路徑有重試＋拆批，名詞抽取也要有基本補救）
            var lastErr: Exception? = null
            repeat(3) { attempt ->
                val body = ChatRequest(
                    model = profile.model,
                    thinking = profile.thinkingParam(),
                    reasoningEffort = profile.reasoningEffortParam(),
                    messages = listOf(
                        Message("system", sys),
                        Message("user", json.encodeToString(payload)),
                    ),
                    temperature = 0.2,
                    maxTokens = tokenBudget,
                )
                try {
                    return@withContext parseGlossaryJson(llmSlots.withPermit { postChat(profile, body, tally) }, text)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    lastErr = e
                    if (e is EmptyContentException) {
                        tokenBudget = (tokenBudget * 2).coerceAtMost(MAX_TOKEN_BUDGET)
                        DebugLog.w("trans", "glossary 空回應→max_tokens 提高到 $tokenBudget 重試")
                    } else if (isRequestTooLarge(e.message)) {
                        tokenBudget = (tokenBudget / 2).coerceAtLeast(MIN_TOKEN_BUDGET)
                        DebugLog.w("trans", "glossary 請求超過 TPM 上限→max_tokens 降到 $tokenBudget 重試")
                    } else {
                        DebugLog.w("trans", "glossary 抽取 attempt=${attempt + 1} 失敗：${e.message?.take(100)}")
                        if (attempt >= 1) return@repeat // 非空回應型只重試一次，維持原行為
                    }
                    delay(retryAfterMs(e.message) ?: 1200L)
                }
            }
            throw lastErr ?: IllegalStateException("名詞抽取失敗")
        }

    /**
     * 翻譯書名（單次小請求）。書尚無中文譯名時由 ReaderViewModel 自動呼叫，結果填入 book_meta.aliasZh
     * （只填空缺、絕不覆蓋使用者手動填的譯名）。失敗回 null，呼叫端靜默略過、下次啟動再試。
     */
    suspend fun translateTitle(title: String, profile: AiProfile, bookNote: String? = null, srcLang: String = "ko"): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val note = bookNote?.trim()?.takeIf { it.isNotEmpty() }?.take(800)
                val sys = Prompts.fill(
                    "title.base",
                    "langName" to Prompts.forLang("langName", srcLang),
                    "taiwanVocabRules" to TAIWAN_VOCAB_RULES,
                    "loanExample" to Prompts.forLang("title.loanExample", srcLang),
                ) + (note?.let { "\n${Prompts["noteLead.short"]}$it" } ?: "")
                val body = ChatRequest(
                    model = profile.model,
                    thinking = profile.thinkingParam(),
                    reasoningEffort = profile.reasoningEffortParam(),
                    messages = listOf(Message("system", sys), Message("user", title.take(120))),
                    temperature = 0.3,
                    maxTokens = 2048, // 書名極短；2048 已含 thinking 推理餘裕，且不觸發 Groq 413（max_tokens 算配額）
                )
                llmSlots.withPermit { postChat(profile, body) }
                    .trim()
                    .lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }
                    ?.trim('"', '“', '”', '「', '」', '『', '』', '《', '》', '〈', '〉')
                    ?.let { toTraditional(it) }
                    ?.take(60)
                    ?.takeIf { it.isNotBlank() }
            }.getOrElse {
                if (it is CancellationException) throw it
                DebugLog.w("trans", "書名翻譯失敗（略過）：${it.message?.take(100)}")
                null
            }
        }

    /**
     * 問譯法（梗詞諮詢）：同人圈／追星圈／網路流行語等難翻詞，問模型「這詞怎麼翻」——
     * 回建議譯名＋一句話譯注（呼叫端一鍵入名詞表，note 之後翻譯自動注入＝結論複利）。
     * 單發互動請求**不進 llmSlots**：大量翻譯佔滿名額時，使用者隨手問不該排隊（比照詞典獨立通道）。
     */
    suspend fun consultTerm(
        term: String,
        sentence: String,
        profile: AiProfile,
        bookNote: String? = null,
        srcLang: String = "ko",
    ): TermAdvice = withContext(Dispatchers.IO) {
        val bn = bookNote?.trim()?.takeIf { it.isNotEmpty() }?.take(800)
        val sys = Prompts.fill(
            "consult.base",
            "langName" to Prompts.forLang("langName", srcLang),
            "taiwanVocabRules" to TAIWAN_VOCAB_RULES,
        ) + (bn?.let { "\n${Prompts["noteLead.short"]}$it" } ?: "")
        val body = ChatRequest(
            model = profile.model,
            thinking = profile.thinkingParam(),
            reasoningEffort = profile.reasoningEffortParam(),
            messages = listOf(
                Message("system", sys),
                Message("user", json.encodeToString(ConsultPayload(term.take(80), sentence.take(600)))),
            ),
            temperature = 0.3,
            maxTokens = 4096, // thinking 模型推理吃 max_tokens（三度雷）——新 LLM 路徑一律從寬
        )
        var lastErr: Exception? = null
        repeat(2) { attempt ->
            try {
                val resp = postChat(profile, body) // 刻意不 withPermit：互動單發不排批次翻譯的隊
                val s0 = resp.indexOf('{')
                val s1 = resp.lastIndexOf('}')
                if (s0 < 0 || s1 <= s0) error("回覆不是 JSON 物件（${responseShape(resp)}）")
                val adv = json.decodeFromString<TermAdvice>(resp.substring(s0, s1 + 1))
                if (adv.zh.isBlank()) error("回覆缺 zh")
                return@withContext TermAdvice(
                    zh = toTraditional(adv.zh.trim()).take(40),
                    note = toTraditional(adv.note.trim()).take(200),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastErr = e
                DebugLog.w("trans", "問譯法 attempt=${attempt + 1} 失敗：${e.message?.take(100)}")
                if (attempt < 1) delay(1200)
            }
        }
        throw lastErr ?: IllegalStateException("問譯法失敗")
    }

    internal fun parseGlossaryJson(resp: String, sourceText: String): List<GlossaryCandidate> {
        val arr = extractJsonArray(resp)
            ?: throw TranslationFormatException("名詞 API 未回傳 JSON 陣列（${responseShape(resp)}）")
        // 整個陣列解析不過（某個值裡有未跳脫引號之類）就逐物件搶救：壞的那筆丟掉、其他照收（0.5.89）
        val elements = runCatching { json.parseToJsonElement(arr).jsonArray.toList() }.getOrElse { e ->
            val salvaged = Regex("\\{[^{}]*\\}").findAll(arr).mapNotNull { m -> runCatching { json.parseToJsonElement(m.value) }.getOrNull() }.toList()
            DebugLog.w("trans", "名詞陣列壞掉（${e.message?.substringBefore("JSON input")?.trim()?.take(100)}），逐物件搶救 ${salvaged.size} 筆")
            if (salvaged.isEmpty()) throw TranslationFormatException("名詞 API JSON 格式錯誤", e)
            salvaged
        }
        return try {
            elements.mapNotNull { el ->
                val o = el.jsonObject
                val term = o["term"]?.jsonPrimitive?.contentOrNull
                    ?.let(::sanitizeGlossaryValue)
                    ?.takeIf(sourceText::contains)
                    ?: return@mapNotNull null
                val zh = o["zh"]?.jsonPrimitive?.contentOrNull?.let { toTraditional(it) }
                    ?.let(::sanitizeGlossaryValue)
                    ?: return@mapNotNull null
                val type = o["type"]?.jsonPrimitive?.contentOrNull
                    ?.trim()
                    ?.takeIf(ALLOWED_GLOSSARY_TYPES::contains)
                    ?: return@mapNotNull null
                val gender = o["g"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { type == "人名" && it in GENDERS }.orEmpty()
                GlossaryCandidate(term = term, zh = zh, type = type, gender = gender)
            }.distinctBy { it.term }.take(MAX_GLOSSARY_CANDIDATES)
        } catch (e: Exception) {
            if (e is TranslationFormatException) throw e
            DebugLog.w("trans", "名詞陣列形狀：${arrayShape(arr)}；${e.message?.substringBefore("JSON input")?.trim()?.take(160)}")
            throw TranslationFormatException("名詞 API JSON 格式錯誤", e)
        }
    }

    /** 抓模型清單（設定頁選模型用）。 */
    suspend fun fetchModels(baseUrl: String, apiKey: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                // Claude 官方 API 的 /v1/models 同樣回 data[].id，只是標頭不同；預設一頁 20 筆，開大
                val native = AnthropicBridge.isNative(baseUrl)
                val body = Http.get(
                    baseUrl.trimEnd('/') + "/models" + if (native) "?limit=1000" else "",
                    when {
                        apiKey.isBlank() -> emptyMap()
                        native -> AnthropicBridge.headers(apiKey)
                        else -> mapOf("Authorization" to "Bearer $apiKey")
                    },
                )
                val data = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
                    ?: error("回傳沒有 data 欄位")
                data.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }.sorted()
            }
        }

    /** 測試連線（設定頁用）：真的翻一個詞，連 key、模型、餘額一起驗；回傳譯文。 */
    suspend fun testConnection(profile: AiProfile): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = ChatRequest(
                    model = profile.model,
                    thinking = profile.thinkingParam(),
                    reasoningEffort = profile.reasoningEffortParam(),
                    messages = listOf(Message("user", "把「$CONNECTION_TEST_WORD」翻成繁體中文，只回譯文。")),
                    temperature = 0.3,
                    maxTokens = 2048,
                )
                toTraditional(postChat(profile, body).trim()).ifBlank { error("模型沒有回傳內容") }
            }
        }

    /** 非同步送 chat completion；coroutine 被取消時連底層 HTTP call 一起取消（「停止翻譯」靠這個立即生效）。 */
    /**
     * 翻譯圖片中的文字（vision）。[imageDataUrl] = "data:image/jpeg;base64,…"。
     * 走 OpenAI 相容 content-parts（text＋image_url 同放一則 user 訊息＝相容性最廣的形狀，
     * gemini／groq vision／claude 通吃）。模型不支援 vision 時由 API 錯誤自然浮出。
     */
    suspend fun translateImage(imageDataUrl: String, profile: AiProfile): String =
        withContext(Dispatchers.IO) {
            val sys = Prompts.fill("image.base", "taiwanVocabRules" to TAIWAN_VOCAB_RULES)
            val body = VisionChatRequest(
                model = profile.model,
                thinking = profile.thinkingParam(),
                reasoningEffort = profile.reasoningEffortParam(),
                messages = listOf(
                    VisionMessage(
                        "user",
                        listOf(
                            ContentPart(type = "text", text = sys),
                            ContentPart(type = "image_url", imageUrl = ImageUrlPart(imageDataUrl)),
                        ),
                    ),
                ),
                temperature = 0.3,
                maxTokens = 2048,
            )
            toTraditional(
                llmSlots.withPermit {
                    postChatAdaptive(profile) { useNew ->
                        json.encodeToString(
                            if (useNew) body.copy(maxTokens = null, maxCompletionTokens = body.maxTokens) else body,
                        )
                    }
                }.trim(),
            )
        }

    /**
     * 正文插圖的圖中文字（0.5.91）：kakaopage 作者會把特效文字段落做成圖片——整片灰字重複同一句、
     * 其中幾個字用黑色／強調色挑出來串成隱藏訊息、最後一行紅字收尾（怪談 64화）。
     * 一般「讀出所有文字逐行翻」會把隱藏訊息淹沒在重複句裡，所以要求分三部分輸出。
     * 回傳模型的原始 JSON 字串（存快取用），解析見 [parseIllustrationJson]。
     */
    suspend fun translateIllustration(
        imageDataUrl: String,
        profile: AiProfile,
        bookNote: String? = null,
        srcLang: String = "ko",
        tally: UsageTally? = null,
    ): String = withContext(Dispatchers.IO) {
        val note = bookNote?.trim()?.takeIf { it.isNotEmpty() }?.take(800)
        val sys = Prompts.fill(
            "illustration.base",
            "langName" to Prompts.forLang("langName", srcLang),
            "taiwanVocabRules" to TAIWAN_VOCAB_RULES,
        ) + (note?.let { "\n\n${Prompts["noteLead.follow"]}\n$it" } ?: "")
        val body = VisionChatRequest(
            model = profile.model,
            thinking = profile.thinkingParam(),
            reasoningEffort = profile.reasoningEffortParam(),
            messages = listOf(
                VisionMessage(
                    "user",
                    listOf(
                        ContentPart(type = "text", text = sys),
                        ContentPart(type = "image_url", imageUrl = ImageUrlPart(imageDataUrl)),
                    ),
                ),
            ),
            temperature = 0.2,
            maxTokens = 4096,
        )
        llmSlots.withPermit {
            postChatAdaptive(profile, tally) { useNew ->
                json.encodeToString(
                    if (useNew) body.copy(maxTokens = null, maxCompletionTokens = body.maxTokens) else body,
                )
            }
        }.trim()
    }

    /** 插圖文字的三部分譯文；[none]＝圖中沒有文字（UI 不畫卡片）。 */
    @Serializable
    data class IllustrationText(
        val repeated: String = "",
        val hidden: String = "",
        val ending: String = "",
        val none: Boolean = false,
    )

    /**
     * 解析 [translateIllustration] 的回應。抓不到 JSON 物件＝格式錯（丟 [TranslationFormatException]，
     * 不寫快取、UI 顯示「圖片文字未翻譯」可重試）。三欄都空也當格式錯。純函式、可測。
     */
    internal fun parseIllustrationJson(resp: String): IllustrationText {
        val start = resp.indexOf('{')
        val end = resp.lastIndexOf('}')
        if (start < 0 || end <= start) throw TranslationFormatException("插圖翻譯未回傳 JSON 物件")
        val raw = try {
            json.decodeFromString<IllustrationText>(resp.substring(start, end + 1))
        } catch (e: Exception) {
            throw TranslationFormatException("插圖翻譯 JSON 格式錯誤", e)
        }
        if (raw.none) return IllustrationText(none = true)
        fun clean(s: String) = replaceLiteraryWords(toTraditional(normalizePunctuation(s.trim())))
        val out = IllustrationText(clean(raw.repeated), clean(raw.hidden), clean(raw.ending))
        if (out.repeated.isEmpty() && out.hidden.isEmpty() && out.ending.isEmpty()) {
            throw TranslationFormatException("插圖翻譯三欄皆空")
        }
        return out
    }

    // OpenAI 新款模型（gpt-5 系）不吃 max_tokens、要 max_completion_tokens（0.5.7 實案：
    // gpt-5.6-luna 整章 34 批全 400）。不能用模型名 gate（Gemini thinkingConfig 教訓）——
    // 撞到指名 400 就換參數重試並記住（process 級，同 DeepL hantSupported 套路），
    // 之後同 profile+model 第一發就帶對參數。
    private val wantsCompletionTokens = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    // 同套路：400 指名不收的選配欄位（gpt-6-luna 只收 temperature=1、gpt-4o-mini 不認 reasoning_effort、
    // 未知端點不認 thinking）就拿掉重試並記住。
    private val droppedParams = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    private suspend fun postChatAdaptive(profile: AiProfile, tally: UsageTally? = null, encode: (useCompletionParam: Boolean) -> String): String {
        val key = "${profile.baseUrl}|${profile.model}"
        while (true) {
            val preferNew = key in wantsCompletionTokens
            val body = withoutParams(encode(preferNew), droppedParams[key].orEmpty())
            try {
                return postChatJson(profile, body, tally)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message.orEmpty()
                if (!preferNew && msg.contains("max_completion_tokens")) {
                    wantsCompletionTokens.add(key)
                    DebugLog.i("trans", "模型要求 max_completion_tokens，切換參數重試並記住（${profile.model}）")
                    continue
                }
                val reject = rejectedOptionalParam(msg, body) ?: throw e
                droppedParams.merge(key, setOf(reject)) { a, b -> a + b }
                DebugLog.i("trans", "模型不收 $reject，拿掉重試並記住（${profile.model}）")
            }
        }
    }

    private suspend fun postChat(profile: AiProfile, body: ChatRequest, tally: UsageTally? = null): String =
        postChatAdaptive(profile, tally) { useNew ->
            json.encodeToString(
                if (useNew) body.copy(maxTokens = null, maxCompletionTokens = body.maxTokens) else body,
            )
        }

    /** OpenAI 相容 POST /chat/completions（body 已序列化）。文字翻譯與 vision 共用。 */
    private suspend fun postChatJson(profile: AiProfile, bodyJson: String, tally: UsageTally? = null, cacheTtl: String? = null): String {
        // Claude 官方 API：轉原生 /v1/messages（prompt caching＋避開相容端點的參數 400），回應轉回 OpenAI 形狀
        val native = AnthropicBridge.isNative(profile.baseUrl)
        val req = Request.Builder().apply {
            if (native) {
                url(AnthropicBridge.messagesUrl(profile.baseUrl))
                AnthropicBridge.headers(profile.apiKey).forEach { (k, v) -> header(k, v) }
            } else {
                url(profile.baseUrl.trimEnd('/') + "/chat/completions")
                header("Authorization", "Bearer ${profile.apiKey}")
            }
        }
            .header("Content-Type", "application/json")
            .post((if (native) AnthropicBridge.toMessagesBody(bodyJson, cacheTtl) else bodyJson).toRequestBody(jsonMedia))
            .build()
        val call = Http.client.newCall(req)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { resp ->
                            val text = resp.body?.string().orEmpty()
                            // take(400)：Groq 限流訊息的「Please try again in Xs」約在 200~300 字處，截 200 會把秒數砍掉
                            if (!resp.isSuccessful) error("翻譯 API 失敗 HTTP ${resp.code}：${text.take(400)}")
                            val parsed = json.decodeFromString<ChatResponse>(
                                if (native) AnthropicBridge.toOpenAiResponse(text) else text,
                            )
                            // usage 入帳在空內容檢查之前——推理吃光預算的回應也真的扣了錢
                            parsed.usage?.let { u ->
                                val completion = maxOf(u.completionTokens, u.totalTokens - u.promptTokens)
                                tally?.add(u.promptTokens, completion, u.cachedTokens)
                                // 每請求一行：驗證前綴快取（0.5.56）真的命中——快取=0 就是前綴被什麼切斷了
                                DebugLog.i("trans", "usage prompt=${u.promptTokens} 快取=${u.cachedTokens} 輸出=$completion")
                            }
                            val choice = parsed.choices.firstOrNull()
                                ?: error("翻譯 API 沒有回傳 choices")
                            val content = choice.message.content.orEmpty()
                            // 空 content ≠ 模型壞掉：thinking 模型推理吃光預算就長這樣。
                            // 把 finish_reason／推理長度寫進訊息，診斷不必再猜（0.5.16）
                            if (content.isBlank()) {
                                val reasoning = choice.message.reasoningContent?.length ?: 0
                                throw EmptyContentException(
                                    "翻譯 API 回傳空內容（finish_reason=${choice.finishReason ?: "?"}" +
                                        (if (reasoning > 0) "，推理 $reasoning 字" else "") + "）",
                                )
                            }
                            content
                        }
                    }
                    if (cont.isActive) {
                        result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
                    }
                }
            })
        }
    }

    /** 嚴格解析結構化譯文；缺段、重複 id、空值或異常膨脹都整批拒絕，不寫入快取。 */
    internal fun parseTranslationJson(resp: String, original: List<String>): List<String> {
        val arr = extractJsonArray(resp)
            ?: throw TranslationFormatException("翻譯 API 未回傳 JSON 陣列")
        val items = try {
            json.decodeFromString<List<TranslationOutput>>(arr)
        } catch (e: Exception) {
            // 只記形狀（每筆的欄位名與字串長度），不記內容——診斷「模型改用別的欄位名」用（0.5.88）
            DebugLog.w("trans", "譯文陣列形狀：${arrayShape(arr)}")
            // 物件結尾多逗號、陣列多一個 ] 之類（0.2.6 實測 Gemini／Luna 都有）：逐物件搶救，
            // 下面段落數與 id 檢查照舊，湊不齊整批才算格式錯誤
            val salvaged = Regex("\\{[^{}]*\\}").findAll(arr)
                .mapNotNull { m -> runCatching { lenientJson.decodeFromString<TranslationOutput>(m.value) }.getOrNull() }
                .toList()
            if (salvaged.size != original.size) throw TranslationFormatException("翻譯 API JSON 格式錯誤", e)
            DebugLog.w("trans", "譯文陣列壞掉，逐物件搶救 ${salvaged.size} 段")
            salvaged
        }
        if (items.size != original.size || items.map { it.id }.toSet().size != items.size) {
            throw TranslationFormatException("翻譯 API 段落數量或 id 不一致")
        }
        val byId = items.associateBy { it.id }
        var drifted = 0
        val out = original.indices.map { id ->
            val item = byId[id]
            // text 備援：值必須跟原文不同（模型把韓文原文照抄回來就不能當譯文）
            val translated = item?.translation?.trim()?.takeIf { it.isNotEmpty() }
                ?: item?.text?.trim()?.takeIf { it.isNotEmpty() && it != original[id].trim() }?.also { drifted++ }
                ?: throw TranslationFormatException("翻譯 API 缺少段落 id=$id")
            val maxLength = maxOf(500, original[id].length * 4 + 100)
            if (translated.length > maxLength) {
                throw TranslationFormatException("段落 id=$id 譯文長度異常")
            }
            // 模型把韓／日文原文照抄回來：收下會寫進快取，之後每次開都是原文。當格式錯誤走重試／拆批
            if (translated == original[id].trim() && UNTRANSLATED_LETTERS.containsMatchIn(translated)) {
                throw TranslationFormatException("段落 id=$id 譯文與原文相同")
            }
            replaceLiteraryWords(toTraditional(normalizePunctuation(translated)))
        }
        if (drifted > 0) DebugLog.w("trans", "譯文欄位名漂移：$drifted/${original.size} 段用 text 收下")
        return out
    }

    /**
     * 文言腔副詞硬替換（0.5.58）：規則 9 與禁詞表都禁了「驀地」，模型偶爾照樣漏——這幾個詞
     * 在現代白話裡沒有第二種讀法，後處理零 token 直接換掉最可靠。只收**無歧義的雙字詞**；
     * 「猛地」一定是副詞（沒有「猛」＋「地方」的組合）。單字詞（忒／甭）不做，誤傷風險高。
     */
    internal fun replaceLiteraryWords(s: String): String {
        if (LITERARY_WORDS.none { s.contains(it.first) }) return s
        var out = s
        for ((from, to) in LITERARY_WORDS) out = out.replace(from, to)
        return out
    }

    /**
     * 韓文引號預轉（0.5.58）：原文對話用 ASCII 的 "…"／'…'，模型常把它們當可有可無的符號整組吃掉；
     * 送模型前先轉成 「」／『』（CJK 括號的保留率高得多），**只動送出的副本、不動存檔與畫面**
     * （段落 hash 掛原文，不受影響）。彎引號有方向 1:1 對映；直引號用開／關狀態機配對：
     * 落單的直引號原樣留下；`'` 夾在拉丁字母／數字之間（don't、O'Neil）是撇號不動。
     * 韓文助詞黏在關引號後（'이선'이）：關引號後接諺文屬正常，不當撇號。純函式、可測。
     */
    internal fun cjkQuotes(s: String): String {
        if (s.none { it == '"' || it == '\'' || it == '\u201C' || it == '\u201D' || it == '\u2018' || it == '\u2019' }) return s
        fun latin(c: Char?) = c != null && (c.isLetterOrDigit() && c.code < 0x3000)
        val sb = StringBuilder(s.length)
        var dOpen = false
        var sOpen = false
        // 直引號成對才轉：先數一遍，奇數＝有落單，該種引號整段不動（寧可保留原樣也不要錯配）
        val dCount = s.count { it == '"' }
        val sCount = s.withIndex().count { (i, c) -> c == '\'' && !(latin(s.getOrNull(i - 1)) && latin(s.getOrNull(i + 1))) }
        s.forEachIndexed { i, c ->
            when (c) {
                '\u201C' -> sb.append('「')
                '\u201D' -> sb.append('」')
                '\u2018' -> sb.append(if (latin(s.getOrNull(i - 1)) && latin(s.getOrNull(i + 1))) c else '『')
                '\u2019' -> sb.append(if (latin(s.getOrNull(i - 1)) && latin(s.getOrNull(i + 1))) c else '』')
                '"' -> if (dCount % 2 == 0) { sb.append(if (dOpen) '」' else '「'); dOpen = !dOpen } else sb.append(c)
                '\'' -> {
                    val apostrophe = latin(s.getOrNull(i - 1)) && latin(s.getOrNull(i + 1))
                    if (apostrophe || sCount % 2 != 0) sb.append(c)
                    else { sb.append(if (sOpen) '』' else '『'); sOpen = !sOpen }
                }
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /**
     * 譯文標點正規化：緊鄰 CJK 的半形 ,?!;: → 全形。
     * 模型偶發整批用半形標點（違反全形鐵則、批間不一致），在譯文唯一出口統一修掉；
     * 拉丁詞之間的標點（如 "cutback, ok"、"10:30"）兩側無 CJK，保留不動。
     */
    internal fun normalizePunctuation(s: String): String {
        if (s.isEmpty()) return s
        // ASCII 刪節號 → 全形刪節號（3+ 個點；小數 3.5 只有 1 點不受影響）
        val src = if (s.contains("...")) s.replace(ASCII_DOTS, "……") else s
        fun cjk(c: Char?): Boolean = c != null && (
            c.code in 0x4E00..0x9FFF || // 漢字
                c.code in 0x3000..0x303F || // CJK 標點（。「」…）
                c.code in 0xFF01..0xFF60 || // 全形標點/字元（，！？…）
                c.code in 0xAC00..0xD7AF // 諺文（保險）
            )
        val sb = StringBuilder(src.length)
        src.forEachIndexed { i, c ->
            when (c) {
                // 中式彎引號 → 台灣引號（模型偶發、單段重翻尤其常見）。彎引號有方向性、可安全 1:1 對映
                '“' -> sb.append('「')
                '”' -> sb.append('」')
                // 彎單引號只在緊鄰 CJK 時轉（don’t 這種英文縮寫撇號不能動）
                '‘' -> sb.append(if (cjk(src.getOrNull(i - 1)) || cjk(src.getOrNull(i + 1))) '『' else c)
                '’' -> sb.append(if (cjk(src.getOrNull(i - 1)) || cjk(src.getOrNull(i + 1))) '』' else c)
                else -> {
                    val repl = when (c) {
                        ',' -> '，'
                        '?' -> '？'
                        '!' -> '！'
                        ';' -> '；'
                        ':' -> '：'
                        else -> null
                    }
                    // 規則 10 的存疑標記「[?原文]」：? 後面緊接韓/日文＝會被判定緊鄰 CJK 轉成全形，
                    // 標記形狀就跑掉（日後若要做「列出全章存疑詞」也難比對）。緊接在 [ 之後的 ? 不動。
                    val unknownMarker = c == '?' && src.getOrNull(i - 1) == '['
                    sb.append(
                        if (repl != null && !unknownMarker &&
                            (cjk(src.getOrNull(i - 1)) || cjk(src.getOrNull(i + 1)))
                        ) {
                            repl
                        } else {
                            c
                        },
                    )
                }
            }
        }
        return sb.toString()
    }

    /**
     * 簡→繁字元正規化（DeepSeek 等偶發漏簡體字，在譯文出口統一修掉）。
     * 只收「一對一無歧義」字：后/里/发/面/只/干/冲/复/尽/脏/钟/斗/汇/历/签外的歧義字刻意不收
     * （寧可漏掉罕見殘簡，不可把「皇后」改成「皇後」）；**朴 絕不可轉**——韓姓 박＝朴（박PD→朴PD）。
     */
    internal fun toTraditional(s: String): String {
        if (s.isEmpty()) return s
        var changed = false
        val sb = StringBuilder(s.length)
        for (c in s) {
            val t = S2T[c]
            if (t != null) { changed = true; sb.append(t) } else sb.append(c)
        }
        return if (changed) sb.toString() else s
    }

    private fun extractJsonArray(resp: String): String? {
        // thinking 模型（qwen/deepseek 系）會把 <think>…</think> 推理混在 content 裡，
        // 其中的 [ ] 會把「首 [ 到尾 ]」的抓取範圍污染 → 先剝掉再找陣列（沒閉合的 think＝截斷，剝到尾）
        val cleaned = resp
            .replace(Regex("(?s)<think>.*?</think>"), "")
            .replace(Regex("(?s)<think>.*$"), "")
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        return if (start >= 0 && end > start) cleaned.substring(start, end + 1) else null
    }

    /** 陣列前三筆的欄位名＋值長度（值不記），解析失敗時看模型到底回了什麼結構。 */
    private fun arrayShape(arr: String): String = runCatching {
        val a = json.parseToJsonElement(arr).jsonArray
        val heads = a.take(3).joinToString(" ") { el ->
            val o = el as? kotlinx.serialization.json.JsonObject ?: return@joinToString el.javaClass.simpleName
            "{" + o.entries.joinToString(",") { (k, v) ->
                val len = (v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.length
                if (len != null) "$k:len$len" else "$k:${v.javaClass.simpleName}"
            } + "}"
        }
        "n=${a.size} $heads"
    }.getOrElse { "無法解析：${it.message?.substringBefore("JSON input")?.take(80)}" }

    /** 只記錄形狀，不把小說、譯文或名詞內容寫入 debug log。 */
    private fun responseShape(resp: String): String {
        val trimmed = resp.trimStart()
        val kind = when {
            trimmed.isEmpty() -> "empty"
            trimmed.startsWith("[") -> "array"
            trimmed.startsWith("```") -> "code-fence"
            trimmed.startsWith("{") -> "object"
            else -> "text"
        }
        return "chars=${resp.length} kind=$kind hasArray=${resp.indexOf('[') >= 0 && resp.lastIndexOf(']') > resp.indexOf('[')}"
    }

    private fun sanitizeGlossary(glossary: List<GlossaryTerm>): List<GlossaryTerm> =
        glossary.mapNotNull { g ->
            val safeTerm = sanitizeGlossaryValue(g.term) ?: return@mapNotNull null
            val safeZh = sanitizeGlossaryValue(g.zh) ?: return@mapNotNull null
            // type 只允許短標籤；note 有填才送、過不了消毒就丟 note 留詞
            val safeType = g.type.trim().take(8).takeIf { t -> t.isNotEmpty() && t.none { it.isISOControl() } }.orEmpty()
            val safeNote = sanitizeGlossaryNote(g.note).orEmpty()
            GlossaryTerm(safeTerm, safeZh, safeType, safeNote)
        }

    /** 名詞抽取的 knownGlossary 仍用扁平對照（只是防重抽，不需分級）。 */
    private fun sanitizeGlossary(glossary: Map<String, String>): Map<String, String> =
        glossary.entries.mapNotNull { (term, zh) ->
            val safeTerm = sanitizeGlossaryValue(term) ?: return@mapNotNull null
            val safeZh = sanitizeGlossaryValue(zh) ?: return@mapNotNull null
            safeTerm to safeZh
        }.toMap()

    private fun sanitizeGlossaryValue(raw: String): String? {
        val value = raw.trim()
        if (value.length !in 1..MAX_GLOSSARY_VALUE_LENGTH) return null
        if (value.any { it.isISOControl() }) return null
        if (FORBIDDEN_GLOSSARY_MARKERS.any(value::contains)) return null
        return value
    }

    /** 譯注：換行併成空白、超長截斷；仍含標記就不送（詞本身照送）。 */
    private fun sanitizeGlossaryNote(raw: String): String? {
        val value = raw.replace(Regex("\\s+"), " ").trim().take(MAX_GLOSSARY_NOTE_LENGTH)
        if (value.isEmpty() || value.any { it.isISOControl() }) return null
        if (FORBIDDEN_GLOSSARY_MARKERS.any(value::contains)) return null
        return value
    }

    @Serializable
    private data class ChatRequest(
        val model: String,
        val messages: List<Message>,
        val temperature: Double = 0.3,
        @SerialName("max_tokens") val maxTokens: Int? = null,
        /** OpenAI 新款（gpt-5 系）用；與 maxTokens 二擇一（postChatAdaptive 撞 400 自動切換）。 */
        @SerialName("max_completion_tokens") val maxCompletionTokens: Int? = null,
        /** DeepSeek V4 關閉思考模式；null＝不送（其他供應商不受影響）。見 [AiProfile.disableThinking]。 */
        val thinking: ThinkingConfig? = null,
        /** Groq 關思考（qwen3 系吃 "none"）；null＝不送。見 [AiProfile.disableThinking]。 */
        @SerialName("reasoning_effort") val reasoningEffort: String? = null,
        val stream: Boolean = false,
    )

    /**
     * DeepSeek 思考模式開關。官方文件寫 `extra_body={"thinking":{"type":"disabled"}}`——
     * 那是 Python SDK 的包裝，實際 HTTP body 就是**頂層** `"thinking"` 欄位。
     */
    @Serializable
    internal data class ThinkingConfig(val type: String)

    @Serializable
    private data class Message(val role: String, val content: String)

    // ── vision（圖片翻譯）用：content 是 parts 陣列（text / image_url），OpenAI 相容 ──
    @Serializable
    private data class VisionChatRequest(
        val model: String,
        val messages: List<VisionMessage>,
        val temperature: Double = 0.3,
        @SerialName("max_tokens") val maxTokens: Int? = null,
        /** OpenAI 新款（gpt-5 系）用；與 maxTokens 二擇一（postChatAdaptive 撞 400 自動切換）。 */
        @SerialName("max_completion_tokens") val maxCompletionTokens: Int? = null,
        /** DeepSeek V4 關閉思考模式；null＝不送。見 [AiProfile.disableThinking]。 */
        val thinking: ThinkingConfig? = null,
        /** Groq 關思考（qwen3 系吃 "none"）；null＝不送。見 [AiProfile.disableThinking]。 */
        @SerialName("reasoning_effort") val reasoningEffort: String? = null,
        val stream: Boolean = false,
    )

    @Serializable
    private data class VisionMessage(val role: String, val content: List<ContentPart>)

    @Serializable
    private data class ContentPart(
        val type: String,
        val text: String? = null,
        @SerialName("image_url") val imageUrl: ImageUrlPart? = null,
    )

    @Serializable
    private data class ImageUrlPart(val url: String)

    @Serializable
    private data class TranslationPayload(
        /** 按批過濾模式才帶；名詞表在 system 時省略（0.5.56）。 */
        val glossary: List<GlossaryTerm> = emptyList(),
        val paragraphs: List<TranslationInput>,
        /** 本批前面的原文段落（唯讀脈絡；主詞/代詞指涉判斷用），空批省略。 */
        val context: List<String> = emptyList(),
    )

    @Serializable
    private data class TranslationInput(val id: Int, val text: String)

    @Serializable
    /** 模型偶爾把輸入的欄位名 `text` 照抄到輸出（0.5.89 實錄：同一筆第 0 段 translation、第 1 段起 text），備援收下。 */
    private data class TranslationOutput(val id: Int, val translation: String? = null, val text: String? = null)

    @Serializable
    private data class GlossaryPayload(
        val knownGlossary: Map<String, String>,
        val novelText: String,
        val needGender: List<String> = emptyList(),
    )

    @Serializable
    private data class ChatResponse(val choices: List<Choice> = emptyList(), val usage: UsageDto? = null)

    /**
     * OpenAI 相容回應的 token 用量（0.5.55）。所有主流供應商都回；缺欄補 0、整組缺＝null。
     * total_tokens 一併解析：Gemini 的 OpenAI 相容端點把隱含 thinking 算進 total 卻不進
     * completion（計費照收），入帳時取 max(completion, total−prompt) 才誠實。
     */
    @Serializable
    internal data class UsageDto(
        @SerialName("prompt_tokens") val promptTokens: Long = 0,
        @SerialName("completion_tokens") val completionTokens: Long = 0,
        @SerialName("total_tokens") val totalTokens: Long = 0,
        /** DeepSeek 專屬：prompt 裡命中前綴快取的 token 數（0.5.57，驗證 0.5.56 的名詞表搬家）。 */
        @SerialName("prompt_cache_hit_tokens") val promptCacheHitTokens: Long = 0,
        /** OpenAI／Groq／Gemini 相容端點的寫法：`prompt_tokens_details.cached_tokens`。 */
        @SerialName("prompt_tokens_details") val promptTokensDetails: PromptTokensDetails? = null,
    ) {
        val cachedTokens: Long get() = maxOf(promptCacheHitTokens, promptTokensDetails?.cachedTokens ?: 0)
    }

    @Serializable
    internal data class PromptTokensDetails(@SerialName("cached_tokens") val cachedTokens: Long = 0)

    @Serializable
    private data class Choice(
        val message: RespMessage = RespMessage(),
        @SerialName("finish_reason") val finishReason: String? = null,
    )

    /**
     * 回應端的 message：**content 必須可為 null**——部分 thinking 模型（deepseek reasoner 系、
     * 各家 o 系）在推理吃光預算時回 `"content": null`，用請求端的 [Message]（非 null String）
     * 解析會直接拋序列化例外、看不出真正死因。`reasoning_content` 只用來寫進診斷訊息。
     */
    @Serializable
    private data class RespMessage(
        val content: String? = null,
        @SerialName("reasoning_content") val reasoningContent: String? = null,
    )

    internal companion object {
        // 全域同時在飛的 LLM 請求上限（前景＋預載共用）。保守值，實測穩定可調 3
        /**
         * 連線層暫時性錯誤（0.5.15）：**只能靠型別判斷**——實案訊息
         * 「failed to connect to /192.0.2.10 (port 8080) … after 20000ms」
         * 與「Failed to connect to api.openai.com/…:443」都不含 timeout 等關鍵字，
         * 舊的字串比對判成不可重試→使用者手動按三次才成功。
         * 遞迴看 cause：OkHttp 常把底層 IO 例外包一層。
         */
        internal fun isTransientNetworkError(e: Throwable?): Boolean = when (e) {
            null -> false
            // SocketTimeoutException（含連線／讀取逾時）與 OkHttp callTimeout 都屬 InterruptedIOException
            is java.io.InterruptedIOException,
            is java.net.ConnectException,
            is java.net.UnknownHostException,
            is java.net.SocketException,
            is javax.net.ssl.SSLException,
            -> true
            else -> isTransientNetworkError(e.cause)
        }

        /**
         * API 層可重試錯誤：限流／配額，或 HTTP 408/425/429/5xx。
         * 狀態碼比對綁 "http {code}" 前綴——舊版直接找 "500"/"502" 子字串會被
         * IP、port、回應內文誤中（如 port 50029、錯誤訊息裡的數字）。
         * 限流字樣要比整個詞：單找 "rate" 會誤中 Gemini 404 的 "generateContent"。
         */
        internal fun isRetryableApiError(message: String?): Boolean {
            val m = (message ?: "").lowercase()
            if (isOutOfCredit(m)) return false
            if (RATE_LIMIT_HINTS.any { it in m }) return true
            return RETRYABLE_HTTP_CODES.any { "http $it" in m }
        }

        /** 餘額／額度用完（OpenAI 也回 429）：重試只會一直失敗，要讓使用者去儲值。 */
        internal fun isOutOfCredit(message: String?): Boolean {
            val m = (message ?: "").lowercase()
            return OUT_OF_CREDIT_HINTS.any { it in m }
        }

        private val RETRYABLE_HTTP_CODES = listOf(408, 425, 429, 500, 502, 503, 504, 529)
        private val RATE_LIMIT_HINTS = listOf(
            "rate limit", "rate_limit", "ratelimit", "too many requests", "quota exceeded", "resource_exhausted",
        )
        private val OUT_OF_CREDIT_HINTS = listOf("insufficient_quota", "insufficient balance", "insufficient_balance")

        /** 空回應翻倍重試的天花板——再高只是讓 thinking 模型多燒錢，不會生出 content。 */
        const val CONNECTION_TEST_WORD = "안녕하세요"
        const val MAX_TOKEN_BUDGET = 32_768

        /** 413 縮預算的地板：滿批 900 字的譯文＋JSON 包裝約 1500 token，2048 夠用。 */
        const val MIN_TOKEN_BUDGET = 2048

        /**
         * 供應商在錯誤訊息裡明講的等待秒數（Groq 429「Please try again in 7.664s」）→
         * 毫秒＋緩衝 750ms；cap 70 秒（TPM 是 60 秒滾動窗，再長不合理）。抓不到回 null。
         */
        internal fun retryAfterMs(message: String?): Long? =
            Regex("""try again in ([0-9]+(?:\.[0-9]+)?)\s*s""", RegexOption.IGNORE_CASE)
                .find(message ?: "")?.groupValues?.get(1)?.toDoubleOrNull()
                ?.let { ((it * 1000).toLong() + 750L).coerceIn(1000L, 70_000L) }

        /**
         * Groq 型「請求本身超過配額上限」（HTTP 413 request_too_large）：Groq 把 prompt＋
         * max_tokens 一起算進 TPM 估算，超標直接拒收——縮 max_tokens 才會過，等待無效。
         */
        internal fun isRequestTooLarge(message: String?): Boolean {
            val m = (message ?: "").lowercase()
            return "http 413" in m || "request too large" in m || "too large for model" in m
        }

        const val MAX_CONCURRENT_LLM = 2


        /** 互動單發（單段重翻）獨立通道名額：連點幾段就同時跑幾段，不與整章批次互擠。 */
        const val MAX_CONCURRENT_INTERACTIVE = 2
        // 批次縮小：每批更快回、單批 timeout 風險更低、進度更新更頻繁（對慢的端點友善）
        const val MAX_BATCH_CHARS = 900
        const val MAX_GLOSSARY_CANDIDATES = 20

        /**
         * 名詞表按批過濾（0.4.54）：詞條或其部件（多字詞拆空白/間隔號，長度≥2）出現在
         * [sourceText]（本批原文＋context）才注入。韓文助詞黏在詞幹後（레오나르도가），
         * substring 比對天然命中；全名詞條（레오나르도 블레인）靠部件比對接住只出現名的批。
         * 單字詞條（형）不拆件、整詞比對。純函式，可單元測試。
         */
        internal fun relevantGlossary(
            glossary: List<GlossaryTerm>,
            sourceText: String,
        ): List<GlossaryTerm> = glossary.filter { g ->
            termTokens(g.term).any { sourceText.contains(it) }
        }

        /**
         * 每批實際注入的名詞表（0.5.11，整章批次與單段重翻共用）：字面相關詞（優先）∪
         * **全部人名/稱呼骨幹**。韓文章節後段常只剩代詞/稱呼/省略主詞，字面比對越來越少
         * ＝譯名越翻越飄；人名/稱呼是主詞推斷的原料，不能被字面過濾掉。
         * 上限 [BATCH_GLOSSARY_CAP] 防 Groq 等把請求大小算配額的供應商 413。
         */
        internal fun glossaryForBatch(
            glossary: List<GlossaryTerm>,
            sourceText: String,
        ): List<GlossaryTerm> {
            val relevant = relevantGlossary(glossary, sourceText)
            val backbone = glossary.filter { it.type == "人名" || it.type == "稱呼" }
            return (relevant + backbone).distinct().take(BATCH_GLOSSARY_CAP)
        }

        internal const val BATCH_GLOSSARY_CAP = 100

        /**
         * 整份名詞表放 system 的上限（0.5.56）。一條約 30 token，400 條≈12K token：
         * 快取命中後每批只算 ¥0.0003，miss 一次（每本書第一批）約 ¥0.04。超過就退回按批過濾。
         */
        internal const val SYSTEM_GLOSSARY_CAP = 400

        /**
         * Claude 官方 API 的上限（0.5.76）。400 是為 Groq 類「請求大小算配額」的供應商設的；
         * Claude 沒這限制、讀快取 0.1 倍價，超過 400 條退回按批過濾反而每筆多付約 4K 全價輸入
         * （實帳：430 條那批每話 0.105 USD，399 條時 0.086）。1500 條≈45K token，仍遠小於 context。
         */
        internal const val CLAUDE_SYSTEM_GLOSSARY_CAP = 1500

        internal fun systemGlossaryCap(profile: AiProfile): Int =
            if (AnthropicBridge.isNative(profile.baseUrl)) CLAUDE_SYSTEM_GLOSSARY_CAP else SYSTEM_GLOSSARY_CAP

        private fun termTokens(term: String): List<String> {
            val t = term.trim()
            if (t.isEmpty()) return emptyList()
            val parts = t.split(Regex("""[\s·・.．]+""")).filter { it.length >= 2 }
            // 韓文人名「去姓」token（0.5.9 實案）：名詞表存全名 정이선，正文常只寫 이선／이선아——
            // 全名比對不到＝該段丟失譯名支援（單段重翻只帶 1~2 詞、人名照樣飄）。
            // 3 字名去單姓、4 字名去複姓（남궁/선우…）；多比對到只是多注入一詞，成本極小、方向安全。
            val given = (listOf(t) + parts).mapNotNull { p ->
                if (!p.all { c -> c in '가'..'힣' }) return@mapNotNull null
                when (p.length) {
                    3 -> p.drop(1)
                    4 -> p.drop(2)
                    else -> null
                }
            }
            return (listOf(t) + parts + given).distinct()
        }
        /** 譯文裡出現就代表沒翻（諺文、假名）；漢字不算，原文是漢字專名時照抄是正常的。 */
        private val UNTRANSLATED_LETTERS = Regex("[\\uAC00-\\uD7A3\\u3131-\\u318E\\u3040-\\u30FF]")
        const val MAX_GLOSSARY_VALUE_LENGTH = 40
        /** 譯注比詞長：名詞表畫面可寫三行、問譯法回 200 字內；超過就截斷，不整條丟。 */
        const val MAX_GLOSSARY_NOTE_LENGTH = 200
        const val SPLIT_REQUEST_GAP_MS = 700L
        // ⚠️ 要跟 extractGlossary prompt 的 type 集合同步——v0.3.4 加「稱呼」時漏了這裡，AI 抽的稱呼全被默默丟掉
        val ALLOWED_GLOSSARY_TYPES = setOf("人名", "地名", "組織", "稱呼", "設定")

        /** 跨批上下文段數：每批附前 N 段原文（各截 300 字）給模型判斷主詞指涉。 */
        private const val CONTEXT_PARAS = 2

        /** ASCII 刪節號（3+ 點）→ 全形……。 */
        private val ASCII_DOTS = Regex("""\.{3,}""")

        /** 名詞抽取視窗：每窗字元數／每 15K 字加一窗／窗數上限（80K 字大章＝6 窗、取樣 24K 字）。 */
        private const val EXTRACT_WINDOW_CHARS = 4000
        private const val WINDOW_STRIDE = 15_000
        private const val MAX_EXTRACT_WINDOWS = 6

        // 簡→繁對照，「簡繁」相鄰成對編碼（每對獨立、寫錯一對不牽連全表）。
        // 只收一對一無歧義字；歧義字（后里发面只干冲复尽脏钟斗汇历签→簽已無歧義故收）與韓姓 朴 不收。
        private val S2T_PAIRS =
            "们們说說这這对對时時会會为為来來开開关關门門问問间間东東车車马馬鸟鳥龙龍学學习習书書写寫读讀话話语語" +
                "请請谢謝谁誰让讓见見觉覺视視观觀现現实實买買卖賣财財货貨贵貴费費资資赛賽质質边邊过過还還进進远遠运運" +
                "连連迟遲选選递遞长長张張帐帳处處备備变變战戰单單弹彈兽獸点點热熱烦煩灯燈烧燒爱愛脑腦脸臉腾騰兴興举舉" +
                "旧舊难難鸡雞离離双雙欢歡权權树樹样樣桥橋机機杀殺条條极極构構枪槍标標检檢业業严嚴丽麗乐樂乡鄉争爭亚亞" +
                "产產亲親亿億仅僅从從仓倉众眾优優传傳伤傷价價体體侧側侦偵债債倾傾偿償儿兒兰蘭兹茲养養冯馮决決况況冻凍" +
                "净淨凑湊击擊刘劉则則刚剛创創别別剑劍剧劇办辦务務动動势勢劳勞医醫华華协協卫衛厅廳压壓厌厭厨廚县縣参參" +
                "叙敘叶葉号號叹嘆吓嚇吕呂吗嗎吨噸听聽启啟呜嗚员員响響哑啞哟喲唤喚啸嘯喷噴嘱囑团團园園围圍国國图圖圆圓" +
                "圣聖场場坏壞块塊坚堅坛壇垫墊够夠头頭夹夾夺奪奋奮奖獎妆妝妇婦妈媽娇嬌宁寧宝寶宠寵审審宪憲宫宮寝寢寻尋" +
                "导導寿壽将將尔爾尘塵尝嘗层層属屬岁歲岛島崭嶄币幣师師带帶帮幫广廣庄莊庆慶库庫应應庙廟废廢异異弃棄弥彌" +
                "弯彎归歸当當录錄彻徹径徑恋戀恳懇恶惡恼惱悬懸惊驚惧懼惨慘惯慣愿願懒懶怀懷态態怜憐总總恒恆户戶扑撲执執" +
                "扩擴扫掃扬揚抢搶护護报報担擔拟擬拢攏拣揀拥擁择擇挂掛挚摯挥揮损損换換据據掷擲搂摟摄攝摆擺撑撐敌敵数數" +
                "断斷无無显顯晕暈晓曉暂暫术術杂雜杨楊柜櫃梦夢楼樓栏欄欧歐残殘壳殼毁毀毕畢毙斃气氣汉漢汤湯沟溝没沒泪淚" +
                "泽澤洁潔浅淺济濟浑渾浓濃涛濤涂塗涨漲渐漸渔漁温溫湾灣满滿滚滾滨濱灭滅灵靈灾災炉爐炼煉烂爛烛燭爷爺牵牽" +
                "犹猶状狀独獨狭狹猎獵猫貓献獻玛瑪环環琐瑣电電画畫畅暢疗療疯瘋痒癢皱皺盐鹽监監盖蓋盘盤卢盧确確码碼砖磚" +
                "础礎祸禍禅禪秃禿种種积積称稱稳穩穷窮窝窩窜竄竖豎竞競笔筆简簡签簽类類粮糧紧緊纠糾红紅纤纖约約级級纪紀" +
                "纯純纱紗纳納纵縱纷紛纸紙纹紋线線练練组組细細织織终終绊絆结結绍紹经經绑綁绒絨绕繞络絡绝絕统統继繼绩績" +
                "绪緒续續绯緋维維绵綿缓緩编編缘緣缚縛缝縫缩縮缠纏罗羅罚罰罢罷义義耸聳聪聰联聯聋聾职職肃肅肠腸肤膚肮骯" +
                "胀脹胁脅脉脈脱脫舰艦舱艙艰艱艺藝节節苏蘇药藥荐薦荣榮获獲营營萧蕭蓝藍虑慮虚虛虫蟲蚁蟻蚂螞蜡蠟衬襯补補" +
                "装裝裤褲规規觅覓览覽誉譽计計订訂认認讨討训訓议議讯訊记記讲講讶訝许許论論讽諷设設访訪证證评評识識诈詐" +
                "诉訴诊診词詞译譯试試诗詩诚誠诞誕询詢详詳误誤诱誘诵誦诸諸诺諾课課调調谅諒谈談谊誼谋謀谎謊谜謎谣謠谦謙" +
                "谨謹谬謬贝貝负負贡貢责責贤賢败敗账帳贪貪贫貧购購贯貫贴貼贼賊赏賞赐賜赔賠赖賴赚賺赠贈赢贏赶趕趋趨跃躍" +
                "践踐踪蹤躯軀转轉轮輪软軟轰轟轻輕载載较較辅輔辆輛辈輩辉輝辞辭辩辯辫辮达達迁遷迈邁违違适適逊遜遗遺邮郵" +
                "邻鄰郑鄭释釋针針钉釘钓釣钝鈍钞鈔钢鋼钥鑰钱錢钻鑽铁鐵铃鈴铅鉛银銀铺鋪链鏈销銷锁鎖锅鍋锋鋒错錯锦錦键鍵" +
                "锻鍛镇鎮镜鏡闪閃闭閉闯闖闲閒闷悶闹鬧闻聞阁閣阔闊队隊阳陽阴陰阵陣阶階际際陆陸陈陳隐隱雾霧韩韓页頁顶頂" +
                "项項顺順须須顽頑顾顧顿頓预預领領颇頗颈頸频頻题題颜顏额額风風飘飄饥飢饭飯饮飲饰飾饱飽饶饒馆館驱驅驾駕" +
                "验驗骂罵骄驕骑騎骗騙鱼魚鲁魯鲜鮮鸣鳴鸿鴻麦麥黄黃齐齊齿齒强強万萬与與内內军軍农農却卻声聲壶壺悦悅惭慚" +
                "愤憤墙牆壮壯静靜韵韻凤鳳凭憑减減凉涼剂劑劝勸励勵劲勁匀勻叠疊坟墳坠墜堕墮夸誇娱娛婴嬰宾賓宽寬届屆屡屢" +
                "峡峽帅帥忆憶忧憂怂慫惩懲惫憊惬愜惮憚戏戲扰擾抚撫抛拋拦攔拧擰拨撥挟挾挠撓挡擋挣掙挤擠捞撈捡撿捣搗揽攬" +
                "搁擱搅攪携攜摇搖摊攤敛斂斩斬晋晉晒曬暧曖枫楓柠檸栋棟档檔桨槳槛檻横橫樱櫻橱櫥歼殲殡殯氢氫汹洶沦淪沧滄" +
                "泼潑洒灑浊濁测測浇澆润潤涧澗涩澀渊淵渗滲湿濕溃潰滞滯滩灘灿燦炖燉烁爍烟煙烫燙焕煥狈狽狞獰狮獅狱獄狰猙" +
                "珑瓏琼瓊瓮甕盏盞盗盜睁睜瞒瞞矫矯矿礦砚硯硕碩碍礙礼禮祷禱窃竊窍竅窑窯窥窺笃篤笋筍笺箋筛篩筝箏帘簾篓簍" +
                "粤粵绅紳绎繹绢絹绣繡绫綾绮綺绰綽绳繩综綜绽綻绿綠缀綴缅緬缆纜缉緝缎緞缕縷缤繽缴繳网網羁羈羡羨翘翹聂聶" +
                "肾腎肿腫胆膽胜勝胶膠脐臍脓膿脚腳腻膩舆輿虏虜虾蝦蚀蝕蚕蠶蛮蠻蜕蛻蜗蝸蝉蟬衅釁衔銜袄襖袜襪诀訣诅詛诬誣" +
                "诲誨谓謂谐諧谱譜谴譴贞貞贩販贬貶贮貯贰貳贱賤贷貸贸貿贺賀贿賄赁賃赂賂赋賦赌賭赎贖赵趙轨軌轩軒轴軸辐輻" +
                "辑輯输輸辖轄辗輾辙轍辽遼逻邏遥遙鉴鑒钩鉤钮鈕钦欽钧鈞钳鉗铜銅铝鋁铭銘铲鏟锐銳锡錫锢錮锣鑼锤錘锥錐锯鋸" +
                "镀鍍镶鑲阅閱陕陝隶隸雏雛雳靂颁頒颊頰颖穎颗顆颤顫飒颯飓颶飙飆飞飛饺餃饼餅饿餓馅餡馒饅驰馳驳駁驶駛驻駐" +
                "驼駝骆駱骇駭骏駿骤驟髅髏鬓鬢鲨鯊鲤鯉鲸鯨鳄鱷鸦鴉鸭鴨鸽鴿鹃鵑鹅鵝鹏鵬鹤鶴鹦鸚鹰鷹迹跡涌湧淀澱"

        private val S2T: Map<Char, Char> = buildMap {
            var i = 0
            while (i + 1 < S2T_PAIRS.length) {
                put(S2T_PAIRS[i], S2T_PAIRS[i + 1])
                i += 2
            }
        }

        /** 台灣用語鐵則：注入**所有會輸出中文的路徑**（章節翻譯、名詞抽取、書名、問譯法、圖片）。 */
        val TAIWAN_VOCAB_RULES: String get() = Prompts["taiwanVocabRules"]

        /** 後處理硬替換表（0.5.58，[replaceLiteraryWords]）：提示詞檔裡一行一組「原詞=替換」。 */
        val LITERARY_WORDS: List<Pair<String, String>> by lazy {
            Prompts["literaryWords"].lines().filter { it.isNotBlank() }.map { line ->
                line.substringBefore('=').trim() to line.substringAfter('=').trim()
            }
        }
        /** 每個視窗最多問幾個人的性別（needGender 通道）。 */
        const val MAX_NEED_GENDER = 15
        val GENDERS = setOf("男", "女")
        val FORBIDDEN_GLOSSARY_MARKERS = listOf("\n", "\r", "\t", "[[", "]]", "{", "}", "<", ">", "://")
    }
}
