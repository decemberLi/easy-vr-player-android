package space.vrplayer.cloud115.models

import org.json.JSONObject

/** Single video stream variant returned by the web `/files/video` endpoint. */
data class VideoUrl115(
    val title: String,
    val url: String,
    val width: Int,
    val height: Int,
    /** Lower number = lower quality, 0 placeholder for "原画" sourced from /downurl */
    val definitionN: Int,
) {
    companion object {
        fun fromJson(o: JSONObject): VideoUrl115 = VideoUrl115(
            title = o.optStringOrNull("title", "definition_name", "quality") ?: "",
            url = urlFromJson(o),
            width = o.optInt("width", o.optInt("w", 0)),
            height = o.optInt("height", o.optInt("h", 0)),
            definitionN = o.optInt("definition_n", o.optInt("definition", 0)),
        )

        fun fromJson(o: JSONObject, resolvedUrl: String): VideoUrl115 = VideoUrl115(
            title = o.optStringOrNull("title", "definition_name", "quality") ?: "",
            url = resolvedUrl,
            width = o.optInt("width", o.optInt("w", 0)),
            height = o.optInt("height", o.optInt("h", 0)),
            definitionN = o.optInt("definition_n", o.optInt("definition", 0)),
        )

        private fun urlFromJson(o: JSONObject): String {
            val rawUrl = o.opt("url")
            if (rawUrl is String) return rawUrl
            if (rawUrl is JSONObject) return rawUrl.optString("url", "")
            val fileUrl = o.opt("file_url")
            return if (fileUrl is String) fileUrl else ""
        }

        /** Synthesize an entry for the raw download URL (= "原画"). */
        fun original(downloadUrl: String): VideoUrl115 = VideoUrl115(
            title = "原画",
            url = downloadUrl,
            width = 0,
            height = 0,
            definitionN = 0,
        )
    }
}
