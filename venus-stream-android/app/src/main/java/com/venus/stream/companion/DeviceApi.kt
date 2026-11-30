package com.venus.stream.companion

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import androidx.core.net.toUri
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal data class DeviceBinding(val server: HttpUrl, val fingerprint: String, val token: String)

internal object BindingStore {
    private const val PREFS = "venus-device"
    private const val ALIAS = "venus-device-storage"

    fun read(context: Context): DeviceBinding? = runCatching {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("binding", null)
            ?: return null
        val bytes = Base64.decode(saved, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        val json = JSONObject(cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8))
        DeviceBinding(address(json.getString("server")), json.getString("fingerprint"), json.getString("token"))
    }.getOrNull()

    fun write(context: Context, binding: DeviceBinding) {
        val json = JSONObject().put("server", binding.server.toString())
            .put("fingerprint", binding.fingerprint).put("token", binding.token)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.iv + cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("binding", Base64.encodeToString(data, Base64.NO_WRAP)).commit()
        if (!saved) throw IOException("无法保存此设备的绑定。")
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { remove("binding") }
    }

    @Synchronized
    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
}

internal fun address(value: String): HttpUrl {
    val input = value.trim()
    val url = (if (input.contains("://")) input else "https://$input").toHttpUrlOrNull()
    val host = url?.host.orEmpty()
    val octets = host.split('.').mapNotNull(String::toIntOrNull)
    val privateIp = octets.size == 4 && octets.all { it in 0..255 } &&
        (octets[0] == 10 || octets[0] == 192 && octets[1] == 168 ||
            octets[0] == 172 && octets[1] in 16..31)
    if (url == null || !url.isHttps || !privateIp || url.encodedPath != "/" ||
        url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
        throw IOException("请填写电脑的局域网 IPv4 地址和端口。")
    }
    return if (url.port == 443 && !input.endsWith(":443") && !input.endsWith(":443/")) url.newBuilder().port(8091).build() else url
}

internal class ApiFailure(val status: Int, message: String) : IOException(message)

internal class DeviceApi(val binding: DeviceBinding) {
    private val server = binding.server
    val client: OkHttpClient

    init {
        val expected = binding.fingerprint
        require(expected.matches(Regex("[0-9a-f]{64}"))) { "服务器证书指纹无效。" }
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) {
                throw CertificateException("不接受客户端证书。")
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException("服务器未发送证书。")
                leaf.checkValidity()
                val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                if (expected != actual) throw CertificateException("服务器证书与绑定时不一致。")
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        client = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust)
            .hostnameVerifier { host, _ -> host == server.host }
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val current = chain.request()
                if (!matches(current.url)) throw IOException("媒体地址超出了已绑定的服务器。")
                val request = if (binding.token.isEmpty()) current else current.newBuilder()
                    .header("Authorization", "Bearer ${binding.token}").build()
                chain.proceed(request)
            }.build()
    }

    fun matches(url: HttpUrl): Boolean =
        url.isHttps && server.host == url.host && server.port == url.port

    fun url(path: String): HttpUrl {
        val url = server.resolve(path) ?: throw IOException("服务器返回了无效地址。")
        if (!matches(url)) throw IOException("服务器返回的地址与当前绑定不符。")
        return url
    }

    fun request(path: String, method: String = "GET", body: JSONObject? = null): String {
        val payload = body ?: if (method in setOf("POST", "PUT", "PATCH")) JSONObject() else null
        val request = Request.Builder().url(url(path)).method(method,
            payload?.toString()?.toRequestBody("application/json; charset=UTF-8".toMediaType())).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val detail = runCatching { JSONObject(response.peekBody(8192).string()).optString("detail") }.getOrNull()
                throw ApiFailure(response.code, detail?.takeIf { it.isNotBlank() } ?: when (response.code) {
                    401 -> "设备未授权，可能已解除绑定。"
                    403 -> "当前设备无权执行此操作。"
                    404 -> "找不到所请求的媒体。"
                    else -> "服务器暂时无法处理请求（${response.code}）。"
                })
            }
            val source = response.body?.source() ?: return ""
            if (source.request(8L * 1024 * 1024 + 1)) throw IOException("服务器返回的数据过大。")
            return source.readUtf8()
        }
    }

    fun json(path: String, method: String = "GET", body: JSONObject? = null) =
        JSONObject(request(path, method, body))

    fun bytes(path: String): ByteArray? = client.newCall(Request.Builder().url(url(path)).build()).execute().use {
        val source = it.body?.source() ?: return null
        if (!it.isSuccessful || !it.header("Content-Type").orEmpty().startsWith("image/") ||
            source.request(2L * 1024 * 1024 + 1)) return null
        source.readByteArray()
    }

    companion object {
        @Volatile private var nativeAudio: DeviceApi? = null

        internal fun setAudio(api: DeviceApi?) { nativeAudio = api }

        @JvmStatic
        fun audioCall(request: Request): Call =
            (nativeAudio?.takeIf { it.matches(request.url) }?.client ?: ServerConnection.HTTP).newCall(request)

        internal fun boundAudio(request: String?): DeviceApi? =
            request?.toHttpUrlOrNull()?.let { url -> nativeAudio?.takeIf { it.matches(url) } }

        fun pair(link: String, name: String): DeviceBinding {
            val uri = link.trim().toUri()
            if (uri.scheme != "venusstream" || uri.host != "pair" || !uri.path.isNullOrEmpty()) {
                throw IOException("请扫描电脑上的 VenusStream 配对二维码，或粘贴配对链接。")
            }
            val server = address(uri.getQueryParameter("server").orEmpty())
            val fingerprint = uri.getQueryParameter("fingerprint").orEmpty()
            val code = uri.getQueryParameter("code").orEmpty()
            if (!fingerprint.matches(Regex("[0-9a-f]{64}")) || !code.matches(Regex("[A-Za-z0-9_-]{43}"))) {
                throw IOException("配对链接不完整，请在电脑上重新生成。")
            }
            val empty = DeviceBinding(server, fingerprint, "")
            val response = DeviceApi(empty).json("/api/app/pair", "POST", JSONObject().put("code", code).put("name", name))
            val token = response.getString("token")
            if (!token.matches(Regex("[A-Za-z0-9_-]{43}"))) throw IOException("服务器未返回有效设备凭证。")
            return empty.copy(token = token)
        }
    }
}

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

internal fun JSONObject.nullableLong(key: String): Long? = if (isNull(key)) null else optLong(key)
internal fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)
