package com.controlMyPhone.network

import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class AppReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val releaseNotes: String
) {
    fun isNewerThan(installedVersionCode: Int): Boolean = versionCode > installedVersionCode
}

object AppUpdateManifest {
    const val WEBSITE_URL = "https://control.example.invalid"
    const val MANIFEST_URL = "$WEBSITE_URL/api/app/latest"

    fun parse(body: String): AppReleaseInfo? {
        val root = Json.parseToJsonElement(body).jsonObject
        val available = root["available"]?.jsonPrimitive?.booleanOrNull
        if (available == false) return null
        require(available == true) { "更新信息缺少发布状态" }

        val code = root["versionCode"]?.jsonPrimitive?.intOrNull
        require(code != null && code > 0) { "更新版本号无效" }
        val name = root["versionName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        require(name.isNotEmpty()) { "更新版本名称为空" }
        val url = root["downloadUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val uri = URI(url)
        require(
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals("control.example.invalid", ignoreCase = true) &&
                uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
                !uri.rawPath.isNullOrBlank() && uri.fragment == null
        ) { "更新下载地址无效" }

        return AppReleaseInfo(
            versionCode = code,
            versionName = name,
            downloadUrl = url,
            releaseNotes = root["releaseNotes"]?.jsonPrimitive?.contentOrNull.orEmpty()
        )
    }
}

class AppUpdateChecker {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    suspend fun latestRelease(): AppReleaseInfo? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(AppUpdateManifest.MANIFEST_URL)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("更新服务暂时不可用（${response.code}）")
            val body = response.body
            // 元数据不应携带 APK 或其他大文件，限制异常响应的内存占用。
            val text = body.charStream().use { reader ->
                val buffer = CharArray(65_537)
                var count = 0
                while (count < buffer.size) {
                    val read = reader.read(buffer, count, buffer.size - count)
                    if (read == -1) break
                    count += read
                }
                require(count <= 65_536) { "更新信息过大" }
                String(buffer, 0, count)
            }
            AppUpdateManifest.parse(text)
        }
    }
}
