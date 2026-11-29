package com.studycloud.tv.gate

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import com.studycloud.tv.R

/**
 * 设备管理器。不申请任何策略，只借用「激活后系统拒绝卸载」这一条：
 * 孩子要卸载必须先到设置里停用管理器，而管控期间设置页本身会被拦下。
 */
class AdminReceiver : DeviceAdminReceiver() {

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        context.getString(R.string.admin_disable_warning)
}
