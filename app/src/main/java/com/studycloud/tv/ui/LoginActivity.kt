package com.studycloud.tv.ui

import android.os.Bundle
import android.os.CountDownTimer
import android.view.View
import com.studycloud.tv.BuildConfig
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.studycloud.tv.R
import com.studycloud.tv.StudyCloudApp
import com.studycloud.tv.data.ApiException
import androidx.appcompat.app.AlertDialog
import com.studycloud.tv.databinding.ActivityLoginBinding
import com.studycloud.tv.databinding.DialogAdminQrBinding
import android.content.Intent
import com.studycloud.tv.gate.GateService
import com.studycloud.tv.gate.Keepalive
import com.studycloud.tv.sync.SyncWorker
import com.studycloud.tv.update.AppUpdater
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设备登录页。电视端要点见《开发文档》7.5。
 *
 * 密码框永远为空——本地只回填用户名，绝不保存密码。
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private var lockoutTimer: CountDownTimer? = null
    private var registering = false

    private val app: StudyCloudApp get() = application as StudyCloudApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.username.setText(app.credentials.lastUsername.orEmpty())
        binding.deviceName.setText(android.os.Build.MODEL ?: "电视")
        binding.submit.setOnClickListener { submit() }
        binding.modeToggle.setOnClickListener { setRegistering(!registering) }
        binding.adminButton.setOnClickListener { showAdminQr() }

        // 默认焦点落在用户名输入框
        binding.username.requestFocus()

        // 从答题页「家长登录」进来时直接给表单：家长可能要换一个账号、把设备换到另一个家庭
        if (app.credentials.hasSession && !intent.getBooleanExtra(EXTRA_SHOW_FORM, false)) {
            restoreSession()
        }

        checkForUpdate()
    }

    /** 后台查一次更新；查不到就算了，绝不拖慢登录。强制升级的旧版本在这里就会被拦住。 */
    private fun checkForUpdate() {
        lifecycleScope.launch {
            val update = withContext(Dispatchers.IO) { AppUpdater.check(app.api) } ?: return@launch

            if (!isFinishing && AppUpdater.shouldPrompt(this@LoginActivity, update)) {
                AppUpdater.showDialog(this@LoginActivity, update)
            }
        }
    }

    override fun onDestroy() {
        lockoutTimer?.cancel()
        super.onDestroy()
    }

    /**
     * 冷启动且已记住登录：静默刷新，不打扰用户。
     * 管控服务在联网之前就先拉起：电视开机自启时 Wi-Fi 往往还没连上，刷新失败不能让管控也跟着停。
     */
    private fun restoreSession() {
        Keepalive.ensureRunning(applicationContext, "登录页恢复登录态")
        setBusy(true, getString(com.studycloud.tv.R.string.login_restoring))

        lifecycleScope.launch {
            val restored = try {
                withContext(Dispatchers.IO) { app.api.restoreSession() }
            } catch (_: IOException) {
                // 网络不通不等于登录失效：留在登录页提示，令牌还在，稍后重开即可恢复
                setBusy(false)
                showError("连接不上服务器，请检查网络后重试")
                return@launch
            }

            if (restored) {
                onSignedIn()
            } else {
                // 登录态失效：保留用户名回填，本地题库与规则不清除
                setBusy(false)
                showError("登录状态已过期，请重新登录")
            }
        }
    }

    /** 家长后台地址以二维码弹出：电视上没法打字输网址，扫码最省事；不常驻页面，免得登录页太乱。 */
    private fun showAdminQr() {
        val content = DialogAdminQrBinding.inflate(layoutInflater)
        content.adminUrl.text = BuildConfig.ADMIN_URL
        content.adminQr.setImageBitmap(QrCode.render(BuildConfig.ADMIN_URL, QR_SIZE_PX))

        AlertDialog.Builder(this)
            .setTitle(R.string.login_admin_title)
            .setView(content.root)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** 登录 / 注册两种模式共用一套输入框，注册只多出确认密码、家庭名称和协议勾选。 */
    private fun setRegistering(value: Boolean) {
        registering = value
        hideError()

        val extra = if (value) View.VISIBLE else View.GONE
        binding.confirmPasswordLayout.visibility = extra
        binding.familyNameLayout.visibility = extra
        binding.agreement.visibility = extra

        binding.title.setText(if (value) R.string.register_title else R.string.login_title)
        binding.subtitle.setText(if (value) R.string.register_subtitle else R.string.login_subtitle)
        binding.submit.setText(if (value) R.string.register_submit else R.string.login_submit)
        binding.modeToggle.setText(if (value) R.string.login_switch_to_login else R.string.login_switch_to_register)
        binding.password.imeOptions = if (value) android.view.inputmethod.EditorInfo.IME_ACTION_NEXT else android.view.inputmethod.EditorInfo.IME_ACTION_DONE
    }

    private fun submit() {
        val username = binding.username.text?.toString()?.trim().orEmpty()
        val password = binding.password.text?.toString().orEmpty()
        val deviceName = binding.deviceName.text?.toString()?.trim().orEmpty().ifEmpty { "电视" }

        if (username.isEmpty()) {
            showError("请输入用户名")
            binding.username.requestFocus()
            return
        }

        if (password.isEmpty()) {
            showError("请输入密码")
            binding.password.requestFocus()
            return
        }

        if (registering && !validateRegistration(password)) {
            return
        }

        val familyName = binding.familyName.text?.toString()?.trim().orEmpty().ifEmpty { null }

        hideError()
        setBusy(true, getString(if (registering) R.string.register_in_progress else R.string.login_in_progress))

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (registering) {
                        app.api.register(username, password, familyName)
                    }
                    // 注册接口发的是网页端令牌，设备还是要走一次设备登录才会绑定
                    app.api.login(username, password, deviceName, app.appVersion)
                }
                onSignedIn()
            } catch (error: ApiException) {
                setBusy(false)
                handleApiError(error)
            } catch (_: IOException) {
                setBusy(false)
                showError("连接不上服务器，请检查网络后重试")
            }
        }
    }

    private fun validateRegistration(password: String): Boolean {
        if (password.length < MIN_PASSWORD_LENGTH) {
            showError("密码至少 $MIN_PASSWORD_LENGTH 位")
            binding.password.requestFocus()
            return false
        }

        if (binding.confirmPassword.text?.toString() != password) {
            showError("两次输入的密码不一致")
            binding.confirmPassword.requestFocus()
            return false
        }

        if (!binding.agreement.isChecked) {
            showError("请先阅读并同意用户协议、隐私政策和儿童个人信息保护规则")
            binding.agreement.requestFocus()
            return false
        }

        return true
    }

    private fun handleApiError(error: ApiException) {
        when (error.code) {
            // 错误提示落到具体字段，不要只说「登录失败」
            "INVALID_CREDENTIALS" -> {
                showError("用户名或密码错误")
                binding.password.setText("")
                binding.password.requestFocus()
            }

            "ACCOUNT_LOCKED" -> startLockoutCountdown(LOCKOUT_SECONDS)

            "QUOTA_DEVICE_EXCEEDED" -> showError("${error.message}。请先在家长后台解绑一台设备。")

            "USERNAME_TAKEN" -> {
                showError("该用户名已被注册，换一个试试，或切换到登录")
                binding.username.requestFocus()
            }

            "WEAK_PASSWORD" -> {
                showError(error.message)
                binding.password.requestFocus()
            }

            else -> showError(error.message)
        }
    }

    /** 账号锁定时显示剩余秒数，而不是只说「请稍后再试」。 */
    private fun startLockoutCountdown(seconds: Long) {
        lockoutTimer?.cancel()
        binding.submit.isEnabled = false

        lockoutTimer = object : CountDownTimer(seconds * 1000, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                showError("登录失败次数过多，请等待 ${millisUntilFinished / 1000} 秒后重试")
            }

            override fun onFinish() {
                hideError()
                binding.submit.isEnabled = true
                binding.password.requestFocus()
            }
        }.start()
    }

    private fun onSignedIn() {
        SyncWorker.schedule(applicationContext)
        SyncWorker.syncNow(applicationContext)
        GateService.start(applicationContext)

        // 进首页；缺管控授权时由首页把引导页叠在上面
        startActivity(Intent(this, StatusActivity::class.java))
        finish()
    }

    private fun setBusy(busy: Boolean, label: String? = null) {
        binding.submit.isEnabled = !busy
        binding.modeToggle.isEnabled = !busy
        binding.adminButton.isEnabled = !busy
        binding.username.isEnabled = !busy
        binding.password.isEnabled = !busy
        binding.confirmPassword.isEnabled = !busy
        binding.familyName.isEnabled = !busy
        binding.agreement.isEnabled = !busy
        binding.deviceName.isEnabled = !busy
        binding.submit.text = label ?: getString(if (registering) R.string.register_submit else R.string.login_submit)
    }

    private fun showError(message: String) {
        binding.error.text = message
        binding.error.visibility = View.VISIBLE
    }

    private fun hideError() {
        binding.error.visibility = View.GONE
    }

    companion object {
        /** 带上这个 extra 则跳过静默恢复登录态，直接显示登录表单。 */
        const val EXTRA_SHOW_FORM = "show_form"

        private const val LOCKOUT_SECONDS = 60L
        private const val MIN_PASSWORD_LENGTH = 8
        private const val QR_SIZE_PX = 512
    }
}
