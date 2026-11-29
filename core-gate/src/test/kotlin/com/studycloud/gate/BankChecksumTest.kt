package com.studycloud.gate

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 期望值由服务端 `Checksum.ForQuestions` 实际算出（见 studycloud-admin-api），
 * 任何一边改了指纹格式这里都会红。
 */
class BankChecksumTest {

    private val text = Question(
        id = "01a1cfcd-c3d9-719c-bb3e-27d6d4ef4f54",
        bankId = "bank",
        type = QuestionType.TEXT,
        stem = "1+1=",
        answers = listOf("2"),
        difficulty = 3,
    )

    private val single = Question(
        id = "0193a000-0000-7000-8000-000000000001",
        bankId = "bank",
        type = QuestionType.SINGLE,
        stem = "单选题",
        options = listOf("甲", "乙", "丙"),
        answerIndex = 1,
        difficulty = 2,
        tip = "提示",
    )

    private val multiple = Question(
        id = "0193a000-0000-7000-8000-000000000002",
        bankId = "bank",
        type = QuestionType.MULTIPLE,
        stem = "多选",
        options = listOf("a", "b", "c"),
        answerIndices = listOf(0, 2),
        difficulty = 4,
        tip = "",
    )

    private val boolean = Question(
        id = "0193a000-0000-7000-8000-000000000003",
        bankId = "bank",
        type = QuestionType.BOOLEAN,
        stem = "对错",
        answerIndex = 0,
        difficulty = 1,
    )

    private val subjective = Question(
        id = "0193a000-0000-7000-8000-000000000004",
        bankId = "bank",
        type = QuestionType.SUBJECTIVE,
        stem = "作文",
        modelAnswer = "范文",
        rubric = "评分标准",
        passScore = 60,
        difficulty = 5,
    )

    @Test
    fun `single text question matches server checksum`() {
        assertEquals(
            "eec57949ddff4b0c809dde2bf28ca26248fc225485a1503814e42adbd1223256",
            BankChecksum.forQuestions(listOf(text)),
        )
    }

    @Test
    fun `all question types match server checksum regardless of input order`() {
        val expected = "1e55a44d7a6a9fe205bab761e485d8ab91c721fad802e18e97bb98c804359368"

        assertEquals(expected, BankChecksum.forQuestions(listOf(text, single, multiple, boolean, subjective)))
        assertEquals(expected, BankChecksum.forQuestions(listOf(subjective, boolean, multiple, single, text)))
    }

    @Test
    fun `fingerprint uses server enum casing and empty strings for nulls`() {
        assertEquals(
            "Text1+1=32",
            BankChecksum.fingerprint(text),
        )
    }
}
