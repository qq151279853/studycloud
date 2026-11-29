package com.studycloud.tv.setup

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.studycloud.tv.R
import com.studycloud.tv.databinding.ActivitySetupBinding
import com.studycloud.tv.databinding.ItemPermissionBinding

/**
 * 登录后的权限引导页。家长在这里把四项管控授权逐个打开；每项都可以跳过，
 * 但未开启的会在页面上标红并说明降级后果。
 *
 * 引导页可见、或它自己刚把家长带去系统设置页时 [inProgress] 为 true，
 * GateService 据此暂停「禁止打开系统设置」的拦截，否则家长刚跳过去就会被弹回来。
 * 按 Home 离开引导页不算：那是孩子在逃，拦截必须恢复。
 */
class SetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupBinding
    private val rows = mutableMapOf<GatePermission, ItemPermissionBinding>()
    private var launchedSystemPage = false

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val inflater = LayoutInflater.from(this)

        for (permission in GatePermission.entries) {
            // Android 13 以下通知无需申请，不显示这一行
            if (permission == GatePermission.NOTIFICATIONS && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                continue
            }

            val row = ItemPermissionBinding.inflate(inflater, binding.list, true)
            row.title.setText(permission.titleRes)
            row.reason.setText(permission.reasonRes)
            row.action.setOnClickListener { open(permission) }
            rows[permission] = row
        }

        binding.done.setOnClickListener { finish() }
    }

    override fun onStart() {
        super.onStart()
        inProgress = true
    }

    override fun onResume() {
        super.onResume()
        launchedSystemPage = false
        refresh()
    }

    override fun onStop() {
        // 自己跳去系统设置页的，保持豁免等家长回来；其他方式离开（Home、切应用）立即恢复拦截
        inProgress = launchedSystemPage
        super.onStop()
    }

    override fun onDestroy() {
        inProgress = false
        super.onDestroy()
    }

    private fun open(permission: GatePermission) {
        if (permission == GatePermission.NOTIFICATIONS) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            return
        }

        val intent = Permissions.settingsIntent(this, permission) ?: return

        // 个别电视固件没有对应的设置页，启动会抛异常；提示用户而不是崩溃
        launchedSystemPage = true
        runCatching { startActivity(intent) }
            .onFailure {
                launchedSystemPage = false
                rows[permission]?.status?.setText(R.string.setup_unavailable)
            }
    }

    private fun refresh() {
        var missing = 0

        for ((permission, row) in rows) {
            val granted = Permissions.isGranted(this, permission)

            row.status.setText(if (granted) R.string.setup_granted else R.string.setup_missing)
            row.status.isEnabled = granted
            row.action.visibility = if (granted) View.INVISIBLE else View.VISIBLE

            if (!granted) missing++
        }

        binding.warning.visibility = if (missing > 0) View.VISIBLE else View.GONE
        binding.done.setText(if (missing > 0) R.string.setup_skip else R.string.setup_done)

        rows.values.firstOrNull { it.action.visibility == View.VISIBLE }?.action?.requestFocus()
            ?: binding.done.requestFocus()
    }

    companion object {
        @Volatile
        var inProgress: Boolean = false
            private set
    }
}
