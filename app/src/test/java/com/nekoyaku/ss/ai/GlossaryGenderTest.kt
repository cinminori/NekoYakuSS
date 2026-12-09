package com.nekoyaku.ss.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** 抽名詞時補性別：對本機的假翻譯服務跑整個 [TranslationService.extractGlossary]，看送出去的資料與收下來的結果。 */
class GlossaryGenderTest {
    @Test
    fun asksOnlyNamesInTextAndMarksFills() {
        val payloads = mutableListOf<String>()
        val reply = """[{"term":"한결","zh":"韓潔","type":"人名","g":"男"},""" + // 已在表裡、要補性別
            """{"term":"지우","zh":"智宇","type":"人名","g":""},""" + // 要補但沒有證據：不算
            """{"term":"서준","zh":"瑞俊","type":"人名","g":"男"},""" + // 已在表裡、沒被問到：不是新詞也不是補件
            """{"term":"민아","zh":"敏雅","type":"人名","g":"女"}]""" // 新詞
        // 極簡 HTTP 伺服器（測試的編譯環境沒有 JDK 內建的 HttpServer）：一個連線回一次就關
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (true) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use {
                    val input = it.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    val buf = ByteArray(Regex("(?i)content-length: *(\\d+)").find(head)!!.groupValues[1].toInt())
                    var got = 0
                    while (got < buf.size) got += input.read(buf, got, buf.size - got)
                    val messages = Json.parseToJsonElement(buf.toString(Charsets.UTF_8)).jsonObject.getValue("messages").jsonArray
                    synchronized(payloads) { payloads += messages[1].jsonObject.getValue("content").jsonPrimitive.content }
                    val resp = ("""{"choices":[{"message":{"content":""" + JsonPrimitive(reply) + """},"finish_reason":"stop"}]}""").toByteArray()
                    it.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(resp)
                        flush()
                    }
                }
            }
        }
        try {
            val profile = AiProfile("p", "p", "http://127.0.0.1:${server.localPort}/v1", "sk-test-0123456789", "m")
            val known = mapOf("한결" to "韓潔", "지우" to "智宇", "서준" to "瑞俊", "태오" to "泰伍")
            val out = runBlocking {
                TranslationService().extractGlossary(
                    listOf("한결은 웃었다. 지우 형이 서준을 불렀다. 민아는 그녀의 가방을 들었다."),
                    profile,
                    known,
                    stableKnown = known,
                    needGender = setOf("한결", "지우", "태오"), // 태오 不在這段文字裡：不問
                )
            }
            val sent = Json.parseToJsonElement(payloads.single()).jsonObject
            assertEquals(listOf("한결", "지우"), sent.getValue("needGender").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(
                listOf(GlossaryCandidate("한결", "韓潔", "人名", "男", genderFill = true), GlossaryCandidate("민아", "敏雅", "人名", "女")),
                out,
            )
        } finally {
            server.close()
        }
    }
}
