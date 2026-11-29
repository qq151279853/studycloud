package com.studycloud.tv.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import com.studycloud.tv.databinding.ActivityBlockedBinding
import com.studycloud.tv.gate.TvHome

/**
 * 管控期间孩子打开系统设置或卸载界面时覆盖上去的拦截页。
 * 返回键和「回到桌面」都只允许去桌面，不能回到被拦的页面。
 */
class BlockedActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val binding = ActivityBlockedBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.home.setOnClickListener { goHome() }
        binding.home.requestFocus()

        onBackPressedDispatcher.addCallback(this) { goHome() }
    }

    private fun goHome() {
        TvHome.intent(this)?.let { startActivity(it) }
        finish()
    }
}
