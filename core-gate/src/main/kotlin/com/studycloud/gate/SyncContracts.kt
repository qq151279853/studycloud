package com.studycloud.gate

import java.security.MessageDigest

/**
 * 与服务端同步协议对应的数据结构，放在纯 Kotlin 模块里，
 * 这样协议解析逻辑也能脱离 Android 框架做单元测试。
 */
data class SyncManifest(
    val serverTimeMillis: Long,
    val rules: RuleManifestEntry?,
    val banks: List<BankManifestEntry>,
    val nextSyncAfterSeconds: Int,
    val fingerprint: String,
)

data class RuleManifestEntry(val profileId: String, val version: Int)

data class BankManifestEntry(
    val bankId: String,
    val name: String,
    val version: Int,
    val questionCount: Int,
    val checksum: String,
)

/** 设备本地已缓存的版本。 */
data class LocalSyncState(
    val ruleVersion: Int?,
    val bankVersions: Map<String, Int>,
)

/** 对比清单与本地状态，得出要做什么。 */
data class SyncPlan(
    val refreshRules: Boolean,
    val banksToFetch: List<BankFetch>,
    val bankIdsToDrop: List<String>,
) {
    val isUpToDate: Boolean get() = !refreshRules && banksToFetch.isEmpty() && bankIdsToDrop.isEmpty()
}

data class BankFetch(val bankId: String, val sinceVersion: Int, val targetVersion: Int) {
    val isFullSync: Boolean get() = sinceVersion == 0
}

object SyncPlanner {
    /**
     * 本地版本高于服务端（回滚、改库）时退回全量，避免本地停留在不存在的版本上。
     */
    fun plan(manifest: SyncManifest, local: LocalSyncState): SyncPlan {
        val refreshRules = manifest.rules != null && manifest.rules.version != local.ruleVersion

        val fetches = manifest.banks.mapNotNull { bank ->
            val localVersion = local.bankVersions[bank.bankId]

            when {
                localVersion == null -> BankFetch(bank.bankId, 0, bank.version)
                localVersion > bank.version -> BankFetch(bank.bankId, 0, bank.version)
                localVersion < bank.version -> BankFetch(bank.bankId, localVersion, bank.version)
                else -> null
            }
        }

        val serverBankIds = manifest.banks.map { it.bankId }.toSet()
        val drops = local.bankVersions.keys.filterNot { it in serverBankIds }

        return SyncPlan(refreshRules, fetches, drops)
    }

    /**
     * 整批落库后校验内容校验和；不一致说明增量拉取丢了东西，退回全量。
     * 计算方式必须与服务端 `Checksum.ForQuestions` 一致。
     */
    fun needsFullResync(expectedChecksum: String, actualChecksum: String): Boolean =
        expectedChecksum.isNotEmpty() && !expectedChecksum.equals(actualChecksum, ignoreCase = true)
}

/**
 * 题库内容校验和，必须与服务端 `Checksum.ForQuestions` 逐字节一致：
 * 题目按 id 排序，每题拼「无横线 id ␟ 指纹 ␞」，整串 UTF-8 后取 SHA-256 小写十六进制。
 * 指纹三层分隔符：字段间 ␟(0x1f)，内容各项间 ␞(0x1e)，列表元素间 ␝(0x1d)。
 */
object BankChecksum {
    private const val FIELD = ""
    private const val CONTENT = ""
    private const val LIST = ""

    fun forQuestions(questions: List<Question>): String {
        val text = buildString {
            for (question in questions.sortedBy { it.id.lowercase() }) {
                append(question.id.replace("-", "").lowercase())
                append(FIELD)
                append(fingerprint(question))
                append(CONTENT)
            }
        }

        return MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun fingerprint(question: Question): String {
        // 服务端枚举名是首字母大写的单词（Text / Single …）
        val typeName = question.type.name.lowercase().replaceFirstChar { it.uppercase() }

        val content = listOf(
            question.options.joinToString(LIST),
            question.answerIndex?.toString().orEmpty(),
            question.answerIndices.joinToString(LIST),
            question.answers.joinToString(LIST),
            question.modelAnswer.orEmpty(),
            question.rubric.orEmpty(),
            question.passScore?.toString().orEmpty(),
        ).joinToString(CONTENT)

        return listOf(
            typeName,
            question.stem,
            question.difficulty.toString(),
            question.tip.orEmpty(),
            content,
        ).joinToString(FIELD)
    }
}
