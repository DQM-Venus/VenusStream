package com.venus.stream.companion

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.HttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val REPOSITORY = "DQM-Venus/VenusStream"
private const val RELEASES = "https://api.github.com/repos/$REPOSITORY/releases?per_page=30"
private const val CACHE_MS = 60 * 60 * 1000L
private const val SNOOZE_MS = 24 * CACHE_MS

internal data class AppVersion(val major: Int, val minor: Int, val patch: Int, val revision: Int) :
    Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch, AppVersion::revision)

    override fun toString(): String = "$major.$minor.$patch" + if (revision > 0) "-r$revision" else ""

    companion object {
        private val pattern = Regex("""v?(\d+)\.(\d+)\.(\d+)(?:-r([1-9]\d*))?""")

        fun parse(value: String): AppVersion? {
            val match = pattern.matchEntire(value) ?: return null
            val numbers = match.groupValues.drop(1).map { it.ifEmpty { "0" }.toIntOrNull() ?: return null }
            return AppVersion(numbers[0], numbers[1], numbers[2], numbers[3])
        }
    }
}

internal data class UpdateAsset(val name: String, val bytes: Long, val sha256: String?)

internal data class AndroidRelease(val tag: String, val version: AppVersion, val asset: UpdateAsset) {
    val page get() = "https://github.com/$REPOSITORY/releases/tag/$tag"
    val assetUrl: HttpUrl get() = HttpUrl.Builder().scheme("https").host("github.com")
        .addPathSegments("$REPOSITORY/releases/download").addPathSegment(tag).addPathSegment(asset.name).build()

    fun cache() = JSONObject().put("tag_name", tag).put("assets", JSONArray().put(
        JSONObject().put("name", asset.name).put("state", "uploaded").put("size", asset.bytes)
            .put("digest", asset.sha256?.let { "sha256:$it" })
    ))

    companion object {
        private val apk = Regex("""VenusStream-Android-[a-z0-9._-]+\.apk""", RegexOption.IGNORE_CASE)
        private val sha256 = Regex("""sha256:([a-f0-9]{64})""", RegexOption.IGNORE_CASE)

        fun read(release: JSONObject): AndroidRelease? {
            if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null
            val tag = release.optString("tag_name")
            val version = AppVersion.parse(tag) ?: return null
            val files = release.optJSONArray("assets").objects().mapNotNull {
                val name = it.optString("name")
                val bytes = it.optLong("size")
                val digest = if (it.isNull("digest")) "" else it.optString("digest")
                val checksum = sha256.matchEntire(digest)?.groupValues?.get(1)
                if (it.optString("state") != "uploaded" || !apk.matches(name) || bytes !in 1..(512L * 1024 * 1024) ||
                    (digest.isNotBlank() && checksum == null)) null else UpdateAsset(name, bytes, checksum)
            }
            val preferred = files.firstOrNull { it.name.equals("VenusStream-Android-$version.apk", ignoreCase = true) }
            return (preferred ?: files.singleOrNull())?.let { AndroidRelease(tag, version, it) }
        }

        fun latest(response: JSONArray): AndroidRelease? = response.objects().asSequence()
            .mapNotNull(::read)
            .maxByOrNull(AndroidRelease::version)
    }
}

internal sealed interface UpdateInstall {
    data object Available : UpdateInstall
    data class Downloading(val percent: Int) : UpdateInstall
    data class Ready(val file: File, val message: String = "") : UpdateInstall
    data class Failed(val message: String) : UpdateInstall
}

internal class AppUpdates(app: Application) : AndroidViewModel(app) {
    val currentVersion: String = BuildConfig.VERSION_NAME
    private val installed = AppVersion.parse(currentVersion)
    private val store = app.getSharedPreferences("venus-updates", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS)
        .followRedirects(false).build()
    private var checkedOnLaunch = false
    private var manualRequested = false
    var checking by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
        private set
    var offered by mutableStateOf<AndroidRelease?>(null)
        private set
    var installState by mutableStateOf<UpdateInstall>(UpdateInstall.Available)
        private set
    private var transfer: UpdatePackageTransfer? = null
    private var cancelRequested = false

    fun checkOnLaunch() {
        if (checkedOnLaunch) return
        checkedOnLaunch = true
        check(manual = false)
    }

    fun checkManually() = check(manual = true)

    private fun check(manual: Boolean) {
        if (manual) manualRequested = true
        if (checking) return
        val current = installed
        if (current == null) {
            if (manual) status = "无法识别当前安装版本。"
            return
        }
        checking = true
        viewModelScope.launch {
            try {
                val now = System.currentTimeMillis()
                val cached = store.getString("cached-release", null)
                val recent = now - store.getLong("checked-at", 0) in 0 until CACHE_MS
                val latest = if (!manual && recent && cached != null) {
                    if (cached.isEmpty()) null else AndroidRelease.read(JSONObject(cached))
                } else {
                    withContext(Dispatchers.IO) { requestRelease() }.also { release ->
                        store.edit {
                            putString("cached-release", release?.cache()?.toString().orEmpty())
                            putLong("checked-at", System.currentTimeMillis())
                        }
                    }
                }
                status = when {
                    latest == null -> "暂未找到可下载的安卓正式版。"
                    latest.version > current -> "可更新至 ${latest.version}"
                    latest.version == current -> "已是最新版本"
                    else -> "当前版本高于公开版 ${latest.version}"
                }
                if (latest != null && latest.version > current && (manualRequested || !snoozed(latest))) {
                    if (offered != latest) installState = UpdateInstall.Available
                    offered = latest
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (manualRequested) status = (error as? UpdateFailure)?.message
                    ?: "无法连接 GitHub，请检查网络后重试。"
            } finally {
                checking = false
                manualRequested = false
            }
        }
    }

    fun dismiss(release: AndroidRelease) {
        store.edit {
            putString("snoozed-tag", release.tag)
            putLong("snoozed-at", System.currentTimeMillis())
        }
        offered = null
        installState = UpdateInstall.Available
    }

    fun download(release: AndroidRelease) {
        if (transfer != null || offered != release) return
        val task = UpdatePackageTransfer(getApplication())
        transfer = task
        cancelRequested = false
        installState = UpdateInstall.Downloading(0)
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    task.fetch(release) { percent ->
                        viewModelScope.launch {
                            if (transfer === task && !cancelRequested) installState = UpdateInstall.Downloading(percent)
                        }
                    }
                }
                installState = if (cancelRequested) UpdateInstall.Available else UpdateInstall.Ready(file)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                installState = if (cancelRequested) UpdateInstall.Available else UpdateInstall.Failed(
                    (error as? UpdateFailure)?.message ?: "下载中断，请检查网络和可用空间后重试。"
                )
            } finally {
                transfer = null
                cancelRequested = false
            }
        }
    }

    fun cancelDownload() {
        cancelRequested = true
        transfer?.cancel()
    }

    fun reportInstallIssue(message: String) {
        val ready = installState as? UpdateInstall.Ready ?: return
        installState = ready.copy(message = message)
    }

    fun forgetApk() {
        installState = UpdateInstall.Failed("更新缓存已清理，请重新下载。")
    }

    override fun onCleared() {
        transfer?.cancel()
        super.onCleared()
    }

    private fun snoozed(release: AndroidRelease): Boolean = store.getString("snoozed-tag", null) == release.tag &&
        System.currentTimeMillis() - store.getLong("snoozed-at", 0) in 0 until SNOOZE_MS

    private fun requestRelease(): AndroidRelease? {
        val request = Request.Builder().url(RELEASES)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "VenusStream-Android/$currentVersion").build()
        http.newCall(request).execute().use { response ->
            if (response.code == 403 || response.code == 429) throw UpdateFailure("GitHub 暂时限制检查，请稍后再试。")
            if (!response.isSuccessful) throw UpdateFailure("GitHub 暂时无法提供版本信息，请稍后再试。")
            val body = response.body ?: throw IOException("未收到发布列表。")
            return AndroidRelease.latest(JSONArray(body.string()))
        }
    }

}

@Composable
internal fun AppUpdateSetting(updates: AppUpdates) {
    Surface(Modifier.widthIn(max = 480.dp).fillMaxWidth(), color = SurfaceRaised, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.padding(start = 13.dp, end = 5.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("当前版本 ${updates.currentVersion}", style = MaterialTheme.typography.titleSmall)
                val status = if (updates.checking) "正在检查…" else updates.status
                if (status.isNotEmpty()) {
                    Text(status, style = MaterialTheme.typography.bodySmall, color = Muted)
                }
            }
            TextButton(updates::checkManually, enabled = !updates.checking) {
                Text("检查更新", color = if (updates.checking) Muted else Amber)
            }
        }
    }
}

@Composable
internal fun AppUpdatePrompt(updates: AppUpdates) {
    val release = updates.offered ?: return
    val context = LocalContext.current
    val state = updates.installState
    val downloading = state is UpdateInstall.Downloading
    val installResult = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode != android.app.Activity.RESULT_OK) {
            updates.reportInstallIssue("安装未完成，可以再次点击安装更新。")
        }
    }
    fun launchInstaller() {
        val ready = updates.installState as? UpdateInstall.Ready ?: return
        if (!ready.file.isFile || ready.file.length() != release.asset.bytes) {
            updates.forgetApk()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", ready.file)
            @Suppress("DEPRECATION")
            val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                .apply { clipData = ClipData.newRawUri("VenusStream APK", uri) }
            installResult.launch(intent)
        } catch (_: ActivityNotFoundException) {
            updates.reportInstallIssue("系统安装器不可用，可以从发布页手动安装。")
        } catch (_: SecurityException) {
            updates.reportInstallIssue("系统限制了安装，请检查设备的应用安装设置。")
        }
    }
    val installPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) launchInstaller()
        else updates.reportInstallIssue("请允许 VenusStream 安装应用后重试。")
    }
    AlertDialog(
        onDismissRequest = { updates.dismiss(release) },
        properties = DialogProperties(dismissOnBackPress = !downloading, dismissOnClickOutside = !downloading),
        title = { Text("发现新版本 ${release.version}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("当前版本 ${updates.currentVersion}")
                when (state) {
                    UpdateInstall.Available -> Text("下载完成后，在安卓系统界面确认安装。")
                    is UpdateInstall.Downloading -> {
                        Text(if (state.percent == 100) "正在校验 APK…" else "正在下载 · ${state.percent}%")
                        LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    is UpdateInstall.Ready -> Text(state.message.ifBlank { "APK 已下载并通过校验，可以安装。" })
                    is UpdateInstall.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error)
                }
                if (!downloading) {
                    TextButton({
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.page)))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, "找不到可以打开更新页面的应用。", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("GitHub 发布页") }
                }
            }
        },
        dismissButton = {
            TextButton({ if (downloading) updates.cancelDownload() else updates.dismiss(release) }) {
                Text(if (downloading) "取消下载" else "稍后")
            }
        },
        confirmButton = {
            TextButton({
                if (state is UpdateInstall.Ready) {
                    try {
                        if (context.packageManager.canRequestPackageInstalls()) launchInstaller()
                        else installPermission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${context.packageName}")))
                    } catch (_: ActivityNotFoundException) {
                        updates.reportInstallIssue("系统安装设置不可用，可以从发布页手动安装。")
                    } catch (_: SecurityException) {
                        updates.reportInstallIssue("设备管理策略限制了应用安装。")
                    }
                } else {
                    updates.download(release)
                }
            }, enabled = !downloading) {
                Text(when (state) {
                    is UpdateInstall.Ready -> "安装更新"
                    is UpdateInstall.Failed -> "重试"
                    else -> "下载更新"
                })
            }
        }
    )
}
