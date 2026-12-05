package com.readbook.tv.ui.reader

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.webkit.WebView
import android.widget.TextView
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
    private fun ensureReadingPolicyUnrestricted() {
        app.preferenceManager.forbiddenStartTime = "00:00"
        app.preferenceManager.forbiddenEndTime = "00:00"
        app.readingControlCoordinator.handlePolicySynced()
        app.readingControlCoordinator.recheck()
    }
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
    private fun key(scenario: ActivityScenario<ReaderActivity>, code: Int) {
        scenario.onActivity {
            it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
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
        ensureReadingPolicyUnrestricted()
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

    @Test fun enteringWordSelectionPausesNarrationAndResumesOnlyAfterExiting() {
        org.junit.Assume.assumeTrue(
            "Requires isolated device fixture build",
            BuildConfig.DEFAULT_BASE_URL == "http://127.0.0.1:8896/"
        )
        ensureReadingPolicyUnrestricted()
        val id = 90020L
        val html = "<p>Harry apple river slow retry.</p>"
        val audioFile = silence()
        runBlocking {
            app.database.bookDao().insertBook(Book(id, "Narration Word Pause QA", null, null, 1, 1, downloaded = true))
            app.database.chapterDao().insertChapters(listOf(Chapter(
                id, id, 0, "Chapter 1", 1, 1,
                content = "Harry apple river slow retry.",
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
                    .putExtra(ReaderActivity.EXTRA_BOOK_TITLE, "Narration Word Pause QA")
                    .putExtra(ReaderActivity.EXTRA_TOTAL_PAGES, 1)
            ).use { scenario ->
                val stateField = ReaderActivity::class.java.getDeclaredField("narrationState").apply { isAccessible = true }
                val resumePosField = ReaderActivity::class.java.getDeclaredField("narrationResumePosition").apply { isAccessible = true }
                val selectingField = ReaderActivity::class.java.getDeclaredField("selectingWords").apply { isAccessible = true }
                val playerField = ReaderActivity::class.java.getDeclaredField("narrationPlayer").apply { isAccessible = true }
                val dataField = ReaderActivity::class.java.getDeclaredField("narrationData").apply { isAccessible = true }
                val fileField = ReaderActivity::class.java.getDeclaredField("narrationFile").apply { isAccessible = true }
                val playMethod = ReaderActivity::class.java.getDeclaredMethod("playCurrentNarration", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }

                await {
                    var ready = false
                    scenario.onActivity {
                        ready = it.findViewById<View>(R.id.loadingIndicator).visibility != View.VISIBLE &&
                            com.readbook.tv.service.SyncService.authorizedSessionBook.value == id
                    }
                    ready && js(scenario, "!!document.querySelector('[data-narration-word]')") == "true"
                }

                val pageJson = JSONObject(js(scenario, "window.__readbookNarrationPage()"))
                val allWords = pageJson.getJSONArray("words")
                val cues = (0 until allWords.length()).map { idx ->
                    val pair = allWords.getJSONArray(idx)
                    NarrationCue(pair.getInt(1), 500L + idx * 900L, 500L + idx * 900L + 800L)
                }
                val narrationData = BookNarrationData(
                    available = true,
                    schemaVersion = 1,
                    bookId = id,
                    audioUrl = "api/tv/books/$id/narration/audio/" + "b".repeat(64),
                    audioSha256 = "b".repeat(64),
                    durationMs = 6000L,
                    chapters = listOf(NarrationChapter(0, ReaderNarrationTimeline.sourceHash(html), cues, emptyList()))
                )
                scenario.onActivity { activity ->
                    dataField.set(activity, narrationData)
                    fileField.set(activity, audioFile)
                    playMethod.invoke(activity, true)
                }

                await {
                    var playingPastStart = false
                    scenario.onActivity { activity ->
                        val state = stateField.get(activity) as ReaderNarrationPlayer.State
                        val player = playerField.get(activity) as? ReaderNarrationPlayer
                        playingPastStart = state == ReaderNarrationPlayer.State.PLAYING && (player?.positionMs ?: 0L) >= 700L
                    }
                    playingPastStart
                }

                // Pressing OK enters word selection and immediately pauses narration.
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                var pausedPosition = 0L
                scenario.onActivity { activity ->
                    assertTrue(selectingField.getBoolean(activity))
                    assertEquals(ReaderNarrationPlayer.State.PAUSED, stateField.get(activity))
                    pausedPosition = (resumePosField.get(activity) as? Long) ?: -1L
                    assertTrue("Expected saved resume position >= 700, got $pausedPosition", pausedPosition >= 700L)
                }
                Thread.sleep(320)
                scenario.onActivity { activity ->
                    assertEquals(ReaderNarrationPlayer.State.PAUSED, stateField.get(activity))
                }

                // Moving and opening definition popup keeps narration paused at the same position.
                key(scenario, KeyEvent.KEYCODE_DPAD_RIGHT)
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                await {
                    var visible = false
                    scenario.onActivity { visible = it.findViewById<View>(R.id.wordLookupPanel).visibility == View.VISIBLE }
                    visible
                }
                scenario.onActivity { activity ->
                    assertEquals(ReaderNarrationPlayer.State.PAUSED, stateField.get(activity))
                    assertEquals(pausedPosition, resumePosField.get(activity))
                }

                // First Back dismisses popup while staying in word selection; narration stays paused.
                key(scenario, KeyEvent.KEYCODE_BACK)
                Thread.sleep(320)
                scenario.onActivity { activity ->
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.wordLookupPanel).visibility)
                    assertTrue(selectingField.getBoolean(activity))
                    assertEquals(ReaderNarrationPlayer.State.PAUSED, stateField.get(activity))
                }

                // Second Back exits word selection and resumes narration from the paused position.
                key(scenario, KeyEvent.KEYCODE_BACK)
                await {
                    var resumed = false
                    scenario.onActivity { activity ->
                        val state = stateField.get(activity) as ReaderNarrationPlayer.State
                        val player = playerField.get(activity) as? ReaderNarrationPlayer
                        resumed = !selectingField.getBoolean(activity) &&
                            state == ReaderNarrationPlayer.State.PLAYING &&
                            (player?.positionMs ?: 0L) >= pausedPosition - 50L
                    }
                    resumed
                }
            }
        } finally {
            audioFile.delete()
            runBlocking {
                app.database.chapterDao().deleteChaptersByBookId(id)
                app.database.bookDao().deleteBookById(id)
            }
        }
    }

    @Test fun homePromptShowsConfirmDialogPausesNarrationAndHandlesStayOrLeave() {
        org.junit.Assume.assumeTrue(
            "Requires isolated device fixture build",
            BuildConfig.DEFAULT_BASE_URL == "http://127.0.0.1:8896/"
        )
        ensureReadingPolicyUnrestricted()
        val id = 90021L
        val html = "<p>Harry apple river slow retry.</p>"
        val audioFile = silence()
        runBlocking {
            app.database.bookDao().insertBook(Book(id, "Home Confirm QA", null, null, 1, 1, downloaded = true))
            app.database.chapterDao().insertChapters(listOf(Chapter(
                id, id, 0, "Chapter 1", 1, 1,
                content = "Harry apple river slow retry.",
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
                    .putExtra(ReaderActivity.EXTRA_BOOK_TITLE, "Home Confirm QA")
                    .putExtra(ReaderActivity.EXTRA_TOTAL_PAGES, 1)
            ).use { scenario ->
                val stateField = ReaderActivity::class.java.getDeclaredField("narrationState").apply { isAccessible = true }
                val selectingField = ReaderActivity::class.java.getDeclaredField("selectingWords").apply { isAccessible = true }
                val playerField = ReaderActivity::class.java.getDeclaredField("narrationPlayer").apply { isAccessible = true }
                val dataField = ReaderActivity::class.java.getDeclaredField("narrationData").apply { isAccessible = true }
                val fileField = ReaderActivity::class.java.getDeclaredField("narrationFile").apply { isAccessible = true }
                val playMethod = ReaderActivity::class.java.getDeclaredMethod("playCurrentNarration", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                var launchedHomeCount = 0

                await {
                    var ready = false
                    scenario.onActivity {
                        ready = it.findViewById<View>(R.id.loadingIndicator).visibility != View.VISIBLE &&
                            com.readbook.tv.service.SyncService.authorizedSessionBook.value == id
                    }
                    ready && js(scenario, "!!document.querySelector('[data-narration-word]')") == "true"
                }

                val pageJson = JSONObject(js(scenario, "window.__readbookNarrationPage()"))
                val allWords = pageJson.getJSONArray("words")
                val cues = (0 until allWords.length()).map { idx ->
                    val pair = allWords.getJSONArray(idx)
                    NarrationCue(pair.getInt(1), 500L + idx * 900L, 500L + idx * 900L + 800L)
                }
                val narrationData = BookNarrationData(
                    available = true,
                    schemaVersion = 1,
                    bookId = id,
                    audioUrl = "api/tv/books/$id/narration/audio/" + "c".repeat(64),
                    audioSha256 = "c".repeat(64),
                    durationMs = 6000L,
                    chapters = listOf(NarrationChapter(0, ReaderNarrationTimeline.sourceHash(html), cues, emptyList()))
                )
                scenario.onActivity { activity ->
                    activity.homeLauncherAction = { launchedHomeCount++ }
                    dataField.set(activity, narrationData)
                    fileField.set(activity, audioFile)
                    playMethod.invoke(activity, true)
                }

                await {
                    var playing = false
                    scenario.onActivity { activity ->
                        val state = stateField.get(activity) as ReaderNarrationPlayer.State
                        val player = playerField.get(activity) as? ReaderNarrationPlayer
                        playing = state == ReaderNarrationPlayer.State.PLAYING && (player?.positionMs ?: 0L) >= 700L
                    }
                    playing
                }

                // Home prompt opens confirmation dialog focused on "继续阅读" and pauses narration.
                key(scenario, ReaderActivity.KEYCODE_HOME_CONFIRM_PROMPT)
                scenario.onActivity { activity ->
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.homeConfirmOverlay).visibility)
                    assertTrue(activity.findViewById<View>(R.id.homeConfirmStay).hasFocus())
                    assertEquals(ReaderNarrationPlayer.State.PAUSED, stateField.get(activity))
                }
                screenshot("reader-home-confirm")

                // Repeated Home press while dialog is open stays on dialog and does not leave.
                key(scenario, ReaderActivity.KEYCODE_HOME_CONFIRM_PROMPT)
                scenario.onActivity { activity ->
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.homeConfirmOverlay).visibility)
                    assertEquals(0, launchedHomeCount)
                }

                // Back dismisses confirmation dialog and resumes narration.
                key(scenario, KeyEvent.KEYCODE_BACK)
                scenario.onActivity { activity ->
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.homeConfirmOverlay).visibility)
                    assertFalse(activity.isFinishing)
                }
                await {
                    var resumed = false
                    scenario.onActivity { resumed = stateField.get(it) == ReaderNarrationPlayer.State.PLAYING }
                    resumed
                }

                // If Home is pressed during word selection, staying keeps narration paused until word selection exits.
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                key(scenario, ReaderActivity.KEYCODE_HOME_CONFIRM_PROMPT)
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                Thread.sleep(320)
                scenario.onActivity { activity ->
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.homeConfirmOverlay).visibility)
                    assertTrue(selectingField.getBoolean(activity))
                    assertEquals(ReaderNarrationPlayer.State.PAUSED, stateField.get(activity))
                    assertEquals(0, launchedHomeCount)
                }
                key(scenario, KeyEvent.KEYCODE_BACK)
                await {
                    var resumed = false
                    scenario.onActivity { resumed = stateField.get(it) == ReaderNarrationPlayer.State.PLAYING }
                    resumed
                }

                // Choosing "返回桌面" invokes the TV Home launcher action and keeps narration stopped.
                key(scenario, ReaderActivity.KEYCODE_HOME_CONFIRM_PROMPT)
                key(scenario, KeyEvent.KEYCODE_DPAD_RIGHT)
                scenario.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.homeConfirmLeave).hasFocus())
                }
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                scenario.onActivity { activity ->
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.homeConfirmOverlay).visibility)
                    assertEquals(1, launchedHomeCount)
                }
                Thread.sleep(320)
                scenario.onActivity { activity ->
                    assertEquals(ReaderNarrationPlayer.State.PAUSED, stateField.get(activity))
                }
            }
        } finally {
            audioFile.delete()
            runBlocking {
                app.database.chapterDao().deleteChaptersByBookId(id)
                app.database.bookDao().deleteBookById(id)
            }
        }
    }

    @Test fun wordSelectionDuringActiveNarrationAnchorsToJustFinishedWordAndPhrase() {
        org.junit.Assume.assumeTrue(
            "Requires isolated device fixture build",
            BuildConfig.DEFAULT_BASE_URL == "http://127.0.0.1:8896/"
        )
        ensureReadingPolicyUnrestricted()
        val id = 90022L
        val html = "<p>Harry apple river. We eat ice cream today.</p>"
        val audioFile = silence()
        runBlocking {
            app.database.bookDao().insertBook(Book(id, "Narration Anchor QA", null, null, 1, 1, downloaded = true))
            app.database.chapterDao().insertChapters(listOf(Chapter(
                id, id, 0, "Chapter 1", 1, 1,
                content = "Harry apple river. We eat ice cream today.",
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
                    .putExtra(ReaderActivity.EXTRA_BOOK_TITLE, "Narration Anchor QA")
                    .putExtra(ReaderActivity.EXTRA_TOTAL_PAGES, 1)
            ).use { scenario ->
                val stateField = ReaderActivity::class.java.getDeclaredField("narrationState").apply { isAccessible = true }
                val selectingField = ReaderActivity::class.java.getDeclaredField("selectingWords").apply { isAccessible = true }
                val playerField = ReaderActivity::class.java.getDeclaredField("narrationPlayer").apply { isAccessible = true }
                val dataField = ReaderActivity::class.java.getDeclaredField("narrationData").apply { isAccessible = true }
                val fileField = ReaderActivity::class.java.getDeclaredField("narrationFile").apply { isAccessible = true }
                val playMethod = ReaderActivity::class.java.getDeclaredMethod("playCurrentNarration", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }

                await {
                    var ready = false
                    scenario.onActivity {
                        ready = it.findViewById<View>(R.id.loadingIndicator).visibility != View.VISIBLE &&
                            com.readbook.tv.service.SyncService.authorizedSessionBook.value == id
                    }
                    ready && js(scenario, "!!document.querySelector('[data-narration-word]')") == "true"
                }

                // Word indices: 0=Harry, 1=apple, 2=river, 3=We, 4=eat, 5=ice, 6=cream, 7=today.
                // Wide windows for word 2 ("river") and word 6 ("cream") make pressing OK deterministic.
                val cues = listOf(
                    NarrationCue(0, 300L, 700L),
                    NarrationCue(1, 800L, 1200L),
                    NarrationCue(2, 1300L, 2900L),
                    NarrationCue(3, 3000L, 3300L),
                    NarrationCue(4, 3400L, 3700L),
                    NarrationCue(5, 3800L, 4100L),
                    NarrationCue(6, 4200L, 5500L),
                    NarrationCue(7, 5600L, 5900L)
                )
                val narrationData = BookNarrationData(
                    available = true,
                    schemaVersion = 1,
                    bookId = id,
                    audioUrl = "api/tv/books/$id/narration/audio/" + "d".repeat(64),
                    audioSha256 = "d".repeat(64),
                    durationMs = 6000L,
                    chapters = listOf(NarrationChapter(0, ReaderNarrationTimeline.sourceHash(html), cues, emptyList()))
                )
                scenario.onActivity { activity ->
                    dataField.set(activity, narrationData)
                    fileField.set(activity, audioFile)
                    playMethod.invoke(activity, true)
                }

                // Wait until "apple" (800..1200) has finished and "river" (1300..2900) is underway.
                await {
                    var inWindow = false
                    scenario.onActivity { activity ->
                        val state = stateField.get(activity) as ReaderNarrationPlayer.State
                        val player = playerField.get(activity) as? ReaderNarrationPlayer
                        inWindow = state == ReaderNarrationPlayer.State.PLAYING && (player?.positionMs ?: 0L) >= 1450L
                    }
                    inWindow
                }

                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                val paintedAfterFirstOk = js(
                    scenario,
                    "JSON.stringify(Array.from(document.querySelectorAll('#chapter-content .readbook-word')).filter(function(w){return w.style.backgroundColor;}).map(function(w){return w.textContent;}))"
                )
                assertEquals("\"[\\\"apple\\\"]\"", paintedAfterFirstOk)
                val overlayPaused = js(scenario, "document.getElementById('readbook-narration-overlay').classList.contains('is-paused')")
                assertEquals("true", overlayPaused)
                screenshot("narration-anchor-word")

                // Confirming looks up the anchored word ("apple") directly.
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                await {
                    var ready = false
                    scenario.onActivity {
                        val panel = it.findViewById<View>(R.id.wordLookupPanel)
                        val meaning = it.findViewById<TextView>(R.id.lookupMeaning).text.toString()
                        ready = panel.visibility == View.VISIBLE && meaning.contains("苹果")
                    }
                    ready
                }
                scenario.onActivity {
                    assertEquals("apple", it.findViewById<TextView>(R.id.lookupWord).text.toString())
                }

                // Exit popup + word selection so narration resumes.
                key(scenario, KeyEvent.KEYCODE_BACK)
                key(scenario, KeyEvent.KEYCODE_BACK)

                // Wait until "ice" (3800..4100) has finished and "cream" (4200..5500) is underway.
                await {
                    var inPhraseWindow = false
                    scenario.onActivity { activity ->
                        val state = stateField.get(activity) as ReaderNarrationPlayer.State
                        val player = playerField.get(activity) as? ReaderNarrationPlayer
                        inPhraseWindow = state == ReaderNarrationPlayer.State.PLAYING && (player?.positionMs ?: 0L) >= 4300L
                    }
                    inPhraseWindow
                }

                // Anchoring on "ice" selects the whole phrase "ice cream".
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                val paintedPhrase = js(
                    scenario,
                    "JSON.stringify(Array.from(document.querySelectorAll('#chapter-content .readbook-word')).filter(function(w){return w.style.backgroundColor;}).map(function(w){return w.textContent;}))"
                )
                assertEquals("\"[\\\"ice\\\",\\\"cream\\\"]\"", paintedPhrase)
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                await {
                    var ready = false
                    scenario.onActivity {
                        val panel = it.findViewById<View>(R.id.wordLookupPanel)
                        val meaning = it.findViewById<TextView>(R.id.lookupMeaning).text.toString()
                        ready = panel.visibility == View.VISIBLE && meaning.contains("冰淇淋")
                    }
                    ready
                }
                scenario.onActivity {
                    assertEquals("ice cream", it.findViewById<TextView>(R.id.lookupWord).text.toString())
                }

                // Exit word selection, then pause narration explicitly and verify OK falls back to word 0 ("Harry").
                key(scenario, KeyEvent.KEYCODE_BACK)
                key(scenario, KeyEvent.KEYCODE_BACK)
                scenario.onActivity { activity ->
                    val pause = ReaderActivity::class.java.getDeclaredMethod(
                        "pauseNarration",
                        Boolean::class.javaPrimitiveType,
                        NarrationHighlight::class.java
                    ).apply { isAccessible = true }
                    pause.invoke(activity, false, null)
                    assertFalse(selectingField.getBoolean(activity))
                }
                key(scenario, KeyEvent.KEYCODE_DPAD_CENTER)
                val paintedWhenPaused = js(
                    scenario,
                    "JSON.stringify(Array.from(document.querySelectorAll('#chapter-content .readbook-word')).filter(function(w){return w.style.backgroundColor;}).map(function(w){return w.textContent;}))"
                )
                assertEquals("\"[\\\"Harry\\\"]\"", paintedWhenPaused)
            }
        } finally {
            audioFile.delete()
            runBlocking {
                app.database.chapterDao().deleteChaptersByBookId(id)
                app.database.bookDao().deleteBookById(id)
            }
        }
    }

    @Test fun multiImagePublisherChapterHydratesNearbyScreensPreservesNarrationAndWordLookup() {
        org.junit.Assume.assumeTrue(
            "Requires isolated device fixture build",
            BuildConfig.DEFAULT_BASE_URL == "http://127.0.0.1:8896/"
        )
        ensureReadingPolicyUnrestricted()
        val id = 90023L
        val pagesHtml = (1..12).joinToString("") { p ->
            val hiddenExtra = if (p == 1) {
                "<img class='hidden-direct' style='display:none' src='assets/hidden-direct.png' />" +
                    "<div class='squeeze-amzn' style='display:none'><img class='hidden-wrapped' src='assets/hidden-wrapped.png' /></div>"
            } else ""
            "<div style='page-break-before: always'>" +
                "<img class='story-art' data-page='$p' src='assets/page-$p.png' />$hiddenExtra" +
                "</div>" +
                "<p>Page $p has an apple by the river.</p>"
        }
        val html = "<div class='readbook-epub-body'>$pagesHtml</div>"
        runBlocking {
            app.database.bookDao().insertBook(Book(id, "Nate the Great Deferred QA", null, null, 12, 1, downloaded = true))
            app.database.chapterDao().insertChapters(listOf(Chapter(
                id, id, 0, "Nate the Great", 1, 12,
                content = "Page 1 has an apple by the river.",
                renderMode = "webview",
                renderBaseUrl = "${BuildConfig.DEFAULT_BASE_URL}storage/parsed/book_$id/",
                renderHtml = html,
                downloaded = true
            )))
        }
        try {
            ActivityScenario.launch<ReaderActivity>(
                Intent(app, ReaderActivity::class.java)
                    .putExtra(ReaderActivity.EXTRA_BOOK_ID, id)
                    .putExtra(ReaderActivity.EXTRA_BOOK_TITLE, "Nate the Great Deferred QA")
                    .putExtra(ReaderActivity.EXTRA_TOTAL_PAGES, 12)
            ).use { scenario ->
                await {
                    var ready = false
                    scenario.onActivity {
                        ready = it.findViewById<View>(R.id.loadingIndicator).visibility != View.VISIBLE
                    }
                    ready && js(scenario, "document.querySelectorAll('.readbook-publisher-page').length === 12") == "true"
                }

                // Wait for page 1 image to finish hydrating and decoding via shouldInterceptRequest.
                await {
                    js(
                        scenario,
                        "(function(){ var img = document.querySelector('img[data-page=\"1\"]'); return !!(img && img.getAttribute('src') && img.complete && img.naturalWidth > 0); })()"
                    ) == "true"
                }

                val initialState = JSONObject(js(scenario, """(function(){
                    var p1 = document.querySelector('img[data-page="1"]');
                    var p12 = document.querySelector('img[data-page="12"]');
                    var hd = document.querySelector('img.hidden-direct');
                    var hw = document.querySelector('img.hidden-wrapped');
                    var nar = window.__readbookNarrationPage();
                    return {
                        p1Hydrated: !!(p1 && p1.getAttribute('src') && !p1.dataset.readbookSrc),
                        p12Deferred: !!(p12 && !p12.getAttribute('src') && p12.dataset.readbookSrc),
                        hiddenDirectUntouched: !!(hd && !hd.getAttribute('src') && hd.dataset.readbookSrc),
                        hiddenWrappedUntouched: !!(hw && !hw.getAttribute('src') && hw.dataset.readbookSrc),
                        narrationImages: nar.images.map(function(pair){ return pair[1]; })
                    };
                })()"""))
                assertTrue("Screen 0 image should hydrate", initialState.getBoolean("p1Hydrated"))
                assertTrue("Far-off page 12 image must stay deferred", initialState.getBoolean("p12Deferred"))
                assertTrue("Direct display:none fallback image must stay unhydrated", initialState.getBoolean("hiddenDirectUntouched"))
                assertTrue("Ancestor display:none fallback image must stay unhydrated", initialState.getBoolean("hiddenWrappedUntouched"))
                // Image indices on page 1: 0 = page-1.png (visible), 1 = hidden-direct.png (hidden), 2 = hidden-wrapped.png (hidden), 3 = page-2.png (visible on facing page).
                val narImages = initialState.getJSONArray("narrationImages")
                val reported = (0 until narImages.length()).map { narImages.getInt(it) }
                assertTrue("Visible page-1 image cue must be reported: $reported", reported.contains(0))
                assertFalse("Hidden direct image must not be reported: $reported", reported.contains(1))
                assertFalse("Hidden wrapped image must not be reported: $reported", reported.contains(2))

                // Delegated word click still triggers word lookup cleanly.
                js(
                    scenario,
                    "Array.from(document.querySelectorAll('#chapter-content .readbook-word')).find(function(w){ return w.textContent === 'apple'; }).click()"
                )
                await {
                    var matched = false
                    scenario.onActivity {
                        matched = it.findViewById<View>(R.id.wordLookupPanel).visibility == View.VISIBLE &&
                            it.findViewById<TextView>(R.id.lookupMeaning).text.toString() == "苹果"
                    }
                    matched
                }
                key(scenario, KeyEvent.KEYCODE_BACK)

                // Navigating forward hydrates later screens on demand.
                repeat(5) {
                    key(scenario, KeyEvent.KEYCODE_DPAD_RIGHT)
                    Thread.sleep(120)
                }
                await {
                    js(
                        scenario,
                        "(function(){ var img = document.querySelector('img[data-page=\"12\"]'); return !!(img && img.getAttribute('src') && img.complete && img.naturalWidth > 0); })()"
                    ) == "true"
                }
            }
        } finally {
            runBlocking {
                app.database.chapterDao().deleteChaptersByBookId(id)
                app.database.bookDao().deleteBookById(id)
            }
        }
    }
}
