package com.studycloud.tv.gate

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.studycloud.tv.StudyCloudApp
import com.studycloud.tv.sync.SyncWorker

/**
 * 开机后恢复管控，否则孩子重启一次电视就绕过去了。没登录过的设备什么都不做。
 * 遥控器关机只是待机不会重启，待机唤醒的恢复走 [Keepalive]。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val app = context.applicationContext as StudyCloudApp
        if (!app.credentials.hasSession) return

        Keepalive.ensureRunning(context, "开机")
        SyncWorker.schedule(context)
    }
}
