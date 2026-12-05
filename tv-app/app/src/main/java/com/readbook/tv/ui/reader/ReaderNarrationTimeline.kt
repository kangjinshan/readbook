package com.readbook.tv.ui.reader

import com.readbook.tv.data.api.BookNarrationData
import java.net.URI
import java.security.MessageDigest

data class NarrationKey(val chapterIndex: Int, val index: Int)
data class NarrationSentence(val id: Int, val words: List<NarrationKey>)
data class NarrationPage(
    val words: List<NarrationKey>,
    val images: List<NarrationKey>,
    val sentences: List<NarrationSentence> = emptyList()
)
data class NarrationRange(val startMs: Long, val endMs: Long)
data class NarrationWordSpan(
    val sentenceId: Int,
    val words: List<NarrationKey>,
    val startMs: Long,
    val endMs: Long
)
data class NarrationSentenceSpan(
    val sentenceId: Int,
    val startMs: Long,
    val endMs: Long,
    val words: List<NarrationWordSpan>
)
data class NarrationImageSpan(val image: NarrationKey, val startMs: Long, val endMs: Long)
data class NarrationPageTimeline(
    val range: NarrationRange,
    val sentences: List<NarrationSentenceSpan>,
    val images: List<NarrationImageSpan>
)
data class NarrationHighlight(
    val sentenceId: Int? = null,
    val words: List<NarrationKey> = emptyList(),
    val image: NarrationKey? = null
)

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

    fun range(data: BookNarrationData, page: NarrationPage, sourceHashes: Map<Int, String>): NarrationRange? =
        pageTimeline(data, page, sourceHashes)?.range

    fun pageTimeline(
        data: BookNarrationData,
        page: NarrationPage,
        sourceHashes: Map<Int, String>
    ): NarrationPageTimeline? {
        if (!data.available || data.durationMs <= 0) return null
        val words = page.words.groupBy({ it.chapterIndex }, { it.index }).mapValues { it.value.toSet() }
        val images = page.images.groupBy({ it.chapterIndex }, { it.index }).mapValues { it.value.toSet() }
        val all = mutableListOf<NarrationRange>()
        val selected = mutableListOf<NarrationRange>()
        val wordCues = mutableMapOf<NarrationKey, NarrationRange>()
        val imageSpans = mutableListOf<NarrationImageSpan>()
        data.chapters.forEach chapterLoop@ { chapter ->
            val expectedHash = sourceHashes[chapter.chapterIndex] ?: return@chapterLoop
            if (expectedHash != chapter.sourceSha256) return@chapterLoop
            chapter.cues.forEach cueLoop@ { cue ->
                if (cue.startMs < 0 || cue.endMs <= cue.startMs || cue.endMs > data.durationMs) return@cueLoop
                val range = NarrationRange(cue.startMs, cue.endMs); all.add(range)
                if (words[chapter.chapterIndex]?.contains(cue.wordIndex) == true) {
                    selected.add(range)
                    wordCues[NarrationKey(chapter.chapterIndex, cue.wordIndex)] = range
                }
            }
            chapter.imageCues.forEach { cue ->
                if (cue.startMs >= 0 && cue.endMs > cue.startMs && cue.endMs <= data.durationMs &&
                    images[chapter.chapterIndex]?.contains(cue.imageIndex) == true) {
                    val range = NarrationRange(cue.startMs, cue.endMs)
                    selected.add(range)
                    imageSpans.add(NarrationImageSpan(NarrationKey(chapter.chapterIndex, cue.imageIndex), range.startMs, range.endMs))
                }
            }
        }
        if (selected.isEmpty()) return null
        val first = selected.minOf { it.startMs }; val last = selected.maxOf { it.endMs }
        if (last - first > 300_000) return null
        val previousEnd = all.filter { it.endMs <= first }.maxOfOrNull { it.endMs } ?: 0
        val nextStart = all.filter { it.startMs >= last }.minOfOrNull { it.startMs } ?: data.durationMs
        val pageRange = NarrationRange(maxOf(0, first - 80, previousEnd), minOf(data.durationMs, last + 120, nextStart))

        val rawSentences = if (page.sentences.isNotEmpty()) {
            page.sentences
        } else if (page.words.isNotEmpty()) {
            listOf(NarrationSentence(0, page.words))
        } else {
            emptyList()
        }

        val sentenceSpans = rawSentences.mapNotNull { sentence ->
            val groupedWords = mutableListOf<NarrationWordSpan>()
            sentence.words.forEach { key ->
                val cue = wordCues[key] ?: return@forEach
                val prev = groupedWords.lastOrNull()
                // Split drop-caps (e.g. <span>M</span>y) share identical timestamps and highlight together.
                if (prev != null && prev.startMs == cue.startMs && prev.endMs == cue.endMs) {
                    groupedWords[groupedWords.lastIndex] = prev.copy(words = prev.words + key)
                } else {
                    groupedWords.add(NarrationWordSpan(sentence.id, listOf(key), cue.startMs, cue.endMs))
                }
            }
            if (groupedWords.isEmpty()) return@mapNotNull null
            val sortedWords = groupedWords.sortedWith(compareBy<NarrationWordSpan> { it.startMs }.thenBy { it.endMs })
            NarrationSentenceSpan(
                sentenceId = sentence.id,
                startMs = sortedWords.minOf { it.startMs },
                endMs = sortedWords.maxOf { it.endMs },
                words = sortedWords
            )
        }.sortedWith(compareBy<NarrationSentenceSpan> { it.startMs }.thenBy { it.endMs })

        val sortedImages = imageSpans.sortedWith(compareBy<NarrationImageSpan> { it.startMs }.thenBy { it.endMs })
        return NarrationPageTimeline(pageRange, sentenceSpans, sortedImages)
    }

    /**
     * Resolve the active sentence and spoken word (or narrated illustration) for the current playback position.
     * Applies a small visual lead so highlight transitions feel synchronized with speech onset on TV audio output.
     */
    fun highlightAt(
        timeline: NarrationPageTimeline,
        positionMs: Long,
        leadMs: Long = 45L
    ): NarrationHighlight? {
        if (positionMs < timeline.range.startMs - 150L || positionMs > timeline.range.endMs + 250L) return null
        val t = positionMs + leadMs

        val activeSentence = findSentence(timeline.sentences, t)
        if (activeSentence != null) {
            val activeWord = findWord(activeSentence.words, t)
            return NarrationHighlight(
                sentenceId = activeSentence.sentenceId,
                words = activeWord?.words.orEmpty()
            )
        }

        val activeImage = timeline.images.firstOrNull { t in it.startMs..it.endMs }
            ?: timeline.images.lastOrNull { it.endMs < t && t - it.endMs <= 260L }
        if (activeImage != null) {
            return NarrationHighlight(image = activeImage.image)
        }
        return null
    }

    /**
     * Resolve the word to anchor word-selection when the user presses OK during active narration:
     * prefer the word that most recently finished playing, falling back to the word currently
     * being spoken if no word on the page has completed yet.
     */
    fun selectionAnchorWord(
        timeline: NarrationPageTimeline,
        positionMs: Long
    ): NarrationWordSpan? {
        if (positionMs < timeline.range.startMs - 150L || positionMs > timeline.range.endMs + 250L) return null
        val allWords = timeline.sentences.flatMap { it.words }
        if (allWords.isEmpty()) return null
        return allWords
            .filter { it.endMs <= positionMs }
            .maxWithOrNull(compareBy<NarrationWordSpan> { it.endMs }.thenBy { it.startMs })
            ?: allWords
                .filter { it.startMs <= positionMs }
                .maxWithOrNull(compareBy<NarrationWordSpan> { it.startMs }.thenBy { it.endMs })
    }

    private fun findSentence(sentences: List<NarrationSentenceSpan>, t: Long): NarrationSentenceSpan? {
        if (sentences.isEmpty()) return null
        sentences.firstOrNull { t in it.startMs..it.endMs }?.let { return it }

        // Bridge natural short pauses between adjacent sentences without leaving a blank flash.
        for (i in 0 until sentences.lastIndex) {
            val current = sentences[i]
            val next = sentences[i + 1]
            if (t > current.endMs && t < next.startMs) {
                val gap = next.startMs - current.endMs
                if (gap <= 950L) {
                    return if (t - current.endMs <= minOf(260L, gap / 2)) current else next
                }
                if (t - current.endMs <= 260L) return current
                if (next.startMs - t <= 200L) return next
                return null
            }
        }
        val first = sentences.first()
        if (t < first.startMs && first.startMs - t <= 220L) return first
        val last = sentences.last()
        if (t > last.endMs && t - last.endMs <= 260L) return last
        return null
    }

    private fun findWord(words: List<NarrationWordSpan>, t: Long): NarrationWordSpan? {
        if (words.isEmpty()) return null
        words.firstOrNull { t in it.startMs..it.endMs }?.let { return it }
        // Inside an active sentence, hold the just-spoken word through brief inter-word gaps (or unaligned word gaps).
        words.lastOrNull { it.startMs <= t }?.let { prev ->
            val next = words.firstOrNull { it.startMs > t }
            if (next != null && next.startMs - t <= 35L) return next
            if (t - prev.endMs <= 450L) return prev
        }
        val first = words.first()
        if (t < first.startMs && first.startMs - t <= 180L) return first
        return null
    }
}
