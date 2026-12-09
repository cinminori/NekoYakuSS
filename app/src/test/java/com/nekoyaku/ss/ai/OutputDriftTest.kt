package com.nekoyaku.ss.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import com.nekoyaku.ss.data.db.GlossaryRepository
import org.junit.Test

/** 0.5.89：模型把輸入欄位名 text 抄到輸出、名詞陣列中途壞掉——都要能收。 */
class OutputDriftTest {
    private val service = TranslationService()

    @Test
    fun textKeyAcceptedAsTranslationWhenDiffersFromOriginal() {
        val resp = """[{"id":0,"translation":"第一段"},{"id":1,"text":"第二段"}]"""
        assertEquals(listOf("第一段", "第二段"), service.parseTranslationJson(resp, listOf("하나", "둘")))
    }

    @Test
    fun textKeyEchoingOriginalIsRejected() {
        val resp = """[{"id":0,"translation":"第一段"},{"id":1,"text":"둘"}]"""
        assertThrows(TranslationFormatException::class.java) {
            service.parseTranslationJson(resp, listOf("하나", "둘"))
        }
    }

    @Test
    fun translationEchoingKoreanOriginalIsRejected() {
        val resp = """[{"id":0,"translation":"第一段"},{"id":1,"translation":"둘이 왔다."}]"""
        assertThrows(TranslationFormatException::class.java) {
            service.parseTranslationJson(resp, listOf("하나", "둘이 왔다."))
        }
    }

    /** 原文本來就是漢字／英數（專名、編號）時，譯文跟原文一樣是正常的。 */
    @Test
    fun translationSameAsNonKoreanOriginalIsAccepted() {
        val resp = """[{"id":0,"translation":"華山"},{"id":1,"translation":"FBI 2026"}]"""
        assertEquals(listOf("華山", "FBI 2026"), service.parseTranslationJson(resp, listOf("華山", "FBI 2026")))
    }

    @Test
    fun translationArrayWithTrailingJunkIsSalvaged() {
        val original = listOf("하나", "둘")
        val trailingComma = """[{"id":0,"translation":"第一段"},{"id":1,"translation":"第二段"},]"""
        val extraBracket = """[{"id":0,"translation":"第一段"}],{"id":1,"translation":"第二段"}]"""
        val commaInLastObject = """[{"id":0,"translation":"第一段"},{"id":1,"translation":"第二段",}]"""
        assertEquals(listOf("第一段", "第二段"), service.parseTranslationJson(trailingComma, original))
        assertEquals(listOf("第一段", "第二段"), service.parseTranslationJson(commaInLastObject, original))
        assertEquals(listOf("第一段", "第二段"), service.parseTranslationJson(extraBracket, original))
    }

    @Test
    fun brokenTranslationArrayMissingSegmentStillFails() {
        val resp = """[{"id":0,"translation":"第一段"},{"id":1,"translation":"第二"段"}]"""
        assertThrows(TranslationFormatException::class.java) {
            service.parseTranslationJson(resp, listOf("하나", "둘"))
        }
    }

    @Test
    fun glossaryArrayBrokenMidway_salvagesGoodObjects() {
        val src = "청명이 화산의 매화검법을 펼쳤다. 윤종이 보았다."
        val resp = """[{"term":"청명","zh":"青明","type":"人名"},{"term":"매화검법","zh":"梅花"劍法","type":"武功"},{"term":"윤종","zh":"尹宗","type":"人名"}]"""
        val out = service.parseGlossaryJson(resp, src)
        assertEquals(listOf("청명", "윤종"), out.map { it.term })
    }

    @Test
    fun glossaryGender_onlyPeopleAndOnlyMaleFemale() {
        val src = "한서연은 그녀의 선배였다. 차주한 검사."
        val resp = """[{"term":"한서연","zh":"韓書妍","type":"人名","g":"女"},""" +
            """{"term":"선배","zh":"前輩","type":"稱呼","g":"男"},""" +
            """{"term":"차주한","zh":"車柱澖","type":"人名","g":"?"}]"""
        val out = service.parseGlossaryJson(resp, src).associateBy { it.term }
        assertEquals("女", out.getValue("한서연").gender)
        assertEquals("", out.getValue("선배").gender) // 不是人名就不收性別
        assertEquals("", out.getValue("차주한").gender) // 只收「男」「女」
    }

    @Test
    fun genderNoteHelpers() {
        assertEquals("男，主角的前輩", GlossaryRepository.joinNote("男", " 主角的前輩 "))
        assertEquals("男", GlossaryRepository.joinNote("男", ""))
        assertEquals(true, GlossaryRepository.hasGender("女，記者"))
        assertEquals(true, GlossaryRepository.hasGender(" 男 "))
        assertEquals(false, GlossaryRepository.hasGender("男主角的前輩"))
        assertEquals(false, GlossaryRepository.hasGender(""))
    }
}
