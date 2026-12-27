package com.clipdown.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.clipdown.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * APK 下载与安装。
 *
 * 安全基线：
 * 1. 强制 HTTPS 下载地址（拒绝明文 HTTP 中间人投毒）；
 * 2. 清理远端 versionName 中的非法路径字符，杜绝目录穿越；
 * 3. 缓存复用同样执行 SHA-256 校验（无 sha256 且无 sizeBytes 时禁止盲目复用）；
 * 4. 安装前通过 PackageManager.getPackageArchiveInfo 核验包名一致，防止安装异源应用。
 */
object ApkInstaller {

    private const val DIR = "update"
    private val UNSAFE_FILENAME_CHARS = Regex("[^A-Za-z0-9._-]")

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** 清理 versionName 为安全文件名段，杜绝 `../` 路径穿越 */
    internal fun sanitizeVersionName(versionName: String): String =
        versionName.trim()
            .replace(UNSAFE_FILENAME_CHARS, "_")
            .trim('.')
            .take(48)
            .ifBlank { "update" }

    /** 已下载的 APK 落点（缓存目录，系统可回收；升级后无用） */
    fun apkFile(context: Context, versionName: String): File {
        val dir = File(context.cacheDir, DIR).apply { mkdirs() }
        val safeName = sanitizeVersionName(versionName)
        return File(dir, "ClipDown-$safeName.apk")
    }

    /**
     * 下载 APK。
     * 必须在协程里调用（内部切 IO）。
     */
    suspend fun download(
        context: Context,
        info: UpdateInfo,
        onProgress: (Float) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        require(info.apkUrl.startsWith("https://", ignoreCase = true)) {
            "更新链接必须使用 HTTPS，已拒绝下载"
        }

        val target = apkFile(context, info.versionName)
        if (canReuseCachedApk(context, target, info)) {
            onProgress(1f)
            return@withContext target
        } else if (target.exists()) {
            target.delete()
        }

        val tmp = File(target.parentFile, "${target.name}.part")
        val request = Request.Builder()
            .url(info.apkUrl)
            .header("Accept", "application/octet-stream")
            .header("User-Agent", "ClipDown-Updater/${BuildConfig.VERSION_NAME}")
            .build()

        try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) error("下载失败：HTTP ${resp.code}")
                val body = resp.body ?: error("下载失败：响应为空")
                val total = body.contentLength().takeIf { it > 0 } ?: (info.sizeBytes ?: -1L)
                tmp.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var read = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            read += n
                            if (total > 0) onProgress((read.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }

            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }

        info.sha256?.let { expect ->
            val actual = sha256(target)
            if (!actual.equals(expect, ignoreCase = true)) {
                target.delete()
                error("安装包校验失败（sha256 不匹配），已删除")
            }
        }

        verifyPackageName(context, target)
        target
    }

    private fun canReuseCachedApk(context: Context, target: File, info: UpdateInfo): Boolean {
        if (!target.exists() || target.length() <= 0L) return false
        val expectedSha = info.sha256
        if (expectedSha != null) {
            if (!sha256(target).equals(expectedSha, ignoreCase = true)) return false
        } else {
            val expectedSize = info.sizeBytes ?: return false
            if (target.length() != expectedSize) return false
        }
        return runCatching { verifyPackageName(context, target); true }.getOrDefault(false)
    }

    private fun verifyPackageName(context: Context, apk: File) {
        val pm = context.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apk.absolutePath, 0)
        }
        if (pkgInfo == null || pkgInfo.packageName != context.packageName) {
            apk.delete()
            error("安装包校验失败（包名不匹配或文件损坏），已删除")
        }
    }

    /** 交给系统安装器（用户需在系统弹窗里确认） */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** 是否已授予"安装未知应用"权限（Android 8+ 覆盖安装必须） */
    fun canInstallPackages(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /** 跳系统设置让用户开"安装未知应用" */
    fun openInstallPermissionSettings(context: Context) {
        val pkg = context.packageName
        val intents = listOf(
            Intent("android.settings.MANAGE_UNKNOWN_APP_SOURCES").setData(android.net.Uri.parse("package:$pkg")),
            Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
        )
        intents.firstOrNull { it.resolveActivity(context.packageManager) != null }?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(it)
        }
    }

    @Suppress("unused")
    fun hasInstallPermission(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.REQUEST_INSTALL_PACKAGES) ==
            PackageManager.PERMISSION_GRANTED

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
