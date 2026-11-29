package com.studycloud.tv.update

import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.studycloud.tv.BuildConfig
import com.studycloud.tv.R
import com.studycloud.tv.data.ApiClient
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONObject

/** 服务端 `/app/latest` 的结果。 */
data class AppUpdate(
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val sha256: String?,
    val notes: String?,
    val required: Boolean,
) {
    companion object {
        fun parse(json: JSONObject): AppUpdate? {
            if (!json.optBoolean("updateAvailable", false)) return null
            val latest = json.optJSONObject("latest") ?: return null

            return AppUpdate(
                versionCode = latest.getInt("versionCode"),
                versionName = latest.getString("versionName"),
                downloadUrl = latest.getString("downloadUrl"),
                sha256 = latest.optString("sha256").ifEmpty { null },
                notes = latest.optString("notes").ifEmpty { null },
                required = json.optBoolean("updateRequired", false),
            )
        }
    }
}

/**
 * APP 自升级：问服务端有没有新版本 → 系统下载器拉 APK → 拉起安装器。
 *
 * 电视上没有应用商店，这是唯一的升级通道。非强制更新每 6 小时最多提醒一次，
 * 免得家长每次打开首页都被打断；强制更新每次都弹且不可取消。
 */
object AppUpdater {

    private const val TAG = "AppUpdater"
    private const val PREFS = "studycloud_update"
    private const val KEY_LAST_PROMPT = "last_prompt_at"
    private const val KEY_DOWNLOAD_ID = "download_id"
    private const val PROMPT_INTERVAL_MILLIS = 6 * 60 * 60 * 1000L

    @Volatile
    private var pending: AppUpdate? = null

    /** 在 IO 线程调用。连不上服务器时返回 null，升级检查永远不能阻断登录与答题。 */
    fun check(api: ApiClient): AppUpdate? = try {
        AppUpdate.parse(api.getLatestRelease(BuildConfig.VERSION_CODE)).also { pending = it }
    } catch (error: IOException) {
        Log.w(TAG, "检查更新失败：${error.message}")
        null
    } catch (error: RuntimeException) {
        Log.w(TAG, "更新信息解析失败", error)
        null
    }

    /** 上次检查到的更新（内存缓存），用于从系统设置页返回后重新弹窗。 */
    fun pendingUpdate(): AppUpdate? = pending

    /** 是否应当打扰用户：强制更新总是弹；可选更新按间隔节流。 */
    fun shouldPrompt(context: Context, update: AppUpdate): Boolean {
        if (update.required) return true

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_PROMPT, 0L)

        return System.currentTimeMillis() - last >= PROMPT_INTERVAL_MILLIS
    }

    fun showDialog(activity: Activity, update: AppUpdate) {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_PROMPT, System.currentTimeMillis())
            .apply()

        val message = buildString {
            append(activity.getString(R.string.update_message, update.versionName, BuildConfig.VERSION_NAME))
            if (!update.notes.isNullOrBlank()) {
                append("\n\n")
                append(update.notes)
            }
            if (update.required) {
                append("\n\n")
                append(activity.getString(R.string.update_required_hint))
            }
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setMessage(message)
            .setCancelable(!update.required)
            .setPositiveButton(R.string.update_now) { _, _ -> startDownload(activity, update) }

        if (!update.required) {
            builder.setNegativeButton(R.string.update_later, null)
        }

        builder.show()
    }

    /**
     * Android 8+ 安装未知来源应用需要按应用单独授权；没授权时先跳系统设置，
     * 用户回来后由页面 onResume 再次弹窗。
     */
    private fun startDownload(activity: Activity, update: AppUpdate) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, R.string.update_install_permission, Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            runCatching { activity.startActivity(intent) }
                .onFailure { Log.w(TAG, "打开未知来源设置失败", it) }
            return
        }

        val context = activity.applicationContext
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val fileName = "studycloud-${update.versionName}.apk"

        // 同名旧文件先删，否则下载器会另起名字，安装时找不到
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName).delete()

        val request = DownloadManager.Request(Uri.parse(update.downloadUrl))
            .setTitle(context.getString(R.string.app_name))
            .setDescription(context.getString(R.string.update_downloading, update.versionName))
            .setMimeType(APK_MIME)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, fileName)

        val downloadId = try {
            manager.enqueue(request)
        } catch (error: RuntimeException) {
            // 部分电视固件禁用了系统下载器
            Log.w(TAG, "系统下载器不可用", error)
            Toast.makeText(context, R.string.update_download_failed, Toast.LENGTH_LONG).show()
            return
        }

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_DOWNLOAD_ID, downloadId).apply()
        Toast.makeText(context, context.getString(R.string.update_downloading, update.versionName), Toast.LENGTH_SHORT).show()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) != downloadId) return

                runCatching { receiverContext.unregisterReceiver(this) }
                onDownloaded(receiverContext.applicationContext, manager, downloadId, update)
            }
        }

        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    private fun onDownloaded(context: Context, manager: DownloadManager, downloadId: Long, update: AppUpdate) {
        val query = DownloadManager.Query().setFilterById(downloadId)
        val localPath = manager.query(query)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                Log.w(TAG, "下载失败，状态 $status，原因 ${cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))}")
                return@use null
            }
            cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
        }

        val file = localPath?.let { Uri.parse(it).path }?.let(::File)

        if (file == null || !file.exists()) {
            Toast.makeText(context, R.string.update_download_failed, Toast.LENGTH_LONG).show()
            return
        }

        if (update.sha256 != null && !sha256Of(file).equals(update.sha256, ignoreCase = true)) {
            Log.w(TAG, "APK 校验和不匹配，拒绝安装")
            file.delete()
            Toast.makeText(context, R.string.update_checksum_mismatch, Toast.LENGTH_LONG).show()
            return
        }

        install(context, file)
    }

    private fun install(context: Context, file: File) {
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } else {
            Uri.fromFile(file)
        }

        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)

        runCatching { context.startActivity(intent) }
            .onFailure {
                Log.w(TAG, "拉起安装器失败", it)
                Toast.makeText(context, R.string.update_install_failed, Toast.LENGTH_LONG).show()
            }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private const val APK_MIME = "application/vnd.android.package-archive"
}
