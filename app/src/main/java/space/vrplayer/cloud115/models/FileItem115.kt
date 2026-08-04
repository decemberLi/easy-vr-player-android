package space.vrplayer.cloud115.models

import org.json.JSONArray
import org.json.JSONObject

/** A 115 file or folder. Mirrors iOS [FileItem]. */
data class FileItem115(
    val fid: String?,
    val pid: String?,
    /** "0" = folder, otherwise file */
    val fc: String?,
    /** File name */
    val fn: String?,
    /** Pick code, used for video play / download */
    val pc: String?,
    /** Lower-case extension hint, e.g. "mp4" */
    val ico: String?,
    val fileSize: Long?,
    val playLong: Int?,
    val thumb: String?,
) {
    val isFolder: Boolean get() = fc == "0"

    val isVideoFile: Boolean
        get() {
            val ext = (ico ?: fn?.substringAfterLast('.', ""))?.lowercase() ?: return false
            return ext in VIDEO_EXTENSIONS
        }

    companion object {
        private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "avi", "mkv", "wmv", "flv", "webm", "ts", "m2ts", "m4v")

        fun fromJson(o: JSONObject): FileItem115 = FileItem115(
            fid = o.optStringOrNull("fid", "file_id", "cid"),
            pid = o.optStringFlexible("pid", "parent_id", "p_id"),
            fc = o.optStringOrNull("fc") ?: if (o.optBooleanFlexible("is_dir", "is_folder")) "0" else null,
            fn = o.optStringOrNull("fn", "file_name", "name", "n"),
            pc = o.optStringOrNull("pc", "pick_code", "pickcode"),
            ico = o.optStringOrNull("ico", "extension", "suffix"),
            fileSize = o.optLongOrNull("fs", "file_size", "size"),
            playLong = o.optIntOrNull("play_long", "duration"),
            thumb = o.optStringOrNull("thumb", "thumb_url", "thumbnail"),
        )
    }
}

/** Result of the 115 web `/files` endpoint. */
data class FileListResponse(
    val items: List<FileItem115>,
    val totalCount: Int?,
)

internal fun JSONObject.optStringOrNull(vararg keys: String): String? {
    for (key in keys) {
        if (has(key) && !isNull(key)) {
            optString(key).takeIf { it.isNotBlank() }?.let { return it }
        }
    }
    return null
}

internal fun JSONObject.optStringFlexible(vararg keys: String): String? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        when (val v = get(key)) {
            is String -> v.takeIf { it.isNotBlank() }?.let { return it }
            is Number -> return v.toString()
        }
    }
    return null
}

internal fun JSONObject.optIntOrNull(vararg keys: String): Int? {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optInt(key)
    }
    return null
}

internal fun JSONObject.optLongOrNull(vararg keys: String): Long? {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optLong(key)
    }
    return null
}

internal fun JSONObject.optBooleanFlexible(vararg keys: String): Boolean {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        when (val value = get(key)) {
            is Boolean -> return value
            is Number -> return value.toInt() != 0
            is String -> return value == "1" || value.equals("true", ignoreCase = true)
        }
    }
    return false
}

internal fun JSONArray.toJsonObjectList(): List<JSONObject> {
    val out = ArrayList<JSONObject>(length())
    for (i in 0 until length()) {
        val item = optJSONObject(i)
        if (item != null) out.add(item)
    }
    return out
}
