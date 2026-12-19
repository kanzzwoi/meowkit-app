package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Transisi sinkron musik preview. Regresi utama: lagu mengulang
 * potongan awal tiap ±1 detik (template 295) karena play() polos dari
 * STATE_ENDED me-restart lagu dari 0 setiap sinkronisasi berkala.
 */
class MusicSyncTest {

    // Template 15 dtk, musik mulai di timeline 0 dari offset file 0,
    // file musik 20 dtk kecuali disebut lain.
    private fun input(
        positionMs: Long = 5_000L,
        timelineStartMs: Long = 0L,
        timelineEndMs: Long = 0L,
        templateDurationMs: Long = 15_000L,
        audioStartMs: Long = 0L,
        mediaDurationMs: Long? = 20_000L,
        playerPositionMs: Long = 5_000L,
        playerState: MusicPlayerState = MusicPlayerState.READY,
        mediaLoaded: Boolean = true,
        wantsPlay: Boolean = true,
        muted: Boolean = false,
        forceSeek: Boolean = false,
        nowMs: Long = 0L,
        state: MusicSyncState = MusicSyncState()
    ) = MusicSyncInput(
        positionMs = positionMs,
        timelineStartMs = timelineStartMs,
        timelineEndMs = timelineEndMs,
        templateDurationMs = templateDurationMs,
        audioStartMs = audioStartMs,
        mediaDurationMs = mediaDurationMs,
        playerPositionMs = playerPositionMs,
        playerState = playerState,
        mediaLoaded = mediaLoaded,
        wantsPlay = wantsPlay,
        muted = muted,
        forceSeek = forceSeek,
        nowMs = nowMs,
        state = state
    )

    @Test
    fun playInSyncJustPlays() {
        val d = musicSyncDecision(input())
        assertEquals(MusicSyncAction.PLAY, d.action)
        assertNull(d.seekToMs)
        assertEquals(5_000L, d.targetMs)
        assertTrue(d.inWindow)
    }

    @Test
    fun playToEndThenReplaySeeksToStart() {
        // Jalan sampai akhir timeline: di luar jendela -> pause, bukan loop.
        val atEnd = musicSyncDecision(
            input(positionMs = 15_000L, playerPositionMs = 15_000L)
        )
        assertEquals(MusicSyncAction.PAUSE, atEnd.action)
        assertNull(atEnd.seekToMs)
        // User pencet play lagi (replay eksplisit dari 0): seek + play.
        val replay = musicSyncDecision(
            input(
                positionMs = 0L,
                playerPositionMs = 15_000L,
                playerState = MusicPlayerState.ENDED,
                forceSeek = true,
                state = atEnd.nextState
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, replay.action)
        assertEquals(0L, replay.seekToMs)
    }

    @Test
    fun endedWithMiddleTargetSeeksBeforePlay() {
        // Musik habis duluan (mis. visual sempat membeku) tapi timeline
        // masih di tengah: pulih lewat seek ke target, bukan play polos
        // yang me-restart dari 0.
        val d = musicSyncDecision(
            input(
                positionMs = 5_000L,
                playerPositionMs = 20_000L,
                playerState = MusicPlayerState.ENDED
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, d.action)
        assertEquals(5_000L, d.seekToMs)
    }

    @Test
    fun endedWithTargetBeyondMediaPausesNoRestart() {
        // File musik cuma 4 dtk (cache terpotong / lagu pendek),
        // timeline sudah 5 dtk: pause. Ini inti loop 1 detiknya:
        // dulu seek 5.000 gagal + play() restart 0 tiap sinkron.
        val d = musicSyncDecision(
            input(
                positionMs = 5_000L,
                mediaDurationMs = 4_000L,
                playerPositionMs = 4_000L,
                playerState = MusicPlayerState.ENDED
            )
        )
        assertEquals(MusicSyncAction.PAUSE, d.action)
        assertNull(d.seekToMs)
        // Target ter-clamp ke durasi media, tidak pernah di luarnya.
        assertEquals(4_000L, d.targetMs)
    }

    @Test
    fun targetClampedToMediaDuration() {
        val d = musicSyncDecision(
            input(
                positionMs = 14_000L,
                mediaDurationMs = 10_000L,
                playerPositionMs = 0L,
                forceSeek = true
            )
        )
        // Di/lewat akhir media tidak ada seek+play sama sekali.
        assertEquals(MusicSyncAction.PAUSE, d.action)
        assertEquals(10_000L, d.targetMs)
    }

    @Test
    fun outsideAudioWindowPauses() {
        // Musik baru mulai di detik 3 timeline.
        val before = musicSyncDecision(
            input(positionMs = 1_000L, timelineStartMs = 3_000L, playerPositionMs = 0L)
        )
        assertEquals(MusicSyncAction.PAUSE, before.action)
        assertFalse(before.inWindow)
        // Track musik cuma 4 dtk dari detik 3: sesudah detik 7 pause,
        // walau template masih jalan sampai 15 dtk.
        val after = musicSyncDecision(
            input(
                positionMs = 8_000L,
                timelineStartMs = 3_000L,
                timelineEndMs = 7_000L,
                playerPositionMs = 4_000L
            )
        )
        assertEquals(MusicSyncAction.PAUSE, after.action)
        assertFalse(after.inWindow)
        // Tepat di akhir jendela juga pause.
        val atWindowEnd = musicSyncDecision(
            input(
                positionMs = 7_000L,
                timelineStartMs = 3_000L,
                timelineEndMs = 7_000L,
                playerPositionMs = 4_000L
            )
        )
        assertEquals(MusicSyncAction.PAUSE, atWindowEnd.action)
    }

    @Test
    fun photoChangeRebuildPausesMusicMiddleAndEnd() {
        // Ganti foto di tengah: rebuild sesi -> wantsPlay false ->
        // pause tanpa seek, musik tidak mendahului visual membeku.
        val middle = musicSyncDecision(input(wantsPlay = false))
        assertEquals(MusicSyncAction.PAUSE, middle.action)
        assertNull(middle.seekToMs)
        // Ganti foto saat timeline di akhir: tetap pause, tidak restart.
        val end = musicSyncDecision(
            input(
                positionMs = 15_000L,
                playerPositionMs = 15_000L,
                playerState = MusicPlayerState.ENDED,
                wantsPlay = false
            )
        )
        assertEquals(MusicSyncAction.PAUSE, end.action)
        assertNull(end.seekToMs)
        // Sesi siap lagi: seek eksplisit satu jalur ke posisi visual.
        val resumed = musicSyncDecision(
            input(
                positionMs = 5_000L,
                playerPositionMs = 5_000L,
                forceSeek = true
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, resumed.action)
        assertEquals(5_000L, resumed.seekToMs)
    }

    @Test
    fun scrubPausesThenFinishSeeksOnce() {
        // Selama scrub: pause, tidak seek mengikuti jari.
        val scrubbing = musicSyncDecision(
            input(positionMs = 9_000L, playerPositionMs = 5_000L, wantsPlay = false)
        )
        assertEquals(MusicSyncAction.PAUSE, scrubbing.action)
        assertNull(scrubbing.seekToMs)
        // Selesai scrub sambil playing: seek eksplisit + play.
        val finishedPlaying = musicSyncDecision(
            input(positionMs = 9_000L, playerPositionMs = 5_000L, forceSeek = true)
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, finishedPlaying.action)
        assertEquals(9_000L, finishedPlaying.seekToMs)
        // Selesai scrub sambil pause: posisikan musik, tetap diam.
        val finishedPaused = musicSyncDecision(
            input(
                positionMs = 9_000L,
                playerPositionMs = 5_000L,
                wantsPlay = false,
                forceSeek = true
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PAUSE, finishedPaused.action)
        assertEquals(9_000L, finishedPaused.seekToMs)
        // Scrub ke luar jendela/akhir: pause, tidak seek ke ujung media.
        val scrubbedToEnd = musicSyncDecision(
            input(
                positionMs = 15_000L,
                playerPositionMs = 5_000L,
                forceSeek = true
            )
        )
        assertEquals(MusicSyncAction.PAUSE, scrubbedToEnd.action)
        assertNull(scrubbedToEnd.seekToMs)
    }

    @Test
    fun muteIsVolumeZeroNotPause() {
        val d = musicSyncDecision(input(muted = true))
        assertEquals(MusicSyncAction.PLAY, d.action)
        assertEquals(0f, d.volume, 0.001f)
        val unmuted = musicSyncDecision(input(muted = false))
        assertEquals(1f, unmuted.volume, 0.001f)
    }

    @Test
    fun smallDriftAndBufferingDoNotSeek() {
        // Drift kecil (<=750 ms) dibiarkan, tidak memotong bunyi.
        val small = musicSyncDecision(input(playerPositionMs = 4_400L))
        assertEquals(MusicSyncAction.PLAY, small.action)
        assertNull(small.seekToMs)
        // Drift besar tapi buffering: tunggu, jangan seek berulang.
        val buffering = musicSyncDecision(
            input(
                playerPositionMs = 0L,
                playerState = MusicPlayerState.BUFFERING
            )
        )
        assertEquals(MusicSyncAction.PLAY, buffering.action)
        assertNull(buffering.seekToMs)
        // Drift besar dan READY: koreksi seek.
        val drifted = musicSyncDecision(input(playerPositionMs = 0L))
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, drifted.action)
        assertEquals(5_000L, drifted.seekToMs)
    }

    @Test
    fun repeatedFailedSeeksBackOff() {
        // Player nyangkut di 0 (seek tidak pernah mendarat). Sinkron
        // tiap 1 dtk: seek koreksi dicoba, lalu berhenti memaksa.
        var state = MusicSyncState()
        var seeks = 0
        var lastAction = MusicSyncAction.PLAY
        for (tick in 0..7) {
            val d = musicSyncDecision(
                input(
                    positionMs = 5_000L + tick * 1_000L,
                    playerPositionMs = 0L,
                    nowMs = tick * 1_000L,
                    state = state
                )
            )
            if (d.seekToMs != null) seeks++
            lastAction = d.action
            state = d.nextState
        }
        // Maksimal MUSIC_MAX_FAILED_SEEKS percobaan, sesudahnya play
        // tanpa seek selama backoff (READY tidak di-pause).
        assertEquals(MUSIC_MAX_FAILED_SEEKS, seeks)
        assertEquals(MusicSyncAction.PLAY, lastAction)
        assertTrue(state.backoffUntilMs > 7_000L)
        // Seek eksplisit user menembus backoff dan mereset gagal.
        val explicit = musicSyncDecision(
            input(
                positionMs = 12_000L,
                playerPositionMs = 0L,
                forceSeek = true,
                nowMs = 8_000L,
                state = state
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, explicit.action)
        assertEquals(0, explicit.nextState.failedSeeks)
        assertEquals(0L, explicit.nextState.backoffUntilMs)
    }

    @Test
    fun endedRecoveryThatFailsPausesInsteadOfLooping() {
        // Seek pemulihan dari ENDED tidak mendarat (tetap ENDED di
        // sinkron berikutnya): pause + backoff, bukan restart 0 lagi.
        val first = musicSyncDecision(
            input(
                positionMs = 5_000L,
                playerPositionMs = 20_000L,
                playerState = MusicPlayerState.ENDED,
                nowMs = 0L
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, first.action)
        val second = musicSyncDecision(
            input(
                positionMs = 6_000L,
                playerPositionMs = 20_000L,
                playerState = MusicPlayerState.ENDED,
                nowMs = 1_000L,
                state = first.nextState
            )
        )
        assertEquals(MusicSyncAction.PAUSE, second.action)
        assertNull(second.seekToMs)
        assertTrue(second.nextState.backoffUntilMs > 1_000L)
    }

    @Test
    fun audioOffsetAndTimelineStartShiftTarget() {
        // Musik mulai di detik 2 timeline, dari offset detik 30 file:
        // posisi timeline 5 dtk -> target file 33 dtk.
        val d = musicSyncDecision(
            input(
                positionMs = 5_000L,
                timelineStartMs = 2_000L,
                audioStartMs = 30_000L,
                mediaDurationMs = 60_000L,
                playerPositionMs = 0L,
                forceSeek = true
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, d.action)
        assertEquals(33_000L, d.seekToMs)
        // Offset + jendela melewati durasi file: pause, target clamp.
        val beyond = musicSyncDecision(
            input(
                positionMs = 14_000L,
                timelineStartMs = 2_000L,
                audioStartMs = 30_000L,
                mediaDurationMs = 40_000L,
                playerPositionMs = 40_000L,
                playerState = MusicPlayerState.ENDED
            )
        )
        assertEquals(MusicSyncAction.PAUSE, beyond.action)
        assertEquals(40_000L, beyond.targetMs)
    }

    @Test
    fun mediaNotLoadedNeverPlaysFromZero() {
        val notLoaded = musicSyncDecision(input(mediaLoaded = false))
        assertEquals(MusicSyncAction.PAUSE, notLoaded.action)
        val idle = musicSyncDecision(
            input(playerState = MusicPlayerState.IDLE, playerPositionMs = 0L)
        )
        assertEquals(MusicSyncAction.PAUSE, idle.action)
        assertNull(idle.seekToMs)
        // Seek eksplisit saat baru prepare boleh: posisi seek diingat
        // player, lagu tidak mulai dari 0.
        val idleForce = musicSyncDecision(
            input(
                playerState = MusicPlayerState.IDLE,
                playerPositionMs = 0L,
                forceSeek = true
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, idleForce.action)
        assertEquals(5_000L, idleForce.seekToMs)
    }

    @Test
    fun unknownMediaDurationStillGuardsEnded() {
        // Durasi belum diketahui (ADTS): target tidak di-clamp, tapi
        // ENDED tetap hanya pulih lewat seek, dan kegagalan -> pause.
        val first = musicSyncDecision(
            input(
                mediaDurationMs = null,
                playerPositionMs = 4_000L,
                playerState = MusicPlayerState.ENDED,
                nowMs = 0L
            )
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, first.action)
        assertEquals(5_000L, first.seekToMs)
        val second = musicSyncDecision(
            input(
                positionMs = 6_000L,
                mediaDurationMs = null,
                playerPositionMs = 4_000L,
                playerState = MusicPlayerState.ENDED,
                nowMs = 1_000L,
                state = first.nextState
            )
        )
        assertEquals(MusicSyncAction.PAUSE, second.action)
    }

    @Test
    fun pendingSeekIsNotStacked() {
        // Seek koreksi baru saja dikirim dan belum mendarat: sinkron
        // berikutnya tidak menumpuk seek kedua ke target yang sama.
        val first = musicSyncDecision(
            input(playerPositionMs = 0L, nowMs = 0L)
        )
        assertEquals(MusicSyncAction.SEEK_AND_PLAY, first.action)
        val second = musicSyncDecision(
            input(
                positionMs = 5_400L,
                playerPositionMs = 0L,
                playerState = MusicPlayerState.BUFFERING,
                nowMs = 400L,
                state = first.nextState
            )
        )
        assertEquals(MusicSyncAction.PLAY, second.action)
        assertNull(second.seekToMs)
    }

    @Test
    fun cacheValidation() {
        val needed = neededAudioDurationMs(
            audioStartMs = 30_000L,
            timelineStartMs = 2_000L,
            timelineEndMs = 17_000L,
            templateDurationMs = 20_000L
        )
        assertEquals(45_000L, needed)
        // Cache lama tanpa catatan validasi, durasi jauh kurang dari
        // kebutuhan (terpotong): tidak boleh dipakai.
        assertFalse(audioCacheUsable(100_000L, null, 4_000L, needed))
        // Durasi tidak terbaca tanpa catatan: invalidasi sekali.
        assertFalse(audioCacheUsable(100_000L, null, null, needed))
        // Durasi cukup: boleh.
        assertTrue(audioCacheUsable(100_000L, null, 45_000L, needed))
        // Tervalidasi dan ukuran cocok: boleh walau durasi pendek
        // (file aslinya memang pendek, jangan unduh ulang selamanya).
        assertTrue(audioCacheUsable(100_000L, 100_000L, 4_000L, needed))
        // Ukuran berubah dari yang tervalidasi: rusak, invalidasi.
        assertFalse(audioCacheUsable(90_000L, 100_000L, 45_000L, needed))
        assertFalse(audioCacheUsable(0L, null, 45_000L, needed))
    }

    @Test
    fun downloadCompleteness() {
        // Content-Length cocok: utuh walau durasi pendek.
        assertTrue(audioDownloadComplete(100_000L, 100_000L, 4_000L, 45_000L))
        // Content-Length tidak cocok: terpotong, jangan cache.
        assertFalse(audioDownloadComplete(90_000L, 100_000L, 45_000L, 45_000L))
        // Tanpa Content-Length: durasi harus masuk akal.
        assertTrue(audioDownloadComplete(100_000L, -1L, 45_000L, 45_000L))
        assertFalse(audioDownloadComplete(100_000L, -1L, 4_000L, 45_000L))
        assertFalse(audioDownloadComplete(0L, -1L, 45_000L, 45_000L))
    }
}
