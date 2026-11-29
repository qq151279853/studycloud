package com.studycloud.tv.ui

import android.content.Intent
import android.os.Bundle
import android.os.CountDownTimer
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import com.studycloud.gate.Answer
import com.studycloud.gate.AnsweredQuestion
import com.studycloud.gate.GateEvent
import com.studycloud.gate.Question
import com.studycloud.gate.QuestionJudge
import com.studycloud.gate.QuestionPicker
import com.studycloud.gate.QuestionType
import com.studycloud.gate.RoundOutcome
import com.studycloud.gate.RoundState
import com.studycloud.gate.SettleResult
import com.studycloud.tv.R
import com.studycloud.tv.StudyCloudApp
import com.studycloud.tv.databinding.ActivityQuizBinding
import com.studycloud.tv.databinding.ItemOptionBinding
import com.studycloud.tv.sync.SyncWorker
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 答题页。电视端全程可用遥控器完成：
 * 方向键在选项间移动，OK 选中，底部主操作按钮提交 / 继续。
 */
class QuizActivity : AppCompatActivity() {

    private lateinit var binding: ActivityQuizBinding
    private val app: StudyCloudApp get() = application as StudyCloudApp

    private val picker = QuestionPicker()
    private var pool: List<Question> = emptyList()
    private var round = RoundState(UUID.randomUUID().toString())
    private var current: Question? = null
    private var selected = mutableListOf<Int>()
    private var askedIds = mutableSetOf<String>()
    private var showingFeedback = false
    private var answeringExtra = false
    private var autoNext: CountDownTimer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityQuizBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setTitle(R.string.quiz_title)

        binding.primaryAction.setOnClickListener { onPrimaryAction() }

        nextQuestion()
    }

    override fun onStart() {
        super.onStart()
        app.onExtraPoolCleared = ::onExtraPoolCleared
        app.onControlSuspended = ::finishAffinity
    }

    override fun onStop() {
        if (app.onExtraPoolCleared == ::onExtraPoolCleared) app.onExtraPoolCleared = null
        if (app.onControlSuspended == ::finishAffinity) app.onControlSuspended = null
        super.onStop()
    }

    override fun onPause() {
        autoNext?.cancel()
        super.onPause()
    }

    /**
     * 家长在后台清空了加练池。正停在一道加练题上时这道题已经没意义了：
     * 这组题够数就直接结算发时长，不够就接着出普通题。正在看解析或做普通题则不用管，下一题自然会读到新池子。
     */
    private fun onExtraPoolCleared() {
        if (isFinishing || !answeringExtra || showingFeedback) return

        autoNext?.cancel()
        showingFeedback = true
        answeringExtra = false
        binding.options.removeAllViews()
        binding.textAnswer.visibility = View.GONE
        binding.correctAnswer.visibility = View.GONE
        binding.tip.visibility = View.GONE
        binding.feedback.visibility = View.VISIBLE
        binding.verdict.setText(R.string.quiz_extra_cleared)
        setVerdictTone(VerdictTone.NEUTRAL)
        binding.primaryAction.setText(R.string.quiz_continue)
        binding.primaryAction.setOnClickListener { onPrimaryAction() }
        binding.primaryAction.requestFocus()

        if (round.normalCount >= app.gate.rules.questionsPerRound) maybeSettle()
    }

    override fun onDestroy() {
        autoNext?.cancel()
        // 只在真正结束时清标记；被系统回收不算，GateService 还要靠它把答题页拉回来
        if (isFinishing) inProgress = false
        super.onDestroy()
    }

    /**
     * 一组题做到一半不允许返回键离开；结算页和空状态下可以。
     * 还有剩余时长时也可以：这时答题是孩子主动来多挣时间的，不是被锁住，想走就先去看电视。
     */
    override fun onBackPressed() {
        if (!inProgress || app.gate.ledger().balanceSeconds > 0) {
            super.onBackPressed()
        }
    }

    /**
     * 每出一题前都重新读本地题库：答题页常驻期间后台可能刚同步到新题库，
     * 读一次是毫秒级的 SQLite 查询，比订阅同步结果简单且不会漏。
     */
    private fun nextQuestion() {
        lifecycleScope.launch {
            pool = withContext(Dispatchers.IO) { app.store.loadQuestions() }
            pickQuestion()
        }
    }

    private fun pickQuestion() {
        if (pool.isEmpty()) {
            showEmptyState(R.string.quiz_no_questions)
            return
        }

        val rules = app.gate.rules
        val extraDue = app.gate.extraPool().dueCount
        val roundComplete = round.normalCount >= rules.questionsPerRound

        answeringExtra = picker.isExtra(extraDue, roundComplete, roundStarted = round.normalCount > 0)

        val question = picker.pick(pool, askedIds, extraDue, extra = answeringExtra)

        if (question == null) {
            finish()
            return
        }

        current = question
        selected = mutableListOf()
        showingFeedback = false

        renderQuestion(question)
    }

    /** 没有题目时给出重新加载入口，家长刚在后台分配完题库不用等周期同步。 */
    private fun showEmptyState(messageRes: Int) {
        inProgress = false
        binding.options.removeAllViews()
        binding.textAnswer.visibility = View.GONE
        binding.feedback.visibility = View.GONE
        binding.primaryAction.isEnabled = true
        binding.primaryAction.visibility = View.VISIBLE

        // 登录态没了（被远程登出、令牌过期）就别让人反复点「重新加载」，直接给登录入口
        if (!app.credentials.hasSession) {
            binding.stem.setText(R.string.quiz_session_lost)
            binding.primaryAction.setText(R.string.quiz_login)
            binding.primaryAction.setOnClickListener { openLogin() }
            binding.secondaryAction.visibility = View.GONE
        } else {
            binding.stem.setText(messageRes)
            binding.primaryAction.setText(R.string.quiz_reload)
            binding.primaryAction.setOnClickListener { reloadQuestions() }
            binding.secondaryAction.setText(R.string.quiz_login)
            binding.secondaryAction.setOnClickListener { openLogin() }
            binding.secondaryAction.visibility = View.VISIBLE
        }

        binding.primaryAction.requestFocus()
    }

    private fun openLogin() {
        startActivity(Intent(this, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_SHOW_FORM, true))
    }

    private fun reloadQuestions() {
        binding.stem.setText(R.string.quiz_reloading)
        binding.primaryAction.isEnabled = false

        SyncWorker.syncNow(applicationContext).observe(this) { info ->
            if (info == null || !info.state.isFinished) {
                return@observe
            }

            lifecycleScope.launch {
                pool = withContext(Dispatchers.IO) { app.store.loadQuestions() }

                if (pool.isEmpty()) {
                    showEmptyState(
                        if (info.state == WorkInfo.State.SUCCEEDED) {
                            R.string.quiz_no_questions
                        } else {
                            R.string.quiz_reload_failed
                        },
                    )
                } else {
                    binding.primaryAction.isEnabled = true
                    binding.primaryAction.setOnClickListener { onPrimaryAction() }
                    pickQuestion()
                }
            }
        }
    }

    private fun renderQuestion(question: Question) {
        inProgress = true
        val rules = app.gate.rules
        val balanceMinutes = app.gate.ledger().balanceSeconds / 60

        binding.progress.text = if (answeringExtra) {
            getString(R.string.quiz_extra, app.gate.extraPool().dueCount)
        } else {
            getString(R.string.quiz_progress, round.normalCount + 1, rules.questionsPerRound)
        }

        binding.balance.text = getString(R.string.quiz_balance, balanceMinutes)
        // 还有剩余时长就给一个明确的出口，电视上不是每个孩子都知道按返回键
        val canLeave = app.gate.ledger().balanceSeconds > 0
        binding.secondaryAction.setText(R.string.quiz_watch_tv_now)
        binding.secondaryAction.setOnClickListener { finishAffinity() }
        binding.secondaryAction.visibility = if (canLeave) View.VISIBLE else View.GONE
        binding.stem.text = question.stem
        binding.feedback.visibility = View.GONE
        binding.primaryAction.setText(R.string.quiz_submit)
        binding.primaryAction.visibility = View.VISIBLE

        binding.options.removeAllViews()
        binding.textAnswer.visibility = View.GONE
        binding.textAnswer.setText("")

        when (question.type) {
            QuestionType.TEXT, QuestionType.SUBJECTIVE -> {
                binding.textAnswer.visibility = View.VISIBLE
                binding.textAnswer.requestFocus()
            }

            else -> {
                val labels = if (question.type == QuestionType.BOOLEAN) {
                    listOf(getString(R.string.quiz_correct_option), getString(R.string.quiz_wrong_option))
                } else {
                    question.options
                }

                labels.forEachIndexed { index, label -> addOption(index, label, question) }
                binding.options.getChildAt(0)?.requestFocus()
            }
        }
    }

    private fun addOption(index: Int, label: String, question: Question) {
        val multiple = question.type == QuestionType.MULTIPLE
        val row = ItemOptionBinding.inflate(layoutInflater, binding.options, false)

        row.indicator.setImageResource(if (multiple) R.drawable.option_checkbox else R.drawable.option_radio)
        row.label.text = label

        fun describe() {
            val state = if (row.root.isSelected) "已选中" else "未选中"
            row.root.contentDescription = if (multiple) "$label，多选项，$state，按 OK 切换" else "$label，$state"
        }

        describe()

        row.root.setOnClickListener {
            if (multiple) {
                if (selected.remove(index)) {
                    row.root.isSelected = false
                } else {
                    selected.add(index)
                    row.root.isSelected = true
                }
                describe()
            } else {
                selected = mutableListOf(index)
                // 单选：刷新同级的选中态；指示器跟随整行状态，不需要单独改
                for (position in 0 until binding.options.childCount) {
                    binding.options.getChildAt(position).isSelected = position == index
                }
                for (position in 0 until binding.options.childCount) {
                    binding.options.getChildAt(position).let { sibling ->
                        val text = (sibling.findViewById<android.widget.TextView>(R.id.label)).text
                        sibling.contentDescription = "$text，" + if (sibling.isSelected) "已选中" else "未选中"
                    }
                }
            }
        }

        val params = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = resources.getDimensionPixelSize(R.dimen.tv_option_gap) }

        binding.options.addView(row.root, params)
    }

    private fun onPrimaryAction() {
        autoNext?.cancel()

        if (showingFeedback) {
            nextQuestion()
            return
        }

        val question = current ?: return
        val answer = buildAnswer(question)

        if (answer == null) {
            return
        }

        val result = QuestionJudge.judge(question, answer)
        askedIds += question.id

        val answered = AnsweredQuestion(
            questionId = question.id,
            correct = result.correct,
            difficulty = question.difficulty,
            isExtra = answeringExtra,
            needsReview = result.needsReview,
        )

        app.gate.onAnswered(answered)
        round = round.with(answered)

        // 这组普通题刚做完：按这组的错题数决定要不要追加加练题，加练题紧接着就出
        if (!answeringExtra && round.normalCount == app.gate.rules.questionsPerRound) {
            app.gate.onRoundFinished(round)
        }

        if (result.needsReview) {
            submitForReview(question, answer)
        }

        showFeedback(question, result.correct, result.needsReview, result.correctAnswerLabel)

        // 普通题答完照常试结算；加练题答完若池子已清空、这组题数也够了，也要立刻结算，
        // 否则会再多出一道「第 6 / 5 题」
        val extraCleared = round.normalCount >= app.gate.rules.questionsPerRound && app.gate.extraPool().dueCount == 0
        val settled = (!answeringExtra || extraCleared) && maybeSettle()

        // 答对了就让孩子看几秒解析自动走下一题；答错要自己按「继续」，保证看过正确答案。
        // 这一组刚结算完（解锁 / 待批改）时停在结果页，不自动跳。
        if (result.correct && !result.needsReview && !settled) {
            scheduleAutoNext()
        }
    }

    private fun scheduleAutoNext() {
        val seconds = app.gate.rules.autoNextSeconds.takeIf { it > 0 } ?: DEFAULT_AUTO_NEXT_SECONDS

        autoNext?.cancel()
        autoNext = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                binding.primaryAction.text =
                    getString(R.string.quiz_continue_in, (millisUntilFinished + 999) / 1000)
            }

            override fun onFinish() {
                if (showingFeedback) nextQuestion()
            }
        }.start()
    }

    private fun buildAnswer(question: Question): Answer? = when (question.type) {
        QuestionType.TEXT -> Answer.Text(binding.textAnswer.text?.toString().orEmpty())
        QuestionType.SUBJECTIVE -> Answer.Subjective(binding.textAnswer.text?.toString(), null)
        else -> if (selected.isEmpty()) null else Answer.Choice(selected.toList())
    }

    private fun showFeedback(question: Question, correct: Boolean, needsReview: Boolean, correctLabel: String) {
        showingFeedback = true

        val rules = app.gate.rules

        binding.feedback.visibility = View.VISIBLE
        binding.primaryAction.setText(R.string.quiz_continue)
        binding.primaryAction.requestFocus()

        binding.verdict.text = when {
            needsReview -> getString(R.string.quiz_pending_review)
            else -> rules.feedbackPhrase(correct, question.id.hashCode())
                ?: getString(if (correct) R.string.quiz_correct else R.string.quiz_wrong)
        }
        setVerdictTone(if (needsReview) VerdictTone.NEUTRAL else if (correct) VerdictTone.SUCCESS else VerdictTone.WARNING)

        val revealAnswer = !correct && !needsReview && rules.showAnswerOnWrong

        binding.correctAnswer.text = if (revealAnswer) "正确答案：$correctLabel" else ""
        binding.correctAnswer.visibility = if (revealAnswer) View.VISIBLE else View.GONE

        // 解析里经常直接写着答案，所以「答错不提示答案」时连解析一起藏，
        // 否则这个开关等于没开。答对时照常显示。
        val showTip = !question.tip.isNullOrEmpty() && (correct || needsReview || rules.showAnswerOnWrong)

        binding.tip.text = if (showTip) question.tip else ""
        binding.tip.visibility = if (showTip) View.VISIBLE else View.GONE
    }

    private enum class VerdictTone { SUCCESS, WARNING, NEUTRAL }

    /** 对错不只靠颜色区分（文案本身已说明），颜色只是加强。 */
    private fun setVerdictTone(tone: VerdictTone) {
        binding.verdict.setTextColor(
            when (tone) {
                VerdictTone.SUCCESS -> getColor(R.color.feedback_success)
                VerdictTone.WARNING -> getColor(R.color.feedback_warning)
                VerdictTone.NEUTRAL -> binding.stem.currentTextColor
            },
        )
    }

    private fun submitForReview(question: Question, answer: Answer) {
        val text = (answer as? Answer.Subjective)?.text

        // 服务端限制 clientAnswerId 不超过 64 字符，「roundId:questionId」有 73 位会被拒
        lifecycleScope.launch(Dispatchers.IO) {
            app.store.enqueueReview(
                clientAnswerId = UUID.randomUUID().toString(),
                questionId = question.id,
                answerText = text,
            )
        }
    }

    /** 返回 true 表示这一组已经有了结果页（解锁或待批改），不该再自动跳题。 */
    private fun maybeSettle(): Boolean {
        when (val outcome = app.gate.judge(round)) {
            is RoundOutcome.Passed -> {
                when (val result = app.gate.settle(round.roundId, outcome, round)) {
                    is SettleResult.Granted -> {
                        val minutes = result.rewardSeconds / 60
                        val message = if (result.cappedByDailyLimit && result.rewardSeconds == 0) {
                            "今天的时长已经用完了，明天再来吧"
                        } else {
                            "真棒！解锁了 $minutes 分钟"
                        }

                        binding.verdict.text = message
                        setVerdictTone(if (result.rewardSeconds > 0) VerdictTone.SUCCESS else VerdictTone.WARNING)
                        inProgress = false
                        flushEvents()

                        // 时长到账后整个 APP 退到后台（连首页一起关），回到之前的视频应用或桌面，孩子直接看电视；
                        // 解锁了时长时几秒后自动退，没解锁到（当天封顶）就等孩子自己按
                        binding.primaryAction.setOnClickListener { finishAffinity() }
                        if (result.rewardSeconds > 0) {
                            autoNext?.cancel()
                            autoNext = object : CountDownTimer(WATCH_TV_SECONDS * 1000L, 1000L) {
                                override fun onTick(millisUntilFinished: Long) {
                                    binding.primaryAction.text =
                                        getString(R.string.quiz_watch_tv_in, (millisUntilFinished + 999) / 1000)
                                }

                                override fun onFinish() {
                                    finishAffinity()
                                }
                            }.start()
                        } else {
                            binding.primaryAction.setText(R.string.quiz_finish)
                        }
                        return true
                    }

                    is SettleResult.BlockedByExtraPool -> {
                        // 停在这句话上让孩子看清，不然答对时 3 秒就自动跳走了
                        binding.verdict.text = "还要完成 ${result.dueCount} 道加练题"
                        setVerdictTone(VerdictTone.WARNING)
                        flushEvents()
                        return true
                    }

                    SettleResult.PendingReview -> {
                        // 这一组等家长批改后再补结算；孩子接着开新一组，不然之后每题都停在「等待批改」
                        binding.verdict.text = getString(R.string.quiz_pending_review)
                        setVerdictTone(VerdictTone.NEUTRAL)
                        round = RoundState(UUID.randomUUID().toString())
                        askedIds.clear()
                        flushEvents()
                        return true
                    }

                    SettleResult.AlreadySettled -> Unit
                }

                flushEvents()
            }

            RoundOutcome.Failed -> {
                // 没通过就重新开一组，加练池不清零。要告诉孩子为什么还得继续答，
                // 否则看起来就是「答完 5 题什么都没发生」
                val extraDue = app.gate.extraPool().dueCount
                binding.verdict.text = getString(R.string.quiz_round_failed, round.correctCount, app.gate.rules.requiredCorrect) +
                    if (extraDue > 0) getString(R.string.quiz_round_failed_extra, extraDue) else ""
                setVerdictTone(VerdictTone.WARNING)
                round = RoundState(UUID.randomUUID().toString())
                askedIds.clear()
                flushEvents()
                return true
            }

            RoundOutcome.InProgress -> Unit
        }

        return false
    }

    companion object {
        private const val DEFAULT_AUTO_NEXT_SECONDS = 3
        private const val WATCH_TV_SECONDS = 5L

        /**
         * 一组题正在进行中（已出题、尚未结算）。GateService 每秒检查：为 true 而答题页不在前台
         * （按了 Home、切到别的应用）就把答题页拉回来，不管余额还有没有。
         */
        @Volatile
        var inProgress: Boolean = false
            private set
    }

    private fun flushEvents() {
        val events = app.gate.drainEvents()

        if (events.isEmpty()) {
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            for (event in events) {
                app.store.enqueueGateEvent(event)
            }
        }
    }
}

/** 把引擎事件翻译成上报用的事件类型。 */
internal fun GateEvent.typeName(): String = when (this) {
    is GateEvent.Usage -> "usage"
    is GateEvent.RoundPassed -> "roundPassed"
    is GateEvent.ExtraAdded -> "extraAdded"
    is GateEvent.DayRollover -> "dayRollover"
    is GateEvent.ClockDrift -> "clockDrift"
}
