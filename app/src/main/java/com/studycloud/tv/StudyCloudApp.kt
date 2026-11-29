package com.studycloud.tv

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Context
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import android.os.SystemClock
import android.util.Log
import com.studycloud.gate.ExtraPool
import com.studycloud.gate.GateEngine
import com.studycloud.gate.MonotonicClock
import com.studycloud.gate.RuleSnapshot
import com.studycloud.tv.data.ApiClient
import com.studycloud.tv.data.CredentialStore
import com.studycloud.tv.data.LocalStore
import com.studycloud.tv.data.RuleMapper
import com.studycloud.tv.gate.Keepalive
import com.studycloud.tv.sync.SyncWorker
import org.json.JSONObject

class StudyCloudApp : Application(), Configuration.Provider {

    val appVersion: String get() = BuildConfig.VERSION_NAME

    /**
     * 当前在前台的本应用页面，没有则为 null。GateService 据此决定要不要把答题页拉起来：
     * 答题页不在前台才拉；家长正在登录页 / 首页 / 引导页上时不拉，否则这些页面永远做不完。
     */
    @Volatile
    var foregroundActivity: Class<out Activity>? = null
        private set

    override fun onCreate() {
        super.onCreate()

        // 用 created/started 而不是 resumed：冷启动时页面创建可能要一两秒，
        // 这期间服务的 tick 已经在跑，只看 resumed 会把答题页抢先压到登录页上。
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                foregroundActivity = activity.javaClass
            }

            override fun onActivityStarted(activity: Activity) {
                foregroundActivity = activity.javaClass
            }

            override fun onActivityStopped(activity: Activity) {
                if (foregroundActivity == activity.javaClass) foregroundActivity = null
            }

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })

        // 待机唤醒那一刻自检管控服务；厂商的待机清理常把服务杀掉而系统并不重启
        Keepalive.registerScreenOn(this)
    }

    val credentials: CredentialStore by lazy { CredentialStore(this) }

    val store: LocalStore by lazy { LocalStore(this, appVersion) }

    /**
     * 账本与弹题状态机。时长累计用单调时钟——孩子改系统时间不影响计时。
     */
    val gate: GateEngine by lazy {
        GateEngine(
            store = store,
            clock = MonotonicClock { SystemClock.elapsedRealtime() },
            rules = RuleMapper.parse(store.rulePayload()) ?: RuleSnapshot(),
        ).apply { controlSuspended = store.deviceState(STATE_CONTROL_SUSPENDED) == "1" }
    }

    /** 同步拉到新规则后调用，下一组任务生效。 */
    fun reloadRules() {
        RuleMapper.parse(store.rulePayload())?.let(gate::updateRules)
    }

    /** 上次已执行的「清空加练池」指令版本，随心跳报给服务端，服务端的版本更大就再清一次。 */
    fun extraPoolClearVersion(): Int = store.deviceState(STATE_EXTRA_POOL_CLEAR_VERSION)?.toIntOrNull() ?: 0

    /** 心跳请求体里设备自己的状态：规则版本、题库版本、加练池大小、已执行的清池版本。 */
    fun heartbeatPayload(): JSONObject = JSONObject()
        .put("ruleVersion", store.ruleVersion())
        .put("appVersion", appVersion)
        .put("bankVersions", JSONObject(store.bankVersions() as Map<*, *>))
        .put("extraDueCount", gate.extraPool().dueCount)
        .put("extraPoolClearVersion", extraPoolClearVersion())

    /**
     * 执行心跳带回的家长指令：解除 / 恢复管控，清空加练池。
     * 旧版服务端没有这两个字段时按「不解除、不清池」处理。
     */
    fun applyHeartbeat(response: JSONObject) {
        val suspended = response.optBoolean("controlSuspended", false)
        if (suspended != gate.controlSuspended) {
            gate.controlSuspended = suspended
            store.saveDeviceState(STATE_CONTROL_SUSPENDED, if (suspended) "1" else "0")
            Log.i(TAG, if (suspended) "家长解除了管控" else "家长恢复了管控")
            if (suspended) mainHandler.post { onControlSuspended?.invoke() }
        }

        val clearVersion = response.optInt("extraPoolClearVersion", 0)
        if (clearVersion > extraPoolClearVersion()) {
            val before = gate.extraPool().dueCount
            store.saveExtraPool(ExtraPool())
            store.saveDeviceState(STATE_EXTRA_POOL_CLEAR_VERSION, clearVersion.toString())
            Log.i(TAG, "家长清空了加练池：原有 $before 道")
            mainHandler.post { onExtraPoolCleared?.invoke() }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 答题页正在屏幕上时登记：加练池被家长清空后要立刻换题或结算，不能停在已失效的加练题上。 */
    @Volatile
    var onExtraPoolCleared: (() -> Unit)? = null

    /** 家长解除管控时答题页要退出，孩子直接看电视。 */
    @Volatile
    var onControlSuspended: (() -> Unit)? = null

    val api: ApiClient by lazy {
        ApiClient(
            baseUrl = BuildConfig.API_BASE_URL,
            credentials = credentials,
            onSessionLost = {
                // 登录态失效不清本地题库与规则：孩子仍可离线答题，家长重新登录即可恢复同步。
            },
        )
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(SyncWorkerFactory(api, store, ::reloadRules))
            .build()

    private companion object {
        const val TAG = "StudyCloudApp"
        const val STATE_CONTROL_SUSPENDED = "controlSuspended"
        const val STATE_EXTRA_POOL_CLEAR_VERSION = "extraPoolClearVersion"
    }
}

/** SyncWorker 需要注入 ApiClient 与 LocalStore，WorkManager 默认工厂做不到。 */
private class SyncWorkerFactory(
    private val api: ApiClient,
    private val store: LocalStore,
    private val onRulesChanged: () -> Unit,
) : WorkerFactory() {

    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? = when (workerClassName) {
        SyncWorker::class.java.name -> SyncWorker(appContext, workerParameters, api, store, onRulesChanged)
        else -> null
    }
}
