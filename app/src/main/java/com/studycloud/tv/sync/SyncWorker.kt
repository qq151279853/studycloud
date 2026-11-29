package com.studycloud.tv.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkInfo
import androidx.lifecycle.LiveData
import androidx.work.WorkerParameters
import com.studycloud.gate.BankManifestEntry
import com.studycloud.gate.LocalSyncState
import com.studycloud.gate.RuleManifestEntry
import com.studycloud.gate.SyncManifest
import com.studycloud.gate.SyncPlanner
import com.studycloud.tv.data.ApiClient
import com.studycloud.tv.data.ApiException
import com.studycloud.tv.data.LocalStore
import com.studycloud.tv.StudyCloudApp
import com.studycloud.tv.data.PendingEvent
import com.studycloud.tv.gate.Keepalive
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 周期同步：清单对比 → 增量拉题 → 上报事件 → 拉取批改结果。
 *
 * 题库写入必须是**事务性替换**：整批拉完、校验和通过后，在一个事务里替换该题库的题目。
 * 中途失败保留旧数据，孩子不会突然无题可答。
 */
class SyncWorker(
    context: Context,
    params: WorkerParameters,
    private val api: ApiClient,
    private val store: LocalStore,
    private val onRulesChanged: () -> Unit = {},
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = try {
        // 周期任务每 15 分钟醒一次，顺手当作管控服务的兜底看门狗
        Keepalive.ensureRunning(applicationContext, "周期同步")
        withContext(Dispatchers.IO) { runSync() }
        Result.success()
    } catch (error: IOException) {
        Log.w(TAG, "同步失败，稍后重试", error)
        Result.retry()
    } catch (error: ApiException) {
        Log.w(TAG, "同步被服务端拒绝 ${error.status} ${error.code}: ${error.message}")
        // 4xx 重试没有意义；登录态问题由 ApiClient 的回调处理
        if (error.status in 400..499) Result.failure() else Result.retry()
    }

    private fun runSync() {
        val manifest = parseManifest(api.getManifest())
        val local = LocalSyncState(store.ruleVersion(), store.bankVersions())
        val plan = SyncPlanner.plan(manifest, local)
        Log.i(TAG, "清单 ${manifest.banks.size} 个题库，本地 ${local.bankVersions.size} 个；拉取 ${plan.banksToFetch}，丢弃 ${plan.bankIdsToDrop}，规则刷新=${plan.refreshRules}")

        if (plan.refreshRules) {
            val rules = api.getRules()
            store.saveRules(rules.getInt("version"), rules.getJSONObject("payload").toString())
            // 已开始的一组任务用旧规则，下一组生效
            onRulesChanged()
        }

        for (fetch in plan.banksToFetch) {
            syncBank(fetch.bankId, fetch.sinceVersion, fetch.targetVersion)
        }

        store.removeBanks(plan.bankIdsToDrop)

        uploadPendingEvents()

        val app = applicationContext as StudyCloudApp
        app.applyHeartbeat(api.heartbeat(app.heartbeatPayload()))
    }

    private fun syncBank(bankId: String, sinceVersion: Int, targetVersion: Int) {
        val collected = mutableListOf<JSONObject>()
        val removed = mutableListOf<String>()
        var offset = 0
        var checksum = ""

        while (true) {
            val page = api.getQuestions(bankId, sinceVersion, offset, PAGE_SIZE)
            checksum = page.optString("checksum")

            val questions = page.getJSONArray("questions")
            for (index in 0 until questions.length()) {
                collected += questions.getJSONObject(index)
            }

            val tombstones = page.getJSONArray("removedQuestionIds")
            for (index in 0 until tombstones.length()) {
                removed += tombstones.getString(index)
            }

            if (page.isNull("nextOffset")) break
            offset = page.getInt("nextOffset")
        }

        store.applyBankDelta(
            bankId = bankId,
            version = targetVersion,
            fullSync = sinceVersion == 0,
            upserts = collected,
            removedIds = removed,
        )

        Log.i(TAG, "题库 $bankId v$targetVersion 落库 ${collected.size} 题，服务端校验和 $checksum，本地 ${store.checksumOf(bankId)}")

        if (SyncPlanner.needsFullResync(checksum, store.checksumOf(bankId))) {
            // 增量拉取丢了东西，退回全量；只在这里重试一次，避免死循环。
            if (sinceVersion != 0) {
                syncBank(bankId, 0, targetVersion)
            } else {
                store.markBankCorrupt(bankId)
            }
        }
    }

    /**
     * 本地队列里混着两类东西：学习事件走 `/events/batch`，主观题作答走 `/sync/reviews`。
     * 服务端判定格式不对（4xx）的条目直接标记已处理并记日志——重试不会让它变对，
     * 留在队列里只会把后面的事件和心跳一起堵死。
     */
    private fun uploadPendingEvents() {
        while (true) {
            val batch = store.takePendingEvents(EVENT_BATCH_SIZE)
            if (batch.isEmpty()) return

            val (reviews, events) = batch.partition { it.payload.optString("kind") == "review" }

            for (review in reviews) {
                submitReview(review)
            }

            if (events.isEmpty()) continue

            val payload = JSONObject().put(
                "events",
                JSONArray(events.map { it.payload.put("occurredAt", isoTime(it.occurredAtMillis)) }),
            )

            try {
                api.uploadEvents(payload)
            } catch (error: ApiException) {
                if (error.status != 400 && error.status != 422) throw error
                Log.w(TAG, "服务端拒绝了 ${events.size} 条学习事件，已丢弃：${error.message}")
            }

            store.markEventsUploaded(events.map { it.clientEventId })
        }
    }

    private fun submitReview(item: PendingEvent) {
        val body = JSONObject()
            .put("clientAnswerId", item.payload.getString("clientAnswerId"))
            .put("questionId", item.payload.getString("questionId"))
            .put("answerText", item.payload.opt("answerText") ?: JSONObject.NULL)

        try {
            api.submitReview(body)
        } catch (error: ApiException) {
            if (error.status != 400 && error.status != 422) throw error
            Log.w(TAG, "服务端拒绝了主观题作答 ${item.clientEventId}，已丢弃：${error.message}")
        }

        store.markEventsUploaded(listOf(item.clientEventId))
    }

    private fun isoTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))

    private fun parseManifest(json: JSONObject): SyncManifest {
        val rules = json.optJSONObject("rules")?.let {
            RuleManifestEntry(it.getString("profileId"), it.getInt("version"))
        }

        val banks = json.getJSONArray("banks").let { array ->
            (0 until array.length()).map { index ->
                val bank = array.getJSONObject(index)
                BankManifestEntry(
                    bankId = bank.getString("bankId"),
                    name = bank.getString("name"),
                    version = bank.getInt("version"),
                    questionCount = bank.getInt("questionCount"),
                    checksum = bank.getString("checksum"),
                )
            }
        }

        return SyncManifest(
            serverTimeMillis = System.currentTimeMillis(),
            rules = rules,
            banks = banks,
            nextSyncAfterSeconds = json.optInt("nextSyncAfterSeconds", 900),
            fingerprint = json.optString("fingerprint"),
        )
    }

    companion object {
        private const val TAG = "SyncWorker"
        private const val PAGE_SIZE = 200
        private const val EVENT_BATCH_SIZE = 200
        private const val UNIQUE_NAME = "studycloud-sync"
        private const val SYNC_NOW_NAME = "studycloud-sync-now"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        /** 退出登录时取消周期与一次性同步，避免没有登录态还去敲服务器。 */
        fun cancel(context: Context) {
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork(UNIQUE_NAME)
            manager.cancelUniqueWork(SYNC_NOW_NAME)
        }

        /**
         * 立即同步一次：登录后与家长刚分配完题库时用，不等 15 分钟的周期任务。
         * 返回 WorkInfo 供页面观察结束状态；重复触发会替换掉还没跑的那次。
         */
        fun syncNow(context: Context): LiveData<WorkInfo?> {
            // 不用 setExpedited：Android 12 以下加急任务要以前台服务跑，CoroutineWorker 没实现
            // getForegroundInfo 会直接崩（创维 Android 10 电视上实测）。普通一次性任务在前台时也是立刻执行。
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()

            val manager = WorkManager.getInstance(context)
            manager.enqueueUniqueWork(SYNC_NOW_NAME, ExistingWorkPolicy.REPLACE, request)

            return manager.getWorkInfoByIdLiveData(request.id)
        }
    }
}
