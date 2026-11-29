package com.studycloud.tv.gate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.studycloud.gate.ForegroundContext
import com.studycloud.gate.GateState
import com.studycloud.gate.LocalMoment
import com.studycloud.tv.R
import com.studycloud.tv.StudyCloudApp
import com.studycloud.tv.setup.Permissions
import com.studycloud.tv.setup.SetupActivity
import com.studycloud.tv.ui.BlockedActivity
import com.studycloud.tv.sync.SyncWorker
import com.studycloud.tv.ui.QuizActivity
import java.util.Calendar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 管控前台服务：每秒驱动一次 [com.studycloud.gate.GateEngine]，
 * 余额耗尽时拉起答题页并暂停播放。
 *
 * 必须是前台服务 + 常驻通知，否则会被系统回收，管控就断了。
 */
class GateService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val app: StudyCloudApp get() = application as StudyCloudApp

    private lateinit var media: MediaController
    private var lastState: GateState = GateState.IDLE
    private var lastLaunchElapsed: Long = 0L
    private var lastBlockedLogElapsed: Long = 0L

    /** 时长用完那一刻孩子正在看的应用；答完题后要把它拉回前台 */
    private var interruptedPackage: String? = null
    private var returnAttempts = 0
    private lateinit var blockedPackages: Set<String>

    override fun onCreate() {
        super.onCreate()

        media = MediaController(this)
        blockedPackages = resolveBlockedPackages()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        running = true
        Log.i(TAG, "管控服务启动")
        Keepalive.scheduleWatchdog(this)

        scope.launch {
            while (isActive) {
                // 某台固件的 UsageStats 或账本落盘抛一次异常不能把整个进程带崩：
                // 连续崩几次系统就不再用粘性机制重启服务，管控就彻底断了
                runCatching { tick() }.onFailure { Log.e(TAG, "tick 异常，跳过本次", it) }
                delay(TICK_INTERVAL_MILLIS)
            }
        }

        // 心跳：每分钟把本地题库 / 规则版本报给服务端，服务端说有更新就立刻同步，
        // 家长在后台改完题库或规则一分钟内就能到电视；15 分钟的周期同步只作兜底。
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MILLIS)
                if (!app.credentials.hasSession) continue

                val response = runCatching { app.api.heartbeat(app.heartbeatPayload()) }
                    .onFailure { Log.w(TAG, "心跳失败：${it.message}") }.getOrNull() ?: continue

                app.applyHeartbeat(response)

                if (response.optBoolean("resyncRequired")) {
                    Log.i(TAG, "心跳提示题库或规则有更新，立即同步")
                    SyncWorker.syncNow(applicationContext)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        Log.i(TAG, "管控服务销毁")
        scope.cancel()
        media.restore()
        super.onDestroy()
    }

    /** 最近任务里被划掉：部分固件会顺手把进程杀了，确认看门狗在排队，便于事后恢复。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "任务被移除")
        Keepalive.scheduleWatchdog(this)
        super.onTaskRemoved(rootIntent)
    }

    private fun tick() {
        val moment = currentMoment()
        val context = readForeground()

        app.gate.onTick(context)

        val state = app.gate.evaluate(moment, context)

        if (state != lastState) {
            Log.i(
                TAG,
                "状态 $lastState -> $state 前台=${context.foregroundPackage} 消耗=${context.isConsuming} " +
                    "本应用页面=${app.foregroundActivity?.simpleName} 余额=${app.gate.ledger().balanceSeconds}s",
            )
            onStateChanged(state, context)
            lastState = state
        }

        enforce(state, moment, context)

        // 答完题、时长到账、答题页也退到后台之后：先把刚才被打断的应用拉回前台（相当于再按一次 Home
        // 回到刚才的内容），它回到前台后再补一个播放键。不能在状态变回 WATCHING 的那一刻就做：
        // 那时结算页还在前台倒计时，视频会在底下先响。
        val freeToWatch = state == GateState.IDLE || state == GateState.WATCHING
        if (freeToWatch && app.foregroundActivity == null && context.screenOn) {
            val target = interruptedPackage

            if (target != null && context.foregroundPackage != target && returnAttempts < MAX_RETURN_ATTEMPTS) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastLaunchElapsed >= RELAUNCH_INTERVAL_MILLIS) {
                    lastLaunchElapsed = now
                    returnAttempts++
                    val launch = packageManager.getLeanbackLaunchIntentForPackage(target)
                        ?: packageManager.getLaunchIntentForPackage(target)
                    runCatching {
                        startActivity(
                            launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                                ?: return@runCatching,
                        )
                    }
                }
            } else {
                interruptedPackage = null
                returnAttempts = 0
                media.resumeIfPausedByUs()
            }
        }

        drainEvents()
    }

    /**
     * 每秒检查一次孩子有没有逃离：
     * - 该答题时答题页不在前台（按了 Home、切到别的应用）→ 重新拉起；
     * - 管控时段内打开了系统设置或卸载界面 → 用拦截页盖住。
     * 拉起有 2 秒节流，避免和系统的启动动画打架。家长正在权限引导页时不拦设置。
     */
    private fun enforce(state: GateState, moment: LocalMoment, context: ForegroundContext) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLaunchElapsed < RELAUNCH_INTERVAL_MILLIS) return

        // 本应用的其他页面（登录、首页、引导、拦截）在前台时不拉答题页：
        // 这些页面上孩子看不了电视，不构成绕过；强拉只会让家长什么都做不完。
        val front = app.foregroundActivity
        val quizVisible = front == QuizActivity::class.java
        val ownPageInFront = SetupActivity.inProgress || (front != null && !quizVisible)
        // 余额耗尽要答题，或余额为零时一组题做到一半逃出去了（Home / 切应用），都得把答题页拉回来；
        // 还有剩余时长的答题是孩子主动来的，中途离开不算逃
        val escapedMidRound = QuizActivity.inProgress && context.screenOn && app.gate.ledger().balanceSeconds <= 0
        val mustAnswer =
            (state == GateState.PROMPT || state == GateState.LOCKED || escapedMidRound) &&
                !ownPageInFront && !app.gate.controlSuspended

        if (mustAnswer && !quizVisible) {
            lastLaunchElapsed = now
            Log.i(TAG, "拉起答题页：状态=$state 前台=${context.foregroundPackage} 答题中=${QuizActivity.inProgress}")
            launchQuiz()
            return
        }

        if ((state == GateState.PROMPT || state == GateState.LOCKED) && ownPageInFront && !quizVisible) {
            // 每 10 秒记一次，便于排查「该答题了却没拉起」
            if (now - lastBlockedLogElapsed >= BLOCKED_LOG_INTERVAL_MILLIS) {
                lastBlockedLogElapsed = now
                Log.i(TAG, "该答题但本应用页面在前台，不拉起：页面=${front?.simpleName} 引导页=${SetupActivity.inProgress}")
            }
        }

        val rules = app.gate.rules
        val blockSettings = rules.blockSettingsDuringControl && rules.isControlledAt(moment) &&
            !SetupActivity.inProgress && !app.gate.controlSuspended

        // 系统兜底桌面 FallbackHome 也在安装器包里，它算桌面不算卸载界面，不能拦
        if (blockSettings && context.foregroundPackage in blockedPackages && !context.isLauncher && front != BlockedActivity::class.java) {
            lastLaunchElapsed = now
            runCatching {
                startActivity(
                    Intent(this, BlockedActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                )
            }
        }
    }

    private fun onStateChanged(state: GateState, context: ForegroundContext) {
        when (state) {
            // 时长用完：记住孩子正在看的应用，先回桌面——和按遥控器 Home 一样，这台电视上的播放器
            // 被挤到桌面后面就会暂停；再发媒体暂停键和静音兜底。答题页由 enforce() 过 2 秒再拉起
            // （lastLaunchElapsed 节流），给桌面一点时间，也避免把登录页、首页盖掉。
            GateState.PROMPT, GateState.LOCKED -> {
                if (context.isConsuming) {
                    interruptedPackage = context.foregroundPackage
                    returnAttempts = 0
                    TvHome.intent(this)?.let { home ->
                        lastLaunchElapsed = SystemClock.elapsedRealtime()
                        runCatching { startActivity(home) }
                    }
                }
                media.pauseAndMute()
            }

            // 回到自由使用，恢复原来的静音状态
            GateState.IDLE, GateState.WATCHING -> media.restore()

            else -> Unit
        }
    }

    private fun launchQuiz() {
        val intent = Intent(this, QuizActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        // 部分系统限制后台启动 Activity；有悬浮窗权限时才稳妥，
        // 没有时退化为通知点击进入（见 README 的权限矩阵）。
        runCatching { startActivity(intent) }
    }

    /**
     * 要拦的「系统设置」和「安装/卸载界面」每家电视厂商包名都不一样（创维是 com.skyworth.setting），
     * 所以启动时按系统实际处理这两个 Intent 的包名来定，再并上几个已知的兜底。
     */
    private fun resolveBlockedPackages(): Set<String> {
        val resolved = listOf(
            Intent(Settings.ACTION_SETTINGS),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///x.apk"), "application/vnd.android.package-archive"),
            Intent(Intent.ACTION_DELETE, Uri.parse("package:com.example.app")),
        ).mapNotNull { intent ->
            runCatching { packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName }.getOrNull()
        }

        return (BLOCKED_PACKAGES + resolved).filter { it != packageName && it != "android" }.toSet()
    }

    private fun readForeground(): ForegroundContext {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenOn = power.isInteractive

        // 没有使用情况访问权限、或者有权限但系统实际不给数据时，按清单约定降级为「只要亮屏就计时」：
        // 除了自己的页面在前台，其余一律视为在看视频。
        val front = if (Permissions.hasUsageAccess(this)) currentForeground() else null

        if (front == null) {
            val ownVisible = app.foregroundActivity != null || SetupActivity.inProgress

            return ForegroundContext(
                screenOn = screenOn,
                foregroundPackage = if (ownVisible) this.packageName else UNKNOWN_PACKAGE,
                isOwnApp = ownVisible,
                isLauncher = false,
                isSystemUi = false,
            )
        }

        val (packageName, className) = front

        return ForegroundContext(
            screenOn = screenOn,
            foregroundPackage = packageName,
            isOwnApp = packageName == this.packageName,
            isLauncher = packageName.contains("launcher", ignoreCase = true) ||
                TvHome.isKnownHome(packageName) ||
                TvHome.isFallbackHome(packageName, className),
            // 屏保 / 互动屏保期间没人在看，不扣时长
            isSystemUi = packageName == "com.android.systemui" ||
                packageName.contains("screensaver", ignoreCase = true) ||
                packageName.contains("dream", ignoreCase = true),
        )
    }

    /**
     * 识别前台应用（包名 + Activity 类名）。优先用最近一小时的「进入前台」事件，最后一条就是现在的前台；
     * 一小时内没有切换记录再退回按最近使用时间估计。查不到返回 null，调用方降级成「只在亮屏时计时」。
     */
    @Suppress("DEPRECATION")
    private fun currentForeground(): Pair<String, String?>? {
        val usage = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()

        var packageName: String? = null
        var className: String? = null
        runCatching { usage.queryEvents(now - EVENT_LOOKBACK_MILLIS, now) }.getOrNull()?.let { events ->
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    packageName = event.packageName
                    className = event.className
                }
            }
        }

        packageName?.let { return it to className }

        val stats = runCatching {
            usage.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - LOOKBACK_MILLIS, now)
        }.getOrNull()

        return stats?.maxByOrNull { it.lastTimeUsed }?.packageName?.let { it to null }
    }

    private fun currentMoment(): LocalMoment {
        val calendar = Calendar.getInstance()

        // Calendar 的周日是 1，这里统一成周一 = 0
        val dayOfWeek = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7
        val slot = calendar.get(Calendar.HOUR_OF_DAY) * 2 + if (calendar.get(Calendar.MINUTE) >= 30) 1 else 0

        val day = "%04d-%02d-%02d".format(
            calendar.get(Calendar.YEAR),
            calendar.get(Calendar.MONTH) + 1,
            calendar.get(Calendar.DAY_OF_MONTH),
        )

        return LocalMoment(day, dayOfWeek, slot, calendar.timeInMillis)
    }

    private fun drainEvents() {
        val events = app.gate.drainEvents()

        if (events.isEmpty()) {
            return
        }

        scope.launch(Dispatchers.IO) {
            for (event in events) {
                app.store.enqueueGateEvent(event)
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.gate_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )

        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val intent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, QuizActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle(getString(R.string.gate_notification_title))
            .setContentText(getString(R.string.gate_notification_text))
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(intent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "studycloud-gate"
        private const val NOTIFICATION_ID = 1001
        private const val TICK_INTERVAL_MILLIS = 1000L
        private const val HEARTBEAT_INTERVAL_MILLIS = 60_000L
        private const val LOOKBACK_MILLIS = 10_000L
        private const val EVENT_LOOKBACK_MILLIS = 60L * 60 * 1000
        private const val RELAUNCH_INTERVAL_MILLIS = 2000L
        private const val MAX_RETURN_ATTEMPTS = 3
        private const val BLOCKED_LOG_INTERVAL_MILLIS = 10_000L
        private const val TAG = "GateService"
        private const val UNKNOWN_PACKAGE = "unknown"

        /** 服务是否在运行。进程被杀会连这个标志一起没，Keepalive 据此判断要不要重新拉起。 */
        @Volatile
        var running: Boolean = false
            private set

        /** 已知的系统设置与卸载界面包名，作为动态解析的兜底 */
        private val BLOCKED_PACKAGES = setOf(
            "com.android.settings",
            "com.android.tv.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.skyworth.setting",
            "com.coocaa.os.softsettings",
        )

        fun stop(context: Context) {
            context.stopService(Intent(context, GateService::class.java))
        }

        fun start(context: Context) {
            val intent = Intent(context, GateService::class.java)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
