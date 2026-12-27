package space.vrplayer.emby

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/** Drivemby exposes the connected drives separately from its Emby library. */
fun HttpUrl.isDrivemby() = isHttps && (host == "drivemby.com" || host.endsWith(".drivemby.com") ||
    host == "drivemby.inch.red")

fun EmbySession.davRoot(): HttpUrl? = server.toHttpUrl().takeIf { it.isDrivemby() }?.resolve("../dav/")

data class DavEntry(val url: HttpUrl, val name: String, val folder: Boolean, val video: Boolean)

class DrivembyDav(val root: HttpUrl, username: String, password: String) {
    private val authorization = Credentials.basic(username, password, Charsets.UTF_8)

    // Network interceptors run on each hop. The signed CDN redirect must not receive Basic auth.
    private val client = EmbyApi.http.newBuilder().addNetworkInterceptor { chain ->
        val request = chain.request()
        val url = request.url
        chain.proceed(
            if (owns(url)) request.newBuilder().header("Authorization", authorization).build()
            else request.newBuilder().removeHeader("Authorization").build()
        )
    }.build()

    val mediaClient: OkHttpClient = client.newBuilder().followRedirects(true).followSslRedirects(false).build()

    private fun owns(url: HttpUrl): Boolean =
        url.scheme == root.scheme && url.host == root.host && url.port == root.port &&
            url.username.isEmpty() && url.password.isEmpty() && url.encodedPath.startsWith(root.encodedPath)

    suspend fun list(directory: HttpUrl): List<DavEntry> = withContext(Dispatchers.IO) {
        require(owns(directory) && directory.encodedPath.endsWith('/'))
        val request = Request.Builder().url(directory)
            .header("Depth", "1")
            .method("PROPFIND", PROPERTIES.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            when (response.code) {
                401 -> throw PasswordRequired()
                403 -> throw EmbyError("Drivemby 拒绝访问，请检查该来源的授权和账号权限")
                404 -> throw EmbyError("找不到此目录，请检查 Drivemby 的来源设置")
                200, 207 -> parse(directory, response.body!!.string())
                else -> throw EmbyError("文件浏览失败（HTTP ${response.code}）")
            }
        }
    }

    class PasswordRequired : Exception()

    private fun parse(directory: HttpUrl, xml: String): List<DavEntry> {
        // Parse characters only. WebDAV has no need for a DTD or external resources.
        require(!xml.contains("<!DOCTYPE", ignoreCase = true))
        val parser = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder()
        val document = parser.parse(InputSource(StringReader(xml)))
        require(document.documentElement.localName == "multistatus")
        val responses = document.getElementsByTagNameNS("DAV:", "response")
        val parent = directory.pathSegments.dropLast(1)
        val entries = mutableListOf<DavEntry>()
        for (i in 0 until responses.length) {
            val row = responses.item(i) as Element
            val href = row.property("href") ?: continue
            val url = directory.resolve(href) ?: continue
            if (!owns(url) || url.query != null || url.fragment != null) continue
            val parts = url.pathSegments.dropLastWhile { it.isEmpty() }
            // Depth 1 also returns the directory itself. Exclude it and any unrelated paths.
            if (parts.size != parent.size + 1 || parts.dropLast(1) != parent) continue
            val folder = url.encodedPath.endsWith('/') || row.getElementsByTagNameNS("DAV:", "collection").length > 0
            val child = if (folder && !url.encodedPath.endsWith('/')) url.newBuilder().addPathSegment("").build() else url
            val name = row.property("displayname") ?: parts.last()
            val video = !folder && (row.property("getcontenttype")?.startsWith("video/", true) == true ||
                parts.last().substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS)
            entries.add(DavEntry(child, name, folder, video))
        }
        return entries.distinctBy { it.url }.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
    }

    private fun Element.property(name: String): String? =
        getElementsByTagNameNS("DAV:", name).item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        const val PROPERTIES = """<d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:resourcetype/><d:getcontenttype/></d:prop></d:propfind>"""
        val VIDEO_EXTENSIONS = setOf(
            "mp4", "m4v", "mkv", "mov", "avi", "webm", "ts", "m2ts", "mts", "mpg", "mpeg", "flv", "wmv", "3gp", "m3u8",
        )
    }
}
