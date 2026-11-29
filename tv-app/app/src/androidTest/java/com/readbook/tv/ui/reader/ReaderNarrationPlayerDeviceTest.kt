package com.readbook.tv.ui.reader

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

class ReaderNarrationPlayerDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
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
}
