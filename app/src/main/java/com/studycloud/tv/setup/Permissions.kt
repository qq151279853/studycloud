package com.studycloud.tv.setup

import android.Manifest
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.studycloud.tv.R
import com.studycloud.tv.gate.AdminReceiver

/**
 * 管控能力依赖的四项系统授权。全部是可选的：拒绝不影响启动，只降低管控强度
 * （降级行为见 docs/合规/权限与第三方SDK清单.md §1.2）。
 */
enum class GatePermission(val titleRes: Int, val reasonRes: Int) {
    OVERLAY(R.string.setup_overlay, R.string.setup_overlay_reason),
    USAGE_ACCESS(R.string.setup_usage, R.string.setup_usage_reason),
    NOTIFICATIONS(R.string.setup_notifications, R.string.setup_notifications_reason),
    DEVICE_ADMIN(R.string.setup_admin, R.string.setup_admin_reason),
}

object Permissions {

    fun adminComponent(context: Context) = ComponentName(context, AdminReceiver::class.java)

    fun isGranted(context: Context, permission: GatePermission): Boolean = when (permission) {
        GatePermission.OVERLAY -> canDrawOverlays(context)
        GatePermission.USAGE_ACCESS -> hasUsageAccess(context)
        GatePermission.NOTIFICATIONS -> notificationsAllowed(context)
        GatePermission.DEVICE_ADMIN -> isDeviceAdmin(context)
    }

    fun missing(context: Context): List<GatePermission> =
        GatePermission.entries.filterNot { isGranted(context, it) }

    fun canDrawOverlays(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    /** 使用情况访问不是运行时权限，要问 AppOps；MODE_DEFAULT 时再回退到普通权限检查。 */
    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager

        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }

        return when (mode) {
            AppOpsManager.MODE_ALLOWED -> true
            // MODE_DEFAULT 时权限检查可能说「已授予」但系统实际拒绝查询（创维电视上就是这样），
            // 所以真查一次：查得到数据才算开了
            AppOpsManager.MODE_DEFAULT ->
                context.checkCallingOrSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) ==
                    PackageManager.PERMISSION_GRANTED && canQueryUsage(context)
            else -> false
        }
    }

    private fun canQueryUsage(context: Context): Boolean {
        val usage = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return false
        val now = System.currentTimeMillis()
        return runCatching { usage.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - USAGE_PROBE_MILLIS, now) }
            .getOrNull()
            .orEmpty()
            .isNotEmpty()
    }

    private const val USAGE_PROBE_MILLIS = 24L * 60 * 60 * 1000

    fun notificationsAllowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun isDeviceAdmin(context: Context): Boolean {
        val policy = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        return policy.isAdminActive(adminComponent(context))
    }

    /** 跳到对应的系统设置页；通知权限走运行时请求，不在这里。 */
    fun settingsIntent(context: Context, permission: GatePermission): Intent? = when (permission) {
        GatePermission.OVERLAY -> Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        )

        GatePermission.USAGE_ACCESS -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)

        GatePermission.DEVICE_ADMIN -> Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent(context))
            putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, context.getString(R.string.admin_explanation))
        }

        GatePermission.NOTIFICATIONS -> null
    }
}
