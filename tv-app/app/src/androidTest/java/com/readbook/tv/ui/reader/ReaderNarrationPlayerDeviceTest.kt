package com.readbook.tv.ui.reader

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.readbook.tv.BuildConfig
import com.readbook.tv.R
import com.readbook.tv.ReadBookApp
import com.readbook.tv.data.api.BookNarrationData
import com.readbook.tv.data.api.NarrationChapter
import com.readbook.tv.data.api.NarrationCue
import com.readbook.tv.data.model.Book
import com.readbook.tv.data.model.Chapter
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ReaderNarrationPlayerDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app get() = context.applicationContext as ReadBookApp
    private fun silence(): File {
        val size=8000*2*6
        val b=ByteBuffer.allocate(size+44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(size+36).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(size)
        return File.createTempFile("narration-silent-", ".wav", context.cacheDir).also { it.writeBytes(b.array()) }
    }
    private fun await(check: () -> Boolean) {
        val end=SystemClock.uptimeMillis()+6000
        while(SystemClock.uptimeMillis()<end) { if(check())return;Thread.sleep(25) }
        fail("Narration player did not reach expected state")
    }
    private fun js(scenario: ActivityScenario<ReaderActivity>, script: String): String {
        val latch = CountDownLatch(1)
        var result = "null"
        scenario.onActivity {
            it.findViewById<WebView>(R.id.chapterWebView).evaluateJavascript(script) { value ->
                result = value
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        return result
    }
    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        Thread.sleep(250)
        File(app.getExternalFilesDir(null), "$name.png").outputStream().use {
            instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
    @Test fun rapidPageChangesPlayOnlyLatestRangeAndStopAtItsEnd() {
        val file=silence(); val states=CopyOnWriteArrayList<ReaderNarrationPlayer.State>()
        val player=ReaderNarrationPlayer(context) { states.add(it) }
        try {
            for(i in 0..15)player.play(file,NarrationRange(i*70L,i*70L+600))
            player.play(file,NarrationRange(3000,3900))
            await { states.contains(ReaderNarrationPlayer.State.PLAYING) }
            Thread.sleep(150)
            assertTrue(player.positionMs in 3000..3900)
            await { states.contains(ReaderNarrationPlayer.State.COMPLETE) }
            assertTrue(player.positionMs in 3900..4100)
            assertFalse(states.contains(ReaderNarrationPlayer.State.ERROR))
        } finally {
            val start=SystemClock.uptimeMillis();player.close()
            assertTrue("Teardown blocked the caller",SystemClock.uptimeMillis()-start<150)
            file.delete()
        }
    }
    @Test fun stopDuringPreparationCannotPlayALatePage() {
        val file=silence();val states=CopyOnWriteArrayList<ReaderNarrationPlayer.State>()
        val player=ReaderNarrationPlayer(context) { states.add(it) }
        try {
            player.play(file,NarrationRange(1000,4000));player.stop();Thread.sleep(700)
            assertFalse(states.contains(ReaderNarrationPlayer.State.PLAYING))
        } finally {player.close();file.delete()}
    }

    @Test fun cachedMp3SeekAdvancesMonotonicallyAcrossPageTurns() {
        val dir = File(context.cacheDir, "book-narration")
        val mp3 = dir.listFiles()?.firstOrNull { it.extension == "mp3" }
        org.junit.Assume.assumeNotNull(mp3)
        val states = CopyOnWriteArrayList<ReaderNarrationPlayer.State>()
        val positions = CopyOnWriteArrayList<Long>()
        val player = ReaderNarrationPlayer(context, { states.add(it) }, { positions.add(it) })
        try {
            player.play(mp3!!, NarrationRange(567150, 571000))
            await { states.contains(ReaderNarrationPlayer.State.PLAYING) }
            Thread.sleep(1800)
            val firstRun = positions.toList()
            assertTrue("Expected positions during first run", firstRun.size >= 10)
            for (i in 1 until firstRun.size) {
                assertTrue("First run regressed at $i: ${firstRun[i - 1]} -> ${firstRun[i]}", firstRun[i] >= firstRun[i - 1])
            }
            assertTrue("First run did not advance smoothly: ${firstRun.first()}..${firstRun.last()}", firstRun.last() - firstRun.first() in 1100..2000)
            positions.clear()
            states.clear()
            player.play(mp3, NarrationRange(597400, 601000))
            await { states.contains(ReaderNarrationPlayer.State.PLAYING) }
            Thread.sleep(1800)
            val secondRun = positions.toList()
            assertTrue("Expected positions during second run", secondRun.size >= 10)
            for (i in 1 until secondRun.size) {
                assertTrue("Second run regressed at $i: ${secondRun[i - 1]} -> ${secondRun[i]}", secondRun[i] >= secondRun[i - 1])
            }
            assertTrue("Second run did not advance smoothly: ${secondRun.first()}..${secondRun.last()}", secondRun.last() - secondRun.first() in 1100..2000)
        } finally {
            player.close()
        }
    }

    @Test fun webViewHighlightsActiveSentenceAndWordDuringNarration() {
        org.junit.Assume.assumeTrue(
            "Requires isolated device fixture build",
            BuildConfig.DEFAULT_BASE_URL == "http://127.0.0.1:8896/"
        )
        val id = 90019L
        val html = "<p>\"My name is Nate the Great,\" he said. I work alone on Mr. Fang's big case!</p>" +
            "<p>I left a short note for my mother and stepped into the morning rain.</p>"
        runBlocking {
            app.database.bookDao().insertBook(Book(id, "Nate the Great QA", null, null, 1, 1, downloaded = true))
            app.database.chapterDao().insertChapters(listOf(Chapter(
                id, id, 0, "Chapter 1", 1, 1,
                content = "My name is Nate the Great.",
                renderMode = "webview",
                renderBaseUrl = "http://127.0.0.1/",
                renderHtml = html,
                downloaded = true
            )))
        }
        try {
        ActivityScenario.launch<ReaderActivity>(
            Intent(app, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, id)
                .putExtra(ReaderActivity.EXTRA_BOOK_TITLE, "Nate the Great")
                .putExtra(ReaderActivity.EXTRA_TOTAL_PAGES, 1)
        ).use { scenario ->
            val deadline = SystemClock.uptimeMillis() + 12000
            while (SystemClock.uptimeMillis() < deadline) {
                var ready = false
                scenario.onActivity { ready = it.findViewById<View>(R.id.loadingIndicator).visibility != View.VISIBLE }
                if (ready && js(scenario, "!!document.querySelector('[data-narration-word]')") == "true") break
                Thread.sleep(60)
            }

            val pageJson = JSONObject(js(scenario, "window.__readbookNarrationPage()"))
            val sentences = pageJson.getJSONArray("sentences")
            assertEquals(3, sentences.length())
            // "Mr." must stay inside sentence 1 rather than breaking it into two sentences.
            val secondSentenceWords = sentences.getJSONObject(1).getJSONArray("words")
            assertEquals(8, secondSentenceWords.length())

            // Feed a synthetic word-level timeline into ReaderActivity and verify live highlight rendering.
            val allWords = pageJson.getJSONArray("words")
            val cues = (0 until allWords.length()).map { idx ->
                val pair = allWords.getJSONArray(idx)
                NarrationCue(pair.getInt(1), 1000L + idx * 350L, 1000L + idx * 350L + 300L)
            }
            val narrationData = BookNarrationData(
                available = true,
                schemaVersion = 1,
                bookId = id,
                audioUrl = "api/tv/books/$id/narration/audio/" + "a".repeat(64),
                audioSha256 = "a".repeat(64),
                durationMs = 30000L,
                chapters = listOf(NarrationChapter(0, ReaderNarrationTimeline.sourceHash(html), cues, emptyList()))
            )
            val parsedSentences = (0 until sentences.length()).map { i ->
                val obj = sentences.getJSONObject(i)
                val pairs = obj.getJSONArray("words")
                NarrationSentence(obj.getInt("id"), (0 until pairs.length()).map { j ->
                    val pair = pairs.getJSONArray(j)
                    NarrationKey(pair.getInt(0), pair.getInt(1))
                })
            }
            val parsedWords = (0 until allWords.length()).map { i ->
                val pair = allWords.getJSONArray(i)
                NarrationKey(pair.getInt(0), pair.getInt(1))
            }
            val timeline = ReaderNarrationTimeline.pageTimeline(
                narrationData,
                NarrationPage(parsedWords, emptyList(), parsedSentences),
                mapOf(0 to ReaderNarrationTimeline.sourceHash(html))
            )!!

            scenario.onActivity { activity ->
                val timelineField = ReaderActivity::class.java.getDeclaredField("narrationTimeline").apply { isAccessible = true }
                timelineField.set(activity, timeline)
                val update = ReaderActivity::class.java.getDeclaredMethod("updateNarrationHighlight", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                // Word index 4 ("Great") inside sentence 0
                update.invoke(activity, 1000L + 4 * 350L + 50L)
            }
            val counts = JSONObject(js(scenario, """(function(){
                var s = document.querySelectorAll('.readbook-narration-sentence-box');
                var w = document.querySelectorAll('.readbook-narration-word-box');
                return {s: s.length, w: w.length, sWidth: s[0] ? s[0].getBoundingClientRect().width : 0, wWidth: w[0] ? w[0].getBoundingClientRect().width : 0};
            })()"""))
            assertTrue("Expected sentence highlight box", counts.getInt("s") >= 1)
            assertEquals("Expected single active word box", 1, counts.getInt("w"))
            assertTrue("Sentence highlight should span wider than single word", counts.getDouble("sWidth") > counts.getDouble("wWidth") * 2.0)
            screenshot("narration-highlight-active")

            // Advance into sentence 1 (covering "Mr. Fang's") and confirm highlight moves.
            scenario.onActivity { activity ->
                val update = ReaderActivity::class.java.getDeclaredMethod("updateNarrationHighlight", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                update.invoke(activity, 1000L + 12 * 350L + 50L)
            }
            val pausedCheck = JSONObject(js(scenario, """(function(){
                return {
                    s: document.querySelectorAll('.readbook-narration-sentence-box').length,
                    w: document.querySelectorAll('.readbook-narration-word-box').length,
                    paused: document.getElementById('readbook-narration-overlay').classList.contains('is-paused')
                };
            })()"""))
            assertTrue(pausedCheck.getInt("s") >= 1)
            assertEquals(1, pausedCheck.getInt("w"))
            assertFalse(pausedCheck.getBoolean("paused"))
            screenshot("narration-highlight-sentence2")

            // Clearing removes all highlight boxes cleanly.
            scenario.onActivity { activity ->
                ReaderActivity::class.java.getDeclaredMethod("clearNarrationHighlight").apply { isAccessible = true }.invoke(activity)
            }
            val cleared = JSONObject(js(scenario, """(function(){
                return {
                    s: document.querySelectorAll('.readbook-narration-sentence-box').length,
                    w: document.querySelectorAll('.readbook-narration-word-box').length
                };
            })()"""))
            assertEquals(0, cleared.getInt("s"))
            assertEquals(0, cleared.getInt("w"))
        }
        } finally {
            runBlocking {
                app.database.chapterDao().deleteChaptersByBookId(id)
                app.database.bookDao().deleteBookById(id)
            }
        }
    }
}
