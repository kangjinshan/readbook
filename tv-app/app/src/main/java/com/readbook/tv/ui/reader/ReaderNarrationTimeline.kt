package com.readbook.tv.ui.reader

import com.readbook.tv.data.api.BookNarrationData
import java.net.URI
import java.security.MessageDigest

data class NarrationKey(val chapterIndex: Int, val index: Int)
data class NarrationPage(val words: List<NarrationKey>, val images: List<NarrationKey>)
data class NarrationRange(val startMs: Long, val endMs: Long)

object ReaderNarrationTimeline {
    fun sourceHash(html: String): String = MessageDigest.getInstance("SHA-256")
        .digest(html.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun audioUrl(baseUrl: String, bookId: Long, data: BookNarrationData): String? {
        val hash = data.audioSha256 ?: return null
        if (!data.available || data.bookId != bookId || data.schemaVersion != 1 ||
            !Regex("[a-f0-9]{64}").matches(hash)) return null
        val expected = "api/tv/books/$bookId/narration/audio/$hash"
        if (data.audioUrl != expected) return null
        return runCatching { URI(baseUrl).resolve(expected).toString() }.getOrNull()
    }

    fun range(data: BookNarrationData, page: NarrationPage, sourceHashes: Map<Int, String>): NarrationRange? {
        if (!data.available || data.durationMs <= 0) return null
        val words = page.words.groupBy({ it.chapterIndex }, { it.index }).mapValues { it.value.toSet() }
        val images = page.images.groupBy({ it.chapterIndex }, { it.index }).mapValues { it.value.toSet() }
        val all = mutableListOf<NarrationRange>()
        val selected = mutableListOf<NarrationRange>()
        data.chapters.forEach chapterLoop@ { chapter ->
            val expectedHash = sourceHashes[chapter.chapterIndex] ?: return@chapterLoop
            if (expectedHash != chapter.sourceSha256) return@chapterLoop
            chapter.cues.forEach cueLoop@ { cue ->
                if (cue.startMs < 0 || cue.endMs <= cue.startMs || cue.endMs > data.durationMs) return@cueLoop
                val range = NarrationRange(cue.startMs, cue.endMs); all.add(range)
                if (words[chapter.chapterIndex]?.contains(cue.wordIndex) == true) selected.add(range)
            }
            chapter.imageCues.forEach { cue ->
                if (cue.startMs >= 0 && cue.endMs > cue.startMs && cue.endMs <= data.durationMs &&
                    images[chapter.chapterIndex]?.contains(cue.imageIndex) == true) selected.add(NarrationRange(cue.startMs, cue.endMs))
            }
        }
        if (selected.isEmpty()) return null
        val first = selected.minOf { it.startMs }; val last = selected.maxOf { it.endMs }
        if (last - first > 300_000) return null
        val previousEnd = all.filter { it.endMs <= first }.maxOfOrNull { it.endMs } ?: 0
        val nextStart = all.filter { it.startMs >= last }.minOfOrNull { it.startMs } ?: data.durationMs
        return NarrationRange(maxOf(0, first - 80, previousEnd), minOf(data.durationMs, last + 120, nextStart))
    }
}
