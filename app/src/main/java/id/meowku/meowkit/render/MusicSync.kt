package id.meowku.meowkit.render

import kotlin.math.abs

/**
 * Keputusan sinkron musik preview editor: logika murni (tanpa Android)
 * supaya bisa diuji unit test JVM.
 *
 * Bug yang dijaga (template 295, 19 Des 2026): lagu preview mengulang
 * potongan yang sama tiap ±1 detik. Penyebabnya sinkronisasi berkala
 * selalu seekTo(target) lalu play() tanpa guard: target tidak di-clamp
 * ke durasi media, tidak ada batas akhir jendela audio, dan saat player
 * STATE_ENDED, play() tanpa seek yang sah me-restart lagu dari 0.
 * Seek berikutnya gagal mendarat (target di luar durasi / cache audio
 * terpotong), player ENDED lagi, play() restart lagi — loop dengan
 * periode persis interval sinkronisasi (1.000 ms).
 *
 * Aturan di sini:
 * - Target selalu di-clamp ke [0, durasiMedia]; target di/lewat akhir
 *   media atau di luar jendela audio timeline -> PAUSE, tidak pernah
 *   seek/play (tidak ada restart dari 0).
 * - Player ENDED hanya boleh bunyi lagi lewat SEEK_AND_PLAY ke target
 *   sah (< durasi media bila durasi diketahui), tidak pernah play()
 *   polos.
 * - Seek koreksi drift yang gagal berulang (>= [MAX_FAILED_SEEKS])
 *   masuk backoff: berhenti seek selama [SEEK_BACKOFF_MS]. Selama
 *   backoff player READY tetap play tanpa seek; player ENDED di-pause
 *   (play polos dari ENDED = restart 0 = loop). Seek eksplisit user
 *   (replay, selesai scrub, sesi siap) selalu menembus backoff dan
 *   mereset hitungan gagal.
 * - Mute hanya volume 0, bukan pause: posisi musik tetap mengikuti
 *   timeline supaya unmute langsung sinkron.
 */

enum class MusicPlayerState { IDLE, BUFFERING, READY, ENDED }

enum class MusicSyncAction { PLAY, PAUSE, SEEK_AND_PLAY, SEEK_AND_PAUSE }

/** Keadaan backoff seek; dibawa pemanggil antar panggilan sinkron. */
data class MusicSyncState(
    val failedSeeks: Int = 0,
    val backoffUntilMs: Long = 0L,
    val lastSeekTargetMs: Long? = null,
    val lastSeekAtMs: Long = 0L
)

/** Pemegang [MusicSyncState] sederhana untuk pemanggil UI. */
class MusicSyncStateHolder {
    var state: MusicSyncState = MusicSyncState()
}

data class MusicSyncInput(
    /** Posisi visual di timeline template (ms). */
    val positionMs: Long,
    /** Awal jendela audio di timeline (ms). */
    val timelineStartMs: Long,
    /** Akhir jendela audio di timeline (ms); <= awal = pakai durasi template. */
    val timelineEndMs: Long,
    /** Durasi template (ms). */
    val templateDurationMs: Long,
    /** Offset titik mulai di dalam file musik (ms). */
    val audioStartMs: Long,
    /** Durasi media dari player (ms); null/<=0 = belum diketahui. */
    val mediaDurationMs: Long?,
    /** Posisi player saat ini (ms). */
    val playerPositionMs: Long,
    val playerState: MusicPlayerState,
    /** Media sudah dimuat ke player (setMediaItem+prepare selesai). */
    val mediaLoaded: Boolean,
    /**
     * Visual memang sedang jalan: playing && !ended && !scrubbing &&
     * !exporting && !preparing/rebuild sesi. False -> musik pause,
     * termasuk selama ganti foto/rebuild supaya musik tidak mendahului
     * visual yang membeku sampai ENDED.
     */
    val wantsPlay: Boolean,
    val muted: Boolean = false,
    /**
     * Seek eksplisit satu jalur: replay, selesai scrub, sesi render
     * siap, media baru dimuat. Menembus backoff dan reset gagal.
     */
    val forceSeek: Boolean = false,
    /** Jam monotonik pemanggil (ms) untuk backoff. */
    val nowMs: Long = 0L,
    val state: MusicSyncState = MusicSyncState()
)

data class MusicSyncDecision(
    val action: MusicSyncAction,
    /** Tujuan seek (sudah ter-clamp); null bila action tanpa seek. */
    val seekToMs: Long?,
    /** Target musik ter-clamp untuk posisi timeline ini. */
    val targetMs: Long,
    /** Posisi timeline berada di dalam jendela audio. */
    val inWindow: Boolean,
    /** Volume yang harus dipasang (mute = 0, bukan pause). */
    val volume: Float,
    val nextState: MusicSyncState
)

/** Drift di atas ini dikoreksi seek (sama seperti perilaku lama). */
const val MUSIC_DRIFT_TOLERANCE_MS = 750L

/** Seek koreksi gagal sebanyak ini berturut-turut -> backoff. */
const val MUSIC_MAX_FAILED_SEEKS = 3

/** Lama berhenti seek koreksi setelah gagal berulang. */
const val MUSIC_SEEK_BACKOFF_MS = 5_000L

/** Jeda minimal sebelum seek sebelumnya dinilai gagal (interval sinkron 1 dtk). */
const val MUSIC_SEEK_JUDGE_AFTER_MS = 900L

fun musicSyncDecision(input: MusicSyncInput): MusicSyncDecision {
    val volume = if (input.muted) 0f else 1f
    val windowStart = input.timelineStartMs.coerceAtLeast(0L)
    val templateEnd = input.templateDurationMs.coerceAtLeast(0L)
    val windowEnd = when {
        input.timelineEndMs > windowStart -> input.timelineEndMs
        else -> templateEnd
    }.coerceAtMost(maxOf(templateEnd, windowStart))
    val inWindow = input.positionMs in windowStart until windowEnd &&
        input.positionMs < templateEnd

    val rawTarget = input.audioStartMs.coerceAtLeast(0L) +
        (input.positionMs - windowStart).coerceAtLeast(0L)
    val mediaDuration = input.mediaDurationMs?.takeIf { it > 0L }
    val target = if (mediaDuration != null) {
        rawTarget.coerceIn(0L, mediaDuration)
    } else {
        rawTarget.coerceAtLeast(0L)
    }
    // Target menyentuh/melewati akhir file musik: tidak ada lagi yang
    // bisa dibunyikan. Seek ke sana + play() = ENDED lalu restart 0.
    val beyondMedia = mediaDuration != null && rawTarget >= mediaDuration

    fun decision(
        action: MusicSyncAction,
        seekToMs: Long? = null,
        nextState: MusicSyncState = input.state
    ) = MusicSyncDecision(action, seekToMs, target, inWindow, volume, nextState)

    // Media belum dimuat: jangan play() polos, itu membuat lagu mulai
    // dari 0 begitu prepare selesai.
    if (!input.mediaLoaded) {
        return decision(MusicSyncAction.PAUSE)
    }
    // Di luar jendela audio (sebelum mulai, sesudah akhir track, atau
    // timeline habis): pause saja, tanpa seek ke ujung media.
    if (!inWindow || beyondMedia) {
        return decision(MusicSyncAction.PAUSE)
    }
    // Player masih IDLE (baru prepare): hanya seek eksplisit yang
    // boleh, ExoPlayer mengingat posisi seek itu saat siap. Sinkron
    // berkala tidak boleh play() dari IDLE.
    if (input.playerState == MusicPlayerState.IDLE) {
        if (!input.forceSeek) return decision(MusicSyncAction.PAUSE)
        return decision(
            if (input.wantsPlay) MusicSyncAction.SEEK_AND_PLAY
            else MusicSyncAction.SEEK_AND_PAUSE,
            target,
            MusicSyncState(lastSeekTargetMs = target, lastSeekAtMs = input.nowMs)
        )
    }
    if (!input.wantsPlay) {
        // Pause biasa tidak seek. Seek eksplisit saat pause (selesai
        // scrub / sesi siap) memosisikan musik tanpa membunyikannya.
        return if (input.forceSeek) {
            decision(
                MusicSyncAction.SEEK_AND_PAUSE, target,
                MusicSyncState(lastSeekTargetMs = target, lastSeekAtMs = input.nowMs)
            )
        } else {
            decision(MusicSyncAction.PAUSE)
        }
    }

    val drift = abs(input.playerPositionMs - target)
    val buffering = input.playerState == MusicPlayerState.BUFFERING
    val ended = input.playerState == MusicPlayerState.ENDED

    // Nilai seek koreksi sebelumnya: sudah cukup lama, tidak buffering,
    // tapi drift masih jauh (atau player malah ENDED) = seek gagal
    // mendarat, mis. cache terpotong / seek-map ADTS tidak akurat.
    var failedSeeks = input.state.failedSeeks
    val lastSeekAt = input.state.lastSeekAtMs
    if (input.state.lastSeekTargetMs != null &&
        input.nowMs - lastSeekAt >= MUSIC_SEEK_JUDGE_AFTER_MS
    ) {
        failedSeeks = when {
            drift <= MUSIC_DRIFT_TOLERANCE_MS && !ended -> 0
            buffering -> failedSeeks // belum bisa dinilai
            else -> failedSeeks + 1
        }
    }
    if (input.forceSeek) failedSeeks = 0

    val needSeek = input.forceSeek || ended || drift > MUSIC_DRIFT_TOLERANCE_MS
    if (!needSeek) {
        return decision(
            MusicSyncAction.PLAY,
            nextState = input.state.copy(failedSeeks = failedSeeks)
        )
    }
    // Seek koreksi saat buffering membuat lagu patah-patah; tunggu.
    // Seek eksplisit dan pemulihan ENDED tetap jalan.
    if (buffering && !input.forceSeek && !ended) {
        return decision(
            MusicSyncAction.PLAY,
            nextState = input.state.copy(failedSeeks = failedSeeks)
        )
    }
    // Seek sebelumnya masih dalam perjalanan mendarat (target bergerak
    // paling jauh seinterval sinkron): jangan tumpuk seek koreksi,
    // nilai dulu hasilnya pada sinkron berikutnya.
    val pendingSeekTarget = input.state.lastSeekTargetMs
    if (!input.forceSeek && pendingSeekTarget != null &&
        input.nowMs - lastSeekAt in 0 until MUSIC_SEEK_JUDGE_AFTER_MS &&
        abs(pendingSeekTarget - target) <= MUSIC_DRIFT_TOLERANCE_MS
    ) {
        return decision(
            if (ended) MusicSyncAction.PAUSE else MusicSyncAction.PLAY,
            nextState = input.state.copy(failedSeeks = failedSeeks)
        )
    }
    val backoffUntil = when {
        input.forceSeek -> 0L
        // ENDED yang tetap ENDED setelah satu seek pemulihan berarti
        // seek tidak mendarat; percobaan berikutnya hanya akan
        // me-restart lagu dari 0 lagi, jadi langsung backoff.
        failedSeeks >= MUSIC_MAX_FAILED_SEEKS || (ended && failedSeeks >= 1) ->
            maxOf(input.state.backoffUntilMs, input.nowMs + MUSIC_SEEK_BACKOFF_MS)
        else -> input.state.backoffUntilMs
    }
    if (!input.forceSeek && input.nowMs < backoffUntil) {
        // Berhenti memaksa seek. READY: bunyi terus dari posisi apa
        // adanya lebih baik daripada loop restart. ENDED: pause,
        // karena play() polos dari ENDED me-restart lagu dari 0.
        return decision(
            if (ended) MusicSyncAction.PAUSE else MusicSyncAction.PLAY,
            nextState = MusicSyncState(
                failedSeeks = failedSeeks,
                backoffUntilMs = backoffUntil,
                lastSeekTargetMs = input.state.lastSeekTargetMs,
                lastSeekAtMs = input.state.lastSeekAtMs
            )
        )
    }
    return decision(
        MusicSyncAction.SEEK_AND_PLAY, target,
        MusicSyncState(
            failedSeeks = failedSeeks,
            backoffUntilMs = backoffUntil,
            lastSeekTargetMs = target,
            lastSeekAtMs = input.nowMs
        )
    )
}

/**
 * Durasi file musik minimal yang dibutuhkan jendela audio:
 * offset mulai + panjang jendela. Cache yang durasinya jauh di bawah
 * ini patut dicurigai terpotong.
 */
fun neededAudioDurationMs(
    audioStartMs: Long,
    timelineStartMs: Long,
    timelineEndMs: Long,
    templateDurationMs: Long
): Long {
    val windowStart = timelineStartMs.coerceAtLeast(0L)
    val windowEnd = if (timelineEndMs > windowStart) timelineEndMs
    else templateDurationMs.coerceAtLeast(windowStart)
    return audioStartMs.coerceAtLeast(0L) +
        (windowEnd - windowStart).coerceAtLeast(0L)
}

/** Toleransi durasi cache vs kebutuhan (estimasi ADTS bisa meleset). */
const val AUDIO_DURATION_TOLERANCE_MS = 750L

/**
 * Cache audio lama boleh dipakai?
 * - Ukuran 0 / tidak sama dengan ukuran tervalidasi -> tidak.
 * - Punya catatan validasi (unduhan utuh terverifikasi Content-Length
 *   atau durasi) dan ukuran cocok -> boleh, walau durasinya pendek:
 *   file aslinya memang bisa lebih pendek dari jendela (musik habis
 *   sebelum video), itu bukan cache rusak dan jangan unduh ulang
 *   selamanya.
 * - Tanpa catatan validasi (cache lama dari penulisan tidak atomik):
 *   durasi tidak terbaca atau jauh di bawah kebutuhan -> invalidasi,
 *   unduh ulang sekali secara tervalidasi.
 */
fun audioCacheUsable(
    cachedBytes: Long,
    validatedBytes: Long?,
    cachedDurationMs: Long?,
    neededDurationMs: Long
): Boolean {
    if (cachedBytes <= 0L) return false
    if (validatedBytes != null && validatedBytes > 0L) {
        return cachedBytes == validatedBytes
    }
    val duration = cachedDurationMs?.takeIf { it > 0L } ?: return false
    if (neededDurationMs <= 0L) return true
    return duration >= neededDurationMs - AUDIO_DURATION_TOLERANCE_MS
}

/**
 * Unduhan audio baru dianggap utuh?
 * - Byte tertulis harus > 0 dan sama persis dengan Content-Length
 *   bila server mengirimnya.
 * - Bila Content-Length cocok, file utuh walau durasi pendek (aslinya
 *   memang pendek).
 * - Tanpa Content-Length, durasi yang jauh di bawah kebutuhan berarti
 *   unduhan patut dicurigai terpotong -> jangan jadikan cache.
 */
fun audioDownloadComplete(
    bytesWritten: Long,
    contentLength: Long,
    durationMs: Long?,
    neededDurationMs: Long
): Boolean {
    if (bytesWritten <= 0L) return false
    if (contentLength > 0L) return bytesWritten == contentLength
    val duration = durationMs?.takeIf { it > 0L } ?: return false
    if (neededDurationMs <= 0L) return true
    return duration >= neededDurationMs - AUDIO_DURATION_TOLERANCE_MS
}
