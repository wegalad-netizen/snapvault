package com.vidgrab.app.data

enum class Platform(val label: String) {
    YOUTUBE("YouTube"),
    TIKTOK("TikTok"),
    FACEBOOK("Facebook"),
    UNKNOWN("Unknown")
}

data class FormatOption(
    val id: String,
    val label: String,
    /** "Video", "Audio" or "Video + Audio" */
    val kind: String,
    val container: String,
    val url: String? = null,
    val videoUrl: String? = null,
    val audioUrl: String? = null,
    val sizeBytes: Long? = null,
    val headers: Map<String, String> = emptyMap(),
    val videoHeaders: Map<String, String> = emptyMap(),
    val audioHeaders: Map<String, String> = emptyMap(),
    /** Extra mirror URLs to try if the primary one fails (e.g. TikTok CDN mirrors). */
    val fallbackUrls: List<String> = emptyList()
) {
    val isCombined: Boolean get() = videoUrl != null && audioUrl != null
}

data class VideoInfo(
    val platform: Platform,
    val title: String,
    val author: String? = null,
    val durationSeconds: Long? = null,
    val thumbnailUrl: String? = null,
    val sourceUrl: String,
    val formats: List<FormatOption>
)

data class HistoryItem(
    val id: Long = 0,
    val platform: Platform,
    val title: String,
    val sourceUrl: String,
    val formatLabel: String,
    val fileName: String,
    val fileUri: String? = null,
    val thumbnailUrl: String? = null,
    val downloadedAt: Long = System.currentTimeMillis()
)

fun formatSize(bytes: Long?): String {
    if (bytes == null || bytes <= 0) return "Unknown size"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> "%.2f GB".format(gb)
        mb >= 1.0 -> "%.1f MB".format(mb)
        kb >= 1.0 -> "%.1f KB".format(kb)
        else -> "$bytes B"
    }
}

fun formatDuration(totalSeconds: Long?): String {
    if (totalSeconds == null || totalSeconds <= 0) return ""
    val m = totalSeconds / 60
    val s = totalSeconds % 60
    val h = m / 60
    val mm = m % 60
    return if (h > 0) "%d:%02d:%02d".format(h, mm, s) else "%d:%02d".format(mm, s)
}

fun sanitizeFileName(raw: String, maxLength: Int = 80): String {
    val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_")
        .replace(Regex("\\s+"), " ")
        .trim().trim('.', ' ')
    if (cleaned.isBlank()) return "video"
    return if (cleaned.length > maxLength) cleaned.substring(0, maxLength).trim() else cleaned
}
