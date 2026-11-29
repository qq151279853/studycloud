package com.studycloud.tv.gate

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import com.studycloud.tv.StudyCloudApp

/**
 * 管控服务的保活。电视厂商的待机清理、一键加速会把服务连进程一起干掉，而遥控器关机只是待机不是重启，
 * `BOOT_COMPLETED` 不会再来一次，所以光靠开机自启不够。这里补三条拉起路径：
 *
 * - 闹钟看门狗：每隔 [WATCHDOG_INTERVAL_MILLIS] 醒一次，服务不在就重新启动。闹钟不随进程死亡消失；
 *   用非精确闹钟，不需要 `SCHEDULE_EXACT_ALARM`，电视上延迟也就一两分钟；
 * - 亮屏广播：待机唤醒那一刻立即自检，不等闹钟；
 * - 调用方在任何「用户打开了 App」「后台任务跑起来了」的时机调 [ensureRunning]。
 *
 * 被 force-stop 的应用闹钟和广播都收不到，这种情况只能等用户再点一次图标，那一刻也会走到 [ensureRunning]。
 */
object Keepalive {

    private const val TAG = "Keepalive"
    private const val WATCHDOG_INTERVAL_MILLIS = 2L * 60 * 1000
    private const val WATCHDOG_REQUEST_CODE = 2001

    /** 没登录过的设备什么都不做；已登录且服务不在运行就拉起，并保证看门狗在排队。 */
    fun ensureRunning(context: Context, reason: String) {
        val app = context.applicationContext as StudyCloudApp
        if (!app.credentials.hasSession) return

        scheduleWatchdog(context)

        if (GateService.running) return

        Log.i(TAG, "管控服务不在运行，重新拉起：$reason")
        // Android 12 起后台启动前台服务受限；本应用申请了悬浮窗权限时在豁免范围内，没申请时这里会抛异常，
        // 只能等用户打开 App 时再起
        runCatching { GateService.start(context) }
            .onFailure { Log.w(TAG, "拉起管控服务失败：${it.message}") }
    }

    fun scheduleWatchdog(context: Context) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MILLIS,
            watchdogIntent(context),
        )
    }

    fun cancelWatchdog(context: Context) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.cancel(watchdogIntent(context))
    }

    /** 亮屏广播只能动态注册；挂在 Application 上，进程活着就一直收。 */
    fun registerScreenOn(context: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                ensureRunning(context, "亮屏")
            }
        }
        context.applicationContext.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON))
    }

    private fun watchdogIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            WATCHDOG_REQUEST_CODE,
            Intent(context, WatchdogReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}

/** 看门狗闹钟的接收端：自检一次，再把下一次闹钟排上。 */
class WatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Keepalive.ensureRunning(context, "看门狗闹钟")
    }
}
