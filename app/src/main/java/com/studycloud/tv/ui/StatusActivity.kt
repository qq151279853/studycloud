package com.studycloud.tv.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.studycloud.tv.R
import com.studycloud.tv.StudyCloudApp
import com.studycloud.tv.data.ApiException
import com.studycloud.tv.databinding.ActivityStatusBinding
import com.studycloud.tv.databinding.DialogLogoutBinding
import com.studycloud.tv.gate.GateService
import com.studycloud.tv.gate.Keepalive
import com.studycloud.tv.setup.Permissions
import com.studycloud.tv.setup.SetupActivity
import com.studycloud.tv.sync.SyncWorker
import com.studycloud.tv.update.AppUpdater
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 已登录后打开 APP 看到的首页：剩余时长、今日进度、题库同步情况，以及答题 / 同步 / 权限入口。
 * 没有这一页时，登录态恢复完 APP 就直接退到后台，看起来像「打开就闪退」。
 */
class StatusActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStatusBinding
    private val app: StudyCloudApp get() = application as StudyCloudApp
    private val handler = Handler(Looper.getMainLooper())
    private var autoQuizPending = true
    private var waitingForSetup = false
    private val setupLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        waitingForSetup = false
    }

    private val refresh = object : Runnable {
        override fun run() {
            renderLedger()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityStatusBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.account.text = getString(R.string.status_account, app.credentials.lastUsername.orEmpty())

        binding.quiz.setOnClickListener { startActivity(Intent(this, QuizActivity::class.java)) }
        binding.sync.setOnClickListener { syncNow() }
        binding.permissions.setOnClickListener { openSetup() }
        binding.logout.setOnClickListener { confirmLogout() }
        binding.quiz.requestFocus()

        // 管控授权缺一项就把引导页叠在首页上，做完回到首页
        if (Permissions.missing(this).isNotEmpty()) {
            openSetup()
        }
    }

    /**
     * 引导页通过 ActivityResult 启动：它关闭时的回调一定先于本页 onResume 到达，
     * 自动进答题才不会抢在引导页前面、也不会被它漏掉（SetupActivity.inProgress 要到它 onStop 才清，太晚）。
     */
    private fun openSetup() {
        waitingForSetup = true
        setupLauncher.launch(Intent(this, SetupActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        // 进程还在但服务被系统停掉时，从桌面再点图标只会把本页带回前台，这里补一次拉起
        Keepalive.ensureRunning(applicationContext, "首页打开")
        renderSync()
        handler.post(refresh)
        promptUpdateIfAny()

        val missing = Permissions.missing(this).size
        binding.permissionsHint.text = if (missing == 0) {
            getString(R.string.status_permissions_ok)
        } else {
            getString(R.string.status_permissions_missing, missing)
        }


        // 本地有题库就直接进答题页，不让孩子停在首页；一组结算回来后不再自动进，
        // 家长此时才有机会用首页上的同步 / 权限 / 退出登录。引导页还没做完时先等它。
        if (autoQuizPending && !waitingForSetup) {
            lifecycleScope.launch {
                val hasQuestions = withContext(Dispatchers.IO) { app.store.loadQuestions().isNotEmpty() }

                if (hasQuestions && autoQuizPending && !waitingForSetup && !isFinishing) {
                    autoQuizPending = false
                    startActivity(Intent(this@StatusActivity, QuizActivity::class.java))
                }
            }
        }
    }

    /**
     * 首页是家长会停留的地方，升级提示放这里。强制升级每次回到首页都弹（含从「允许安装未知应用」
     * 设置页返回时），可选升级按 AppUpdater 的间隔节流。
     */
    private fun promptUpdateIfAny() {
        lifecycleScope.launch {
            val update = AppUpdater.pendingUpdate()?.takeIf { it.required }
                ?: withContext(Dispatchers.IO) { AppUpdater.check(app.api) }
                ?: return@launch

            if (!isFinishing && AppUpdater.shouldPrompt(this@StatusActivity, update)) {
                AppUpdater.showDialog(this@StatusActivity, update)
            }
        }
    }

    /** 从桌面再次打开 APP 会走到这里（singleTask），视作一次新的打开，重新自动进答题。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        autoQuizPending = true
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun renderLedger() {
        val ledger = app.gate.ledger()
        val rules = app.gate.rules

        binding.balance.text = getString(R.string.status_balance, ledger.balanceSeconds / 60, ledger.balanceSeconds % 60)
        binding.progress.text = getString(
            R.string.status_progress,
            ledger.roundsPassed,
            rules.roundsPerDay,
            ledger.earnedSeconds / 60,
            rules.dailyMinutes,
        )
        binding.reward.text = getString(R.string.status_reward, rules.questionsPerRound, rules.sessionMinutes)
    }

    private fun renderSync() {
        lifecycleScope.launch {
            val (banks, questions) = withContext(Dispatchers.IO) {
                app.store.bankVersions().size to app.store.loadQuestions().size
            }

            binding.syncState.text = if (banks == 0) {
                getString(R.string.status_sync_empty)
            } else {
                getString(R.string.status_sync_state, banks, questions)
            }
        }
    }

    /**
     * 退出前必须核对家长密码：孩子拿着遥控器也能点到这个按钮，
     * 不验证的话退出登录就成了最简单的绕过方式。
     */
    private fun confirmLogout() {
        val dialogBinding = DialogLogoutBinding.inflate(layoutInflater)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.logout_title)
            .setView(dialogBinding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.logout_confirm, null)
            .create()

        dialog.setOnShowListener {
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            dialogBinding.password.requestFocus()

            // 不用默认的点击即关闭：密码错了要留在框里重输
            confirm.setOnClickListener {
                val password = dialogBinding.password.text?.toString().orEmpty()

                if (password.isEmpty()) {
                    dialogBinding.error.setText(R.string.logout_password)
                    dialogBinding.error.visibility = View.VISIBLE
                    return@setOnClickListener
                }

                confirm.isEnabled = false
                confirm.setText(R.string.logout_verifying)
                dialogBinding.error.visibility = View.GONE

                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            app.api.verifyPassword(app.credentials.lastUsername.orEmpty(), password)
                            app.api.logout()
                        }
                        dialog.dismiss()
                        onLoggedOut()
                    } catch (error: ApiException) {
                        dialogBinding.error.text = when (error.code) {
                            "INVALID_CREDENTIALS" -> "密码不正确"
                            else -> error.message
                        }
                        dialogBinding.error.visibility = View.VISIBLE
                        dialogBinding.password.setText("")
                        confirm.isEnabled = true
                        confirm.setText(R.string.logout_confirm)
                    } catch (_: IOException) {
                        dialogBinding.error.text = "连接不上服务器，请检查网络后重试"
                        dialogBinding.error.visibility = View.VISIBLE
                        confirm.isEnabled = true
                        confirm.setText(R.string.logout_confirm)
                    }
                }
            }
        }

        dialog.show()
    }

    private fun onLoggedOut() {
        handler.removeCallbacks(refresh)
        SyncWorker.cancel(applicationContext)
        Keepalive.cancelWatchdog(applicationContext)
        GateService.stop(applicationContext)

        startActivity(
            Intent(this, LoginActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        finish()
    }

    private fun syncNow() {
        binding.sync.isEnabled = false
        binding.syncState.setText(R.string.quiz_reloading)

        SyncWorker.syncNow(applicationContext).observe(this) { info ->
            if (info == null || !info.state.isFinished) return@observe

            binding.sync.isEnabled = true
            app.reloadRules()
            renderSync()
        }
    }
}
