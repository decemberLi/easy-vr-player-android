package space.vrplayer.cloud115

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import space.vrplayer.cloud115.models.FileItem115
import space.vrplayer.cloud115.models.FileListResponse
import space.vrplayer.cloud115.models.VideoUrl115
import space.vrplayer.cloud115.models.toJsonObjectList
import space.vrplayer.net.HttpClient
import java.net.URI

/**
 * 115 web-session API used by the player.
 *
 * These are the same web endpoints used by 115.com after a normal login. They
 * authenticate with the captured web session cookie, not the unavailable
 * OpenAPI application token.
 */
object DataManager115 {
    private const val TAG = "DataManager115"

    private const val WEB_BASE = "https://webapi.115.com"
    private const val FILES_URL = "$WEB_BASE/files"
    private const val VIDEO_URL = "$WEB_BASE/files/video"
    private const val DOWNLOAD_URL = "$WEB_BASE/files/download"

    /**
     * Verifies a candidate WebView cookie header without persisting it first.
     * This prevents the login screen from treating stale cookie names as a
     * successful login.
     */
    suspend fun validateWebSession(cookieHeader: String, userAgent: String?) =
        withContext(Dispatchers.IO) {
            require(TokenManager115.hasAuthCookies(cookieHeader)) {
                "115 登录未产生有效会话 Cookie"
            }
            val u = Uri.parse(FILES_URL).buildUpon()
                .appendQueryParameter("cid", "0")
                .appendQueryParameter("limit", "1")
                .appendQueryParameter("offset", "0")
                .appendQueryParameter("aid", "1")
                .appendQueryParameter("count_folders", "1")
                .appendQueryParameter("record_open_time", "1")
                .appendQueryParameter("cur", "1")
                .appendQueryParameter("show_dir", "1")
                .build()
            executeJson(webRequest(u.toString(), cookieHeader, userAgent).get().build(), "登录校验")
        }

    /** List children of [cid]. Pass null/empty for root. */
    suspend fun getFileList(cid: String?, limit: Int = 100, offset: Int = 0): FileListResponse =
        withContext(Dispatchers.IO) {
            ensureWebSession()
            val u = Uri.parse(FILES_URL).buildUpon()
                .appendQueryParameter("cid", cid.orEmpty().ifEmpty { "0" })
                .appendQueryParameter("limit", limit.toString())
                .appendQueryParameter("offset", offset.toString())
                .appendQueryParameter("aid", "1")
                .appendQueryParameter("count_folders", "1")
                .appendQueryParameter("record_open_time", "1")
                .appendQueryParameter("cur", "1")
                .appendQueryParameter("show_dir", "1")
                .build()

            val json = executeJson(webRequest(u.toString()).get().build(), "files")
            val data = json.optJSONObject("data")
            val arr = findArray(json, "data", "list", "files", "items")
                ?.toJsonObjectList()
                .orEmpty()
            val total = firstInt(json, "count", "total", "total_count")
                ?: data?.let { firstInt(it, "count", "total", "total_count") }
            FileListResponse(arr.map(FileItem115::fromJson), total)
        }

    /** Returns the multi-quality stream list (m3u8 / mp4) for a video. */
    suspend fun getVideoPlayUrls(pickCode: String): List<VideoUrl115> = withContext(Dispatchers.IO) {
        ensureWebSession()
        val u = Uri.parse(VIDEO_URL).buildUpon()
            .appendQueryParameter("pickcode", pickCode)
            .appendQueryParameter("share_id", "0")
            .appendQueryParameter("local", "0")
            .build()
        val json = executeJson(webRequest(u.toString()).get().build(), "video")
        parseVideoUrls(json).flatMap(::expandHlsVariants)
    }

    /**
     * Returns the original/direct download URL for [pickCode]. The web video
     * endpoint is preferred because it is not limited to the small-file web
     * download response; the legacy web download endpoint is a fallback.
     */
    suspend fun getFileDownloadUrl(pickCode: String): String? = withContext(Dispatchers.IO) {
        ensureWebSession()
        runCatching {
            val video = Uri.parse(VIDEO_URL).buildUpon()
                .appendQueryParameter("pickcode", pickCode)
                .appendQueryParameter("share_id", "0")
                .appendQueryParameter("local", "1")
                .build()
            val videoJson = executeJson(webRequest(video.toString()).get().build(), "video download")
            parseVideoUrls(videoJson).firstOrNull()?.url
                ?: findString(videoJson, "video_url", "download_url", "file_url", "file_url_302")
                ?.takeIf(::isHttpUrl)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: runCatching {
            val download = Uri.parse(DOWNLOAD_URL).buildUpon()
                .appendQueryParameter("pickcode", pickCode)
                .appendQueryParameter("dl", "0")
                .build()
            val json = executeJson(webRequest(download.toString()).get().build(), "download")
            findString(json, "file_url", "file_url_302", "url")
                ?.takeIf(::isHttpUrl)
        }.onFailure {
            Log.w(TAG, "web download URL unavailable", it)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun parseVideoUrls(json: JSONObject): List<VideoUrl115> {
        val value = findValue(
            json,
            "video_url",
            "video_url_list",
            "urls",
            "list",
            "file_url",
            "data",
        )
        return parseVideoValue(value)
            .filter { isHttpUrl(it.url) }
    }

    private fun expandHlsVariants(option: VideoUrl115): List<VideoUrl115> {
        if (!option.url.contains(".m3u8", ignoreCase = true)) return listOf(option)
        val playlist = runCatching {
            executeText(webRequest(option.url).get().build(), "HLS 播放列表")
        }.getOrNull() ?: return listOf(option)
        val variants = parseHlsVariants(option.url, playlist)
        return variants.ifEmpty { listOf(option) }
    }

    private fun parseHlsVariants(baseUrl: String, playlist: String): List<VideoUrl115> {
        val lines = playlist.lineSequence().map(String::trim).toList()
        return buildList {
            lines.forEachIndexed { index, line ->
                if (!line.startsWith("#EXT-X-STREAM-INF:")) return@forEachIndexed
                val attributes = parseHlsAttributes(line.substringAfter(':'))
                val variantLine = lines.drop(index + 1)
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: return@forEachIndexed
                val resolution = attributes["RESOLUTION"]?.split('x', limit = 2)
                val width = resolution?.getOrNull(0)?.toIntOrNull() ?: 0
                val height = resolution?.getOrNull(1)?.toIntOrNull() ?: 0
                val variantUrl = runCatching { URI(baseUrl).resolve(variantLine).toString() }
                    .getOrNull()
                    ?.takeIf(::isHttpUrl)
                    ?: return@forEachIndexed
                add(
                    VideoUrl115(
                        title = qualityTitle(height),
                        url = variantUrl,
                        width = width,
                        height = height,
                        definitionN = height,
                    ),
                )
            }
        }.distinctBy { it.url }
    }

    private fun parseHlsAttributes(value: String): Map<String, String> =
        value.split(',').mapNotNull { item ->
            val separator = item.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            item.substring(0, separator).trim() to item.substring(separator + 1).trim().trim('"')
        }.toMap()

    private fun qualityTitle(height: Int): String = when {
        height >= 2160 -> "4K"
        height >= 1440 -> "2K"
        height >= 1080 -> "1080P"
        height >= 720 -> "720P"
        height > 0 -> "${height}P"
        else -> "未知清晰度"
    }

    private fun parseVideoValue(value: Any?): List<VideoUrl115> = when (value) {
        is JSONArray -> buildList {
            for (i in 0 until value.length()) {
                addAll(parseVideoValue(value.opt(i)))
            }
        }
        is JSONObject -> {
            val directUrl = findString(value, "url", "file_url", "download_url", "video_url")
            if (directUrl != null) {
                listOf(VideoUrl115.fromJson(value, directUrl))
            } else {
                buildList {
                    val iterator = value.keys()
                    while (iterator.hasNext()) {
                        val key = iterator.next()
                        val nested = value.opt(key)
                        if (nested is String && isHttpUrl(nested)) {
                            add(VideoUrl115.original(nested).copy(title = key))
                        } else {
                            addAll(parseVideoValue(nested))
                        }
                    }
                }
            }
        }
        is String -> listOf(VideoUrl115.original(value))
        else -> emptyList()
    }

    private fun ensureWebSession() {
        check(TokenManager115.isLoggedIn) {
            "115 登录已失效，请重新在 App 内登录"
        }
    }

    private fun webRequest(
        url: String,
        cookieHeader: String? = TokenManager115.webCookieHeader,
        userAgent: String? = TokenManager115.userAgent,
    ): Request.Builder {
        val cookie = cookieHeader
            ?: error("missing 115 web session")
        return Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("Referer", "https://115.com/")
            .apply {
                userAgent?.takeIf { it.isNotBlank() }?.let {
                    header("User-Agent", it)
                }
            }
    }

    private fun executeJson(request: Request, action: String): JSONObject {
        HttpClient.client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            require(response.isSuccessful) {
                "$action failed http=${response.code} body=${body.take(300)}"
            }
            val json = JSONObject(body)
            requireWebSuccess(json, action)
            return json
        }
    }

    private fun executeText(request: Request, action: String): String {
        HttpClient.client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            require(response.isSuccessful) {
                "$action failed http=${response.code}"
            }
            return body
        }
    }

    private fun requireWebSuccess(json: JSONObject, action: String) {
        if (isSessionExpired(json)) {
            // Drop a stale session from older builds as soon as the server
            // rejects it, so the next 115 entry opens the login flow again.
            TokenManager115.clear()
        }
        when (val state = json.opt("state")) {
            is Boolean -> require(state) { "$action rejected: ${errorMessage(json)}" }
            is Number -> require(state.toInt() != 0) { "$action rejected: ${errorMessage(json)}" }
            is String -> require(state != "0" && !state.equals("false", ignoreCase = true)) {
                "$action rejected: ${errorMessage(json)}"
            }
        }
        val errno = json.optInt("errno", 0)
        require(errno == 0 || errno == 200) {
            "$action rejected errno=$errno: ${errorMessage(json)}"
        }
    }

    private fun isSessionExpired(json: JSONObject): Boolean =
        json.optInt("errno", 0) == SESSION_EXPIRED_ERRNO ||
            json.optInt("errNo", 0) == SESSION_EXPIRED_ERRNO

    private fun errorMessage(json: JSONObject): String =
        json.optString("error").ifEmpty {
            json.optString("message").ifEmpty { json.optString("msg", "unknown error") }
        }

    private const val SESSION_EXPIRED_ERRNO = 990001

    private fun findArray(json: JSONObject, vararg keys: String): JSONArray? {
        for (key in keys) {
            json.optJSONArray(key)?.let { return it }
            json.optJSONObject(key)?.let { nested ->
                findArray(nested, *keys.filterNot { it == key }.toTypedArray())?.let { return it }
            }
        }
        return null
    }

    private fun findString(json: JSONObject, vararg keys: String): String? {
        val wanted = keys.toSet()
        fun walk(value: Any?, depth: Int): String? {
            if (depth > 5) return null
            when (value) {
                is JSONObject -> {
                    for (key in wanted) {
                        val raw = value.opt(key)
                        if (raw is String) {
                            raw.takeIf { it.isNotBlank() }?.let { return it }
                        }
                    }
                    val iterator = value.keys()
                    while (iterator.hasNext()) {
                        walk(value.opt(iterator.next()), depth + 1)?.let { return it }
                    }
                }
                is JSONArray -> {
                    for (i in 0 until value.length()) {
                        walk(value.opt(i), depth + 1)?.let { return it }
                    }
                }
            }
            return null
        }
        return walk(json, 0)
    }

    private fun findValue(json: JSONObject, vararg keys: String): Any? {
        val wanted = keys.toSet()
        fun walk(value: Any?, depth: Int): Any? {
            if (depth > 5) return null
            when (value) {
                is JSONObject -> {
                    for (key in wanted) {
                        if (value.has(key) && !value.isNull(key)) return value.opt(key)
                    }
                    val iterator = value.keys()
                    while (iterator.hasNext()) {
                        walk(value.opt(iterator.next()), depth + 1)?.let { return it }
                    }
                }
                is JSONArray -> {
                    for (i in 0 until value.length()) {
                        walk(value.opt(i), depth + 1)?.let { return it }
                    }
                }
            }
            return null
        }
        return walk(json, 0)
    }

    private fun isHttpUrl(value: String): Boolean =
        value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true)

    private fun firstInt(json: JSONObject, vararg keys: String): Int? {
        for (key in keys) {
            if (json.has(key) && !json.isNull(key)) return json.optInt(key)
        }
        return null
    }
}
