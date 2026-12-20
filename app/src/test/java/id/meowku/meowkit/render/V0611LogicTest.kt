package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Test

/** Logika v0.6.11: PTS negatif priming AAC bukan akhir file. */
class V0611LogicTest {

    @Test
    fun negativePrimingPtsIsSkippedNotDone() {
        // Musik template 59: paket pertama -46ms, -23ms, lalu 0.
        val dur = 25_017_000L
        assertEquals(
            AudioSampleDecision.SKIP_BEFORE,
            audioSampleDecision(-46_440L, 0L, dur)
        )
        assertEquals(
            AudioSampleDecision.SKIP_BEFORE,
            audioSampleDecision(-23_220L, 0L, dur)
        )
        assertEquals(
            AudioSampleDecision.WRITE,
            audioSampleDecision(0L, 0L, dur)
        )
        assertEquals(
            AudioSampleDecision.WRITE,
            audioSampleDecision(23_220L, 0L, dur)
        )
    }

    @Test
    fun eosAndWindowEndAreDone() {
        assertEquals(
            AudioSampleDecision.DONE,
            audioSampleDecision(-1L, 0L, 25_000_000L)
        )
        assertEquals(
            AudioSampleDecision.DONE,
            audioSampleDecision(25_000_000L, 0L, 25_000_000L)
        )
        assertEquals(
            AudioSampleDecision.SKIP_BEFORE,
            audioSampleDecision(5_000_000L, 10_000_000L, 25_000_000L)
        )
        assertEquals(
            AudioSampleDecision.WRITE,
            audioSampleDecision(10_000_000L, 10_000_000L, 25_000_000L)
        )
    }

    @Test
    fun singleAacTrackCopiesDirectFirst() {
        assertEquals(
            listOf(
                AudioMuxPath.DIRECT_AAC_COPY,
                AudioMuxPath.MIX_TRANSCODE,
                AudioMuxPath.FIRST_TRACK_TRANSCODE
            ),
            audioMuxPathOrder(1, true, false, false)
        )
    }

    @Test
    fun multiTrackOrNonAacMixesFirst() {
        assertEquals(
            AudioMuxPath.MIX_TRANSCODE,
            audioMuxPathOrder(3, false, false, false).first()
        )
        assertEquals(
            AudioMuxPath.MIX_TRANSCODE,
            audioMuxPathOrder(1, false, false, false).first()
        )
        assertEquals(
            AudioMuxPath.MIX_TRANSCODE,
            audioMuxPathOrder(1, true, true, false).first()
        )
        assertEquals(
            AudioMuxPath.MIX_TRANSCODE,
            audioMuxPathOrder(1, true, false, true).first()
        )
    }

    @Test
    fun attemptsStayOnSurface() {
        val attempts = exportAttempts(ExportSettings.HD.withFps(60))
        assertEquals(3, attempts.size)
        assertEquals(
            listOf(
                EncoderInputMode.SURFACE,
                EncoderInputMode.SURFACE,
                EncoderInputMode.SURFACE
            ),
            attempts.map { it.mode }
        )
    }
}
