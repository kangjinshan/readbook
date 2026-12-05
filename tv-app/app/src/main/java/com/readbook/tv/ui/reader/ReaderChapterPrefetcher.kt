package com.readbook.tv.ui.reader

import com.readbook.tv.data.model.Chapter
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 章节预加载与多图章节首屏优化辅助逻辑。
 * - 选出下一章及前方首个大章节（如绘本正文），在浏览前言时提前缓存 HTML、字体与插图。
 * - 对多图章节延迟非首屏 `<img>` 的立即加载，避免 30~80+ 张图同时阻塞第 1 页显示。
 */
object ReaderChapterPrefetcher {
    private const val HEAVY_CHAPTER_MIN_PAGES = 8
    private const val MAX_PREFETCH_CHAPTERS = 3

    private val imgTagRegex = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val srcAttrRegex = Regex("(?<![\\w-])src\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE)
    private val cssUrlRegex = Regex("url\\(\\s*(?:[\"']([^\"')]+)[\"']|([^)'\"\\s]+))\\s*\\)", RegexOption.IGNORE_CASE)
    private val fontExtRegex = Regex("\\.(?:ttf|otf|woff2?)(?:[?#].*)?$", RegexOption.IGNORE_CASE)
    private val imageExtRegex = Regex("\\.(?:jpe?g|png|gif|webp|svg)(?:[?#].*)?$", RegexOption.IGNORE_CASE)

    /**
     * 返回待后台预取的章节列表（按优先级去重）：
     * 1. 紧邻的下一章
     * 2. 前方首个大章节（页数 >= 8，通常为绘本正式正文）
     * 3. 紧邻的下两章
     */
    fun selectChaptersToPrefetch(chapters: List<Chapter>, currentChapterIndex: Int): List<Chapter> {
        if (chapters.isEmpty()) return emptyList()
        val pos = chapters.indexOfFirst { it.chapterIndex == currentChapterIndex }
        if (pos < 0) return emptyList()

        val result = LinkedHashMap<Int, Chapter>()
        fun add(ch: Chapter?) {
            if (ch != null && ch.chapterIndex != currentChapterIndex && result.size < MAX_PREFETCH_CHAPTERS) {
                result.putIfAbsent(ch.chapterIndex, ch)
            }
        }

        add(chapters.getOrNull(pos + 1))
        val nextHeavy = chapters.subList(pos + 1, chapters.size)
            .firstOrNull { it.pageCount >= HEAVY_CHAPTER_MIN_PAGES }
        add(nextHeavy)
        add(chapters.getOrNull(pos + 2))
        return result.values.toList()
    }

    /**
     * 从章节 HTML 与 CSS 中提取同源 `/storage/parsed/` 静态资源地址。
     * 字体排在最前（阻塞排版），插图按文档顺序排在后面并自动去重。
     */
    fun extractAssetUrls(
        baseUrl: String,
        html: String?,
        cssTexts: List<String>,
        allowedBaseUrl: String
    ): List<String> {
        val parsedBase = baseUrl.toHttpUrlOrNull() ?: return emptyList()
        val normalizedAllowed = if (allowedBaseUrl.endsWith("/")) allowedBaseUrl else "$allowedBaseUrl/"
        val normalizedBase = parsedBase.toString().let { if (it.endsWith("/")) it else "$it/" }
        val fonts = LinkedHashSet<String>()
        val images = LinkedHashSet<String>()

        fun resolveSafe(rawRef: String): String? {
            val trimmed = rawRef.trim()
            if (trimmed.isEmpty() ||
                trimmed.startsWith("data:", ignoreCase = true) ||
                trimmed.startsWith("javascript:", ignoreCase = true) ||
                trimmed.startsWith("#")
            ) {
                return null
            }
            val resolved = parsedBase.resolve(trimmed)?.toString() ?: return null
            if (!resolved.startsWith(normalizedAllowed) ||
                !resolved.startsWith(normalizedBase) ||
                !resolved.contains("/storage/parsed/")
            ) {
                return null
            }
            return resolved
        }

        for (css in cssTexts) {
            for (match in cssUrlRegex.findAll(css)) {
                val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }
                val resolved = resolveSafe(raw) ?: continue
                when {
                    fontExtRegex.containsMatchIn(resolved) -> fonts.add(resolved)
                    imageExtRegex.containsMatchIn(resolved) -> images.add(resolved)
                }
            }
        }

        if (!html.isNullOrBlank()) {
            for (tagMatch in imgTagRegex.findAll(html)) {
                val srcMatch = srcAttrRegex.find(tagMatch.value) ?: continue
                val resolved = resolveSafe(srcMatch.groupValues[2]) ?: continue
                images.add(resolved)
            }
        }

        return fonts.toList() + images.toList()
    }

    /**
     * 当章节包含超过 [threshold] 张图片时，将 `<img src="...">` 改写为
     * `data-readbook-src="..." decoding="async"`，由 `reader-pagination.js` 按可见屏按需加载。
     * 不会改动原始章节 HTML 哈希（哈希已在构建 WebView 文档前计算）。
     */
    fun deferImagesInHtml(html: String, threshold: Int = 4): String {
        if (html.isEmpty()) return html
        val matches = imgTagRegex.findAll(html).toList()
        if (matches.size <= threshold) return html

        return imgTagRegex.replace(html) { tagMatch ->
            val tag = tagMatch.value
            if (tag.contains("data-readbook-src", ignoreCase = true)) return@replace tag
            srcAttrRegex.replace(tag) { attrMatch ->
                val quote = attrMatch.groupValues[1]
                val value = attrMatch.groupValues[2].trim()
                if (value.isEmpty() || value.startsWith("data:", ignoreCase = true)) {
                    attrMatch.value
                } else {
                    val decodingAttr = if (tag.contains("decoding=", ignoreCase = true)) "" else " decoding=\"async\""
                    "data-readbook-src=$quote$value$quote$decodingAttr"
                }
            }
        }
    }

    fun guessMimeType(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "image/jpeg"
            clean.endsWith(".png") -> "image/png"
            clean.endsWith(".gif") -> "image/gif"
            clean.endsWith(".webp") -> "image/webp"
            clean.endsWith(".svg") -> "image/svg+xml"
            clean.endsWith(".ttf") -> "font/ttf"
            clean.endsWith(".otf") -> "font/otf"
            clean.endsWith(".woff") -> "font/woff"
            clean.endsWith(".woff2") -> "font/woff2"
            clean.endsWith(".css") -> "text/css"
            else -> "application/octet-stream"
        }
    }
}
