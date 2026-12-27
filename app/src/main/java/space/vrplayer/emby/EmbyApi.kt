package space.vrplayer.emby

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import space.vrplayer.BuildConfig
import java.io.IOException
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
class EmbySession(
    val server: String,
    val username: String,
    val userId: String,
    val deviceId: String,
    val token: String,
)

private const val TICKS_PER_MS = 10_000L

@Serializable
class EmbyUserData(@SerialName("PlaybackPositionTicks") val positionTicks: Long = 0)

@Serializable
data class EmbyItem(
    @SerialName("Id") val id: String,
    @SerialName("Name") val name: String,
    @SerialName("IsFolder") val isFolder: Boolean = false,
    @SerialName("MediaType") val mediaType: String? = null,
    @SerialName("Type") val type: String? = null,
    @SerialName("IndexNumber") val index: Int? = null,
    @SerialName("UserData") val userData: EmbyUserData? = null,
    @SerialName("RunTimeTicks") val runtime: Long? = null,
) {
    fun resumeMs(sourceRuntime: Long?): Long {
        val position = userData?.positionTicks ?: return 0
        val end = sourceRuntime?.takeIf { it > 0 } ?: runtime
        if (position <= 0 || (end != null && end > 0 && position >= end)) return 0
        return position / TICKS_PER_MS
    }

    val folder get() = isFolder || type in folderTypes
    val video get() = mediaType == "Video" || type in videoTypes
    val title get() = if (type == "Episode" && index != null) "第 ${index} 集 · $name" else name

    companion object {
        private val folderTypes = setOf("CollectionFolder", "UserView", "Series", "Season", "BoxSet", "Folder")
        private val videoTypes = setOf("Movie", "Episode", "Video", "MusicVideo")
    }
}

data class EmbyPage(val items: List<EmbyItem>, val next: Int?)
data class EmbyStream(
    val name: String,
    val url: HttpUrl,
    val itemId: String,
    val sourceId: String,
    val playId: String,
    val runtime: Long?,
)

enum class EmbyEvent { Start, TimeUpdate, Pause, Unpause, Stop, Failed }

class EmbyError(message: String, val expired: Boolean = false) : IOException(message)

object EmbyApi {
    private const val PAGE_SIZE = 100
    private val json = Json { ignoreUnknownKeys = true }
    // Separate from the 115 client: no request logging, cookies or automatic login redirects.
    internal val http = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            if (!request.isHttps) {
                val route = chain.connection()!!.route()
                val address = route.socketAddress.address
                if (route.proxy.type() != Proxy.Type.DIRECT ||
                    !(address.isSiteLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress)
                ) throw EmbyError("仅局域网支持 HTTP，远程服务器请使用 HTTPS")
            }
            chain.proceed(request)
        }
        .build()

    fun serverUrl(input: String): HttpUrl {
        val url = input.trim().toHttpUrlOrNull()
        if (url == null || !input.trim().startsWith("${url.scheme}://", ignoreCase = true) ||
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null
        ) throw EmbyError("请输入服务器地址，例如 https://media.example.com，地址中不要包含账号或参数")
        val path = url.encodedPath.trimEnd('/')
        val base = if (path.endsWith("/emby", ignoreCase = true)) path else "$path/emby"
        return url.newBuilder().encodedPath("$base/").build()
    }

    suspend fun login(server: String, username: String, password: String, deviceId: String): EmbySession {
        val base = serverUrl(server)
        val body = buildJsonObject {
            put("Username", username.trim())
            put("Pw", password)
        }
        val request = Request.Builder()
            .url(base.resolve("Users/AuthenticateByName")!!)
            .header("X-Emby-Authorization", authorization(deviceId))
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val result = execute<LoginResponse>(request, login = true)
        if (result.token.isBlank() || result.user.id.isBlank()) throw EmbyError("服务器未返回有效登录信息")
        return EmbySession(base.toString(), username.trim(), result.user.id, deviceId, result.token)
    }

    suspend fun browse(session: EmbySession, parent: String?, start: Int = 0): EmbyPage {
        val url = session.endpoint("Users", session.userId, if (parent == null) "Views" else "Items")
        if (parent != null) {
            url.addQueryParameter("ParentId", parent)
                .addQueryParameter("EnableUserData", "true")
                .addQueryParameter("StartIndex", start.toString())
                .addQueryParameter("Limit", PAGE_SIZE.toString())
                .addQueryParameter("SortBy", "SortName")
                .addQueryParameter("SortOrder", "Ascending")
        }
        val result = execute<ItemsResponse>(session.request(url.build()).build())
        // StartIndex counts server records, including audio/photos omitted from our grid.
        val end = start + result.items.size
        val more = parent != null && result.items.isNotEmpty() &&
            (result.total?.let { end < it } ?: (result.items.size == PAGE_SIZE))
        return EmbyPage(result.items.filter { it.folder || it.video }, end.takeIf { more })
    }

    suspend fun streams(session: EmbySession, id: String): List<EmbyStream> {
        val url = session.endpoint("Items", id, "PlaybackInfo")
            .addQueryParameter("UserId", session.userId).build()
        val info = execute<PlaybackInfo>(session.request(url).build())
        val playId = info.playId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().replace("-", "")
        return info.sources.orEmpty().mapNotNull { source ->
            val sourceId = source.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val stream = session.endpoint("Videos", id, "stream")
                .addQueryParameter("Static", "true")
                .addQueryParameter("MediaSourceId", sourceId)
                .addQueryParameter("PlaySessionId", playId)
                .build()
            EmbyStream(
                source.name?.takeIf { it.isNotBlank() } ?: "原画 · $sourceId",
                stream, id, sourceId, playId, source.runtime,
            )
        }.ifEmpty { throw EmbyError("没有可直接播放的视频源，请检查服务器权限或媒体文件") }
    }

    // A final Stop must outlive the Activity and arrive before a quick replay reads its position.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val reportDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val reports = CoroutineScope(SupervisorJob() + reportDispatcher)
    private val reportHttp = http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()

    suspend fun latestItem(session: EmbySession, item: EmbyItem): EmbyItem {
        withContext(reportDispatcher) { /* Wait for pending check-ins. */ }
        val url = session.endpoint("Users", session.userId, "Items", item.id).build()
        return try {
            execute<EmbyItem>(session.request(url).build())
        } catch (e: EmbyError) {
            if (e.expired) throw e
            item
        } catch (_: IOException) {
            item
        } catch (_: SerializationException) {
            item
        }
    }

    fun report(
        session: EmbySession,
        stream: EmbyStream,
        event: EmbyEvent,
        positionMs: Long,
        paused: Boolean,
        canSeek: Boolean,
    ) = reports.launch {
        val url = session.endpoint("Sessions", "Playing")
        val body = buildJsonObject {
            put("ItemId", stream.itemId)
            put("MediaSourceId", stream.sourceId)
            put("PlaySessionId", stream.playId)
            put("PlayMethod", "DirectStream")
            put("PositionTicks", positionMs.coerceAtLeast(0) * TICKS_PER_MS)
            put("IsPaused", paused)
            put("CanSeek", canSeek)
            when (event) {
                EmbyEvent.Start -> Unit
                EmbyEvent.Stop, EmbyEvent.Failed -> {
                    url.addPathSegment("Stopped")
                    put("Failed", event == EmbyEvent.Failed)
                }
                else -> {
                    url.addPathSegment("Progress")
                    put("EventName", event.name)
                }
            }
        }
        val request = session.request(url.build())
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        try {
            reportHttp.newCall(request).execute().use { checkStatus(it.code, false) }
        } catch (_: IOException) {
            // Check-ins are best effort. A later update can still save the position.
        }
    }

    suspend fun logout(session: EmbySession) = withContext(reportDispatcher) {
        val request = session.request(session.endpoint("Sessions", "Logout").build())
            .post(ByteArray(0).toRequestBody()).build()
        http.newCall(request).execute().use { checkStatus(it.code, false) }
    }

    // Network interceptors run per hop. Never forward the token to a redirect target outside this server.
    fun mediaClient(session: EmbySession): OkHttpClient {
        val base = session.server.toHttpUrl()
        return http.newBuilder().followRedirects(true).followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val url = request.url
                val isServerVideo = url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
                    url.encodedPath.startsWith(base.encodedPath + "Videos/")
                chain.proceed(if (isServerVideo) request.newBuilder().authenticated(session).build() else request)
            }.build()
    }

    private fun EmbySession.endpoint(vararg parts: String) =
        server.toHttpUrl().newBuilder().apply { parts.forEach { addPathSegment(it) } }

    private fun EmbySession.request(url: HttpUrl) = Request.Builder().url(url).authenticated(this)

    private fun authorization(deviceId: String) =
        "Emby Client=\"VR Player\", Device=\"Android\", DeviceId=\"$deviceId\", Version=\"${BuildConfig.VERSION_NAME}\""

    private fun Request.Builder.authenticated(session: EmbySession) =
        header("X-Emby-Authorization", authorization(session.deviceId) + ", UserId=\"${session.userId}\"")
            .header("X-Emby-Token", session.token)

    private suspend inline fun <reified T> execute(request: Request, login: Boolean = false): T =
        withContext(Dispatchers.IO) {
            http.newCall(request).execute().use { response ->
                checkStatus(response.code, login)
                json.decodeFromString<T>(response.body!!.string())
            }
        }

    private fun checkStatus(code: Int, login: Boolean) {
        when (code) {
            in 200..299 -> Unit
            401 -> if (login) throw EmbyError("用户名或密码不正确") else throw EmbyError("登录已过期，请重新登录", true)
            403 -> throw EmbyError("访问被拒绝，请检查账号权限")
            in 300..399, 404 -> throw EmbyError("请检查 Emby 服务器地址和端口（HTTP $code）")
            else -> throw EmbyError("Emby 请求失败（HTTP $code）")
        }
    }

    @Serializable
    private class LoginResponse(@SerialName("User") val user: User, @SerialName("AccessToken") val token: String)

    @Serializable
    private class User(@SerialName("Id") val id: String)

    @Serializable
    private class ItemsResponse(
        @SerialName("Items") val items: List<EmbyItem>,
        @SerialName("TotalRecordCount") val total: Int? = null,
    )

    @Serializable
    private class PlaybackInfo(
        @SerialName("PlaySessionId") val playId: String? = null,
        @SerialName("MediaSources") val sources: List<Source>? = null,
    )

    @Serializable
    private class Source(
        @SerialName("Id") val id: String? = null,
        @SerialName("Name") val name: String? = null,
        @SerialName("RunTimeTicks") val runtime: Long? = null,
    )
}
