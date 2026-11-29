package com.studycloud.tv.gate

import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * 这台电视真正的桌面。
 *
 * 部分电视（创维 / 酷开）的桌面不声明 CATEGORY_HOME，`ACTION_MAIN + CATEGORY_HOME` 只能解析到系统兜底桌面
 * `com.android.packageinstaller/.FallbackHome`。它属于安装器包，进去就会被管控当成「打开了卸载界面」拦住，
 * 拦截页的「回到桌面」又把人送回去，形成死循环。所以先排除兜底桌面，再退到已知品牌桌面；都没有就返回 null，
 * 调用方跳过「回桌面」这一步。
 */
object TvHome {

    private const val FALLBACK_HOME_PACKAGE = "com.android.packageinstaller"

    /** 已知不走 CATEGORY_HOME 的品牌桌面：按遥控器 Home 键实际打开的组件 */
    private val KNOWN_HOMES = listOf(
        ComponentName("com.tianci.movieplatform", "com.coocaa.homepage.vast.HomePageActivity"),
    )

    fun isFallbackHome(packageName: String?, className: String?): Boolean =
        packageName == FALLBACK_HOME_PACKAGE && className?.endsWith("FallbackHome") == true

    fun isKnownHome(packageName: String?): Boolean = KNOWN_HOMES.any { it.packageName == packageName }

    fun intent(context: Context): Intent? {
        val pm = context.packageManager
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)

        val resolved = runCatching { pm.queryIntentActivities(home, 0) }.getOrDefault(emptyList())
            .firstOrNull { it.activityInfo.packageName != FALLBACK_HOME_PACKAGE }

        if (resolved != null) {
            return Intent(home)
                .setClassName(resolved.activityInfo.packageName, resolved.activityInfo.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val known = KNOWN_HOMES.firstOrNull { runCatching { pm.getActivityInfo(it, 0) }.isSuccess } ?: return null

        return Intent(Intent.ACTION_MAIN).setComponent(known).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
