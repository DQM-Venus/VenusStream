package com.venus.stream.companion

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class UpdateFileProvider : FileProvider()

internal class UpdateFailure(message: String) : IOException(message)

internal class UpdatePackageTransfer(private val context: Context) {
    @Volatile private var stopped = false
    @Volatile private var active: Call? = null

    fun cancel() {
        stopped = true
        active?.cancel()
    }

    fun fetch(release: AndroidRelease, progress: (Int) -> Unit): File {
        val directory = File(context.cacheDir, "app-update")
        if (!directory.isDirectory && !directory.mkdirs()) throw UpdateFailure("无法创建更新缓存。")
        val partial = File(directory, "download.part.apk")
        val complete = File(directory, "VenusStream.apk")
        try {
            stream(release.assetUrl, release.asset, partial, progress)
            verifyPackage(partial, release.version)
            ensureRunning()
            if (!partial.renameTo(complete)) throw UpdateFailure("无法保存更新 APK。")
            return complete
        } finally {
            active = null
            partial.delete()
        }
    }

    private fun stream(start: HttpUrl, asset: UpdateAsset, file: File, progress: (Int) -> Unit) {
        var url = start
        repeat(5) {
            val call = HTTP.newCall(Request.Builder().url(url)
                .header("User-Agent", "VenusStream-Android/${BuildConfig.VERSION_NAME}").build())
            active = call
            ensureRunning()
            call.execute().use { response ->
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    url = response.header("Location")?.let(url::resolve)?.takeIf(::allowedAssetHost)
                        ?: throw UpdateFailure("更新地址超出 GitHub 的下载范围。")
                    return@repeat
                }
                if (!response.isSuccessful) throw UpdateFailure("GitHub 下载失败（${response.code}），请重试。")
                val body = response.body ?: throw UpdateFailure("GitHub 没有返回 APK 文件。")
                if (body.contentLength() >= 0 && body.contentLength() != asset.bytes) {
                    throw UpdateFailure("APK 大小与发布记录不一致。")
                }
                val hash = MessageDigest.getInstance("SHA-256")
                var written = 0L
                var reported = 0
                body.byteStream().use { input ->
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            ensureRunning()
                            val bytes = input.read(buffer)
                            if (bytes < 0) break
                            written += bytes
                            if (written > asset.bytes) throw UpdateFailure("APK 大小与发布记录不一致。")
                            output.write(buffer, 0, bytes)
                            hash.update(buffer, 0, bytes)
                            val percent = (written * 100 / asset.bytes).toInt()
                            if (percent != reported) {
                                progress(percent)
                                reported = percent
                            }
                        }
                    }
                }
                if (written != asset.bytes) throw UpdateFailure("APK 下载不完整，请重试。")
                val digest = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                if (asset.sha256 != null && !asset.sha256.equals(digest, ignoreCase = true)) {
                    throw UpdateFailure("APK 校验失败，请从 GitHub 发布页重新获取。")
                }
                return
            }
        }
        throw UpdateFailure("GitHub 下载跳转次数过多，请重试。")
    }

    @Suppress("DEPRECATION")
    private fun verifyPackage(file: File, release: AppVersion) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw UpdateFailure("无法读取 APK，请从 GitHub 发布页重新获取。")
        if (archive.packageName != context.packageName) throw UpdateFailure("APK 包名与当前应用不一致。")
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (archive.versionName?.let(AppVersion::parse) != release ||
            PackageInfoCompat.getLongVersionCode(archive) <= PackageInfoCompat.getLongVersionCode(installed)) {
            throw UpdateFailure("APK 版本与发布记录不一致，或无法用于升级当前版本。")
        }
        val trusted = signatures(installed)
        if (trusted.isEmpty() || trusted != signatures(archive)) throw UpdateFailure("APK 签名与当前应用不一致。")
    }

    @Suppress("DEPRECATION")
    private fun signatures(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28)
        info.signingInfo?.apkContentsSigners?.toSet().orEmpty() else info.signatures?.toSet().orEmpty()

    private fun ensureRunning() {
        if (stopped) throw IOException("更新下载已取消。")
    }

    companion object {
        private val HTTP = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS).followRedirects(false).build()
        private val HOSTS = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com",
            "github-releases.githubusercontent.com")

        private fun allowedAssetHost(url: HttpUrl) = url.isHttps && url.port == 443 && url.host in HOSTS &&
            url.username.isEmpty() && url.password.isEmpty()
    }
}
