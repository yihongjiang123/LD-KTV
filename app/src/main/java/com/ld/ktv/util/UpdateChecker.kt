package com.ld.ktv.util

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.ld.ktv.BuildConfig
import com.ld.ktv.net.Async
import com.ld.ktv.net.Http
import com.ld.ktv.net.HttpError
import org.json.JSONObject
import java.io.File

/**
 * 软件内更新（1.7.3 起支持）：
 * 检查远端版本 JSON（versionCode / versionName / apkUrl / notes）
 * → 有新版弹窗提示 → 后台流式下载 APK 到 cacheDir/updates → FileProvider 拉起安装。
 * 版本 JSON 地址默认指向 gitee 发布仓库，可在设置页改成任意直链（网盘直链也行）。
 */
object UpdateChecker {

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val notes: String
    )

    /** 拉取并解析版本 JSON；网络失败或格式不对返回 null。 */
    fun fetch(url: String): Info? = runCatching {
        val root = JSONObject(Http.get(url))
        val vc = root.optInt("versionCode", 0)
        if (vc <= 0) return null
        Info(
            versionCode = vc,
            versionName = root.optString("versionName", vc.toString()).ifBlank { vc.toString() },
            apkUrl = root.optString("apkUrl"),
            notes = root.optString("notes")
        )
    }.getOrNull()

    fun hasNew(info: Info): Boolean = info.versionCode > BuildConfig.VERSION_CODE

    /** 启动静默检查：开了提醒、有新版、且没被“不再提示”跳过该版本才弹窗。 */
    fun autoCheck(activity: Activity) {
        if (!Prefs.updateRemindOn()) return
        Async.run({ fetch(Prefs.updateUrl()) }) { result ->
            if (activity.isFinishing || activity.isDestroyed) return@run
            result.getOrNull()
                ?.takeIf { hasNew(it) && it.versionCode != Prefs.dismissedVersionCode() }
                ?.let { prompt(activity, it) }
        }
    }

    /** 设置页手动检查：无论有没有新版都给明确结果。 */
    fun manualCheck(activity: Activity) {
        Toast.makeText(activity, "正在检查更新…", Toast.LENGTH_SHORT).show()
        Async.run({ fetch(Prefs.updateUrl()) }) { result ->
            if (activity.isFinishing || activity.isDestroyed) return@run
            val info = result.getOrNull()
            when {
                info == null ->
                    Toast.makeText(activity, "检查更新失败，请检查网络或更新地址", Toast.LENGTH_LONG).show()
                hasNew(info) -> prompt(activity, info)
                else ->
                    Toast.makeText(activity, "已是最新版本 v${BuildConfig.VERSION_NAME}", Toast.LENGTH_LONG).show()
            }
        }
    }

    internal fun prompt(activity: Activity, info: Info): AlertDialog? {
        val msg = buildString {
            append("发现新版本 v${info.versionName}（当前 v${BuildConfig.VERSION_NAME}）")
            if (info.notes.isNotBlank()) append("\n\n${info.notes}")
        }
        return runCatching {
            AlertDialog.Builder(activity)
                .setTitle("软件更新")
                .setMessage(msg)
                .setCancelable(true)
                .setPositiveButton("安装") { d, _ ->
                    d.dismiss()
                    downloadAndInstall(activity, info)
                }
                .setNeutralButton("不再提示") { d, _ ->
                    // 仅跳过这个版本；之后出更新版本仍会再提醒
                    Prefs.setDismissedVersionCode(info.versionCode)
                    d.dismiss()
                }
                .setNegativeButton("取消") { d, _ -> d.dismiss() }
                .show()
        }.getOrNull()
    }

    private fun downloadAndInstall(activity: Activity, info: Info) {
        if (info.apkUrl.isBlank()) {
            Toast.makeText(activity, "更新包地址为空，请在设置里检查更新地址", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(activity, "开始下载更新…", Toast.LENGTH_SHORT).show()
        Async.run({
            val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
            val out = File(dir, "ldktv-${info.versionCode}.apk")
            downloadTo(info.apkUrl, out)
            out
        }) { result ->
            if (activity.isFinishing || activity.isDestroyed) return@run
            result.onSuccess { apk ->
                Toast.makeText(activity, "下载完成，正在打开安装包", Toast.LENGTH_SHORT).show()
                install(activity, apk)
            }.onFailure {
                Toast.makeText(activity, "下载更新失败，请检查网络后重试", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 流式下载，不整包进内存；先写 .part 再改名，避免留下半截文件。 */
    private fun downloadTo(url: String, out: File) {
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", Http.UA).build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpError(resp.code)
            val body = resp.body ?: throw IllegalStateException("empty body")
            val tmp = File(out.parentFile, out.name + ".part")
            body.byteStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (tmp.length() <= 0) throw IllegalStateException("empty download")
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) throw IllegalStateException("rename failed")
        }
    }

    private fun install(activity: Activity, apk: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(activity, "无法启动安装，请在系统设置里允许安装未知应用", Toast.LENGTH_LONG).show()
        }
    }
}
