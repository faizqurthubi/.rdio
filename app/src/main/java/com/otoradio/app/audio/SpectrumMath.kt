package com.otoradio.app.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Matematika spektrum, sengaja murni (tanpa kelas Android) supaya bisa diuji unit test.
 *
 * Catatan kalibrasi — ini yang salah di 1.4 dan membuat semua batang mentok penuh:
 * FFT dari sinus amplitudo `A` menghasilkan puncak sekitar `A * N / 4` (N = ukuran FFT).
 * Kalau nilai mentah itu langsung diubah ke dB, hasilnya ±+48 dB dan seluruh pita
 * mentok di batas atas. Karena itu magnitudo dinormalisasi dulu (`mag * 4 / N`) sehingga
 * berskala 0..1 seperti amplitudo audio, baru dipetakan ke dB.
 *
 * Catatan jitter (perbaikan Bug 5, 2026-12-09) — tiga sumber getar yang diperbaiki di sini:
 * 1. Agregasi pita memakai PEAK (bin terbesar). Peak adalah statistik paling berisik:
 *    satu transient acak langsung mengangkat seluruh pita. Sekarang memakai RMS
 *    (rata-rata energi) atas semua bin di pita — jauh lebih stabil, dan tetap lolos
 *    6 unit test lama (lihat SpectrumMathTest).
 * 2. Smoothing lama (di SpectrumAudioProcessor) memakai koefisien PER PANGGILAN
 *    (`0.3/0.7` naik, `0.80/0.20` turun) padahal cadence pemanggilan tidak terkontrol
 *    (tergantung ukuran buffer ExoPlayer). Pada ~100 panggilan/detik, "decay lambat"
 *    0.80/panggilan sebenarnya jatuh ke ~10% dalam 100 ms — jadi batang tetap berkedip.
 *    Sekarang smoothing BERBASIS WAKTU (satu-pole low-pass, alpha = 1 - exp(-dt/tau))
 *    sehingga perilakunya sama berapa pun cadence pemanggilnya.
 * 3. Peak hold: puncak tiap pita ditahan lalu meluruh linier 0,5 level/detik, supaya
 *    mata sempat "membaca" puncak sebelum batang turun.
 */
object SpectrumMath {

    const val DB_FLOOR = -58f
    const val DB_CEIL = 0f
    private const val SILENCE = 1e-7f

    /** Smoothing bawaan: naik cepat (tau ±50 ms), turun pelan (tau ±300 ms). */
    const val ATTACK_TAU_MS = 50f
    const val RELEASE_TAU_MS = 300f

    /** Peak hold meluruh 0,5 level/detik (dari 1,0 ke 0 dalam ±2 detik). */
    const val PEAK_DECAY_PER_SEC = 0.5f

    fun hannWindow(size: Int): FloatArray =
        FloatArray(size) { 0.5f - 0.5f * cos(2.0 * PI * it / (size - 1)).toFloat() }

    /**
     * @param samples PCM mono (sudah dinormalisasi ke -1..1), panjang = ukuran FFT
     * @return level per pita, masing-masing 0..1, terdistribusi logaritmis 60 Hz–14 kHz
     */
    fun bands(
        samples: FloatArray,
        sampleRate: Int,
        bandCount: Int,
        loHz: Float = 60f,
        hiHz: Float = 14_000f
    ): FloatArray {
        val n = samples.size
        val re = FloatArray(n)
        val im = FloatArray(n)
        val win = hannWindow(n)
        for (i in 0 until n) {
            re[i] = samples[i] * win[i]
            im[i] = 0f
        }
        fft(re, im)

        val binHz = sampleRate.toFloat() / n
        val hi = min(hiHz, sampleRate / 2f - binHz)
        val ratio = ln(hi / loHz)
        val out = FloatArray(bandCount)
        val norm = 4f / n          // skala magnitudo -> amplitudo 0..1

        for (band in 0 until bandCount) {
            val f0 = loHz * kotlin.math.exp(ratio * band / bandCount)
            val f1 = loHz * kotlin.math.exp(ratio * (band + 1) / bandCount)
            val b0 = max(1, (f0 / binHz).roundToInt())
            val b1 = max(b0 + 1, (f1 / binHz).roundToInt()).coerceAtMost(n / 2 - 1)

            // RMS atas semua bin di pita (bukan peak): energi rata-rata jauh lebih
            // stabil antar-frame daripada satu bin terbesar.
            var sumSq = 0f
            for (b in b0 until b1) {
                val mag = sqrt(re[b] * re[b] + im[b] * im[b]) * norm
                sumSq += mag * mag
            }
            val rms = sqrt(sumSq / (b1 - b0))
            val db = 20f * log10(rms.coerceAtLeast(SILENCE))
            out[band] = ((db - DB_FLOOR) / (DB_CEIL - DB_FLOOR)).coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * Smoothing satu-pole BERBASIS WAKTU (attack/release), fungsi murni.
     *
     * Tiap pita bergerak menuju target dengan konstanta waktu tau: naik memakai
     * [attackTauMs] (cepat, supaya ketukan terasa), turun memakai [releaseTauMs]
     * (pelan, supaya batang tidak berkedip). Karena alpha dihitung dari [dtMs]
     * yang sebenarnya (`alpha = 1 - exp(-dt/tau)`), hasil akhirnya sama berapa pun
     * cadence pemanggilannya — berbeda dengan koefisien per-panggilan yang lama.
     * Hasil selalu berada di antara prev dan target (tanpa overshoot).
     */
    fun smoothBands(
        prev: FloatArray,
        target: FloatArray,
        dtMs: Float,
        attackTauMs: Float = ATTACK_TAU_MS,
        releaseTauMs: Float = RELEASE_TAU_MS
    ): FloatArray {
        val out = FloatArray(prev.size)
        val dt = dtMs.coerceAtLeast(0f)
        for (i in prev.indices) {
            val t = target.getOrElse(i) { 0f }
            val tau = if (t > prev[i]) attackTauMs else releaseTauMs
            val alpha = (1f - exp(-dt / tau)).coerceIn(0f, 1f)
            out[i] = (prev[i] + alpha * (t - prev[i])).coerceIn(0f, 1f)
        }
        return out
    }

    /** Hasil satu langkah [SpectrumSmoother.update]: level halus + puncak yang ditahan. */
    data class SmoothedLevels(val levels: FloatArray, val peaks: FloatArray)

    /**
     * State smoothing per pita: attack/release berbasis waktu + peak hold.
     * Murni (tanpa Android), jadi bisa diuji unit test. Satu instance dipakai oleh
     * satu sumber (mis. satu SpectrumAudioProcessor); jangan dipakai bersamaan
     * dari dua thread.
     */
    class SpectrumSmoother(
        val bandCount: Int,
        private val attackTauMs: Float = ATTACK_TAU_MS,
        private val releaseTauMs: Float = RELEASE_TAU_MS,
        private val peakDecayPerSec: Float = PEAK_DECAY_PER_SEC
    ) {
        private val smoothed = FloatArray(bandCount)
        private val peaks = FloatArray(bandCount)

        /** @param dtMs milidetik sejak update sebelumnya (dipakai untuk alpha & peluruhan peak). */
        fun update(target: FloatArray, dtMs: Float): SmoothedLevels {
            val dt = dtMs.coerceAtLeast(0f)
            val decay = peakDecayPerSec * dt / 1000f
            val next = smoothBands(smoothed, target, dt, attackTauMs, releaseTauMs)
            for (i in 0 until bandCount) {
                smoothed[i] = next[i]
                val t = target.getOrElse(i) { 0f }
                peaks[i] = maxOf(t, smoothed[i], (peaks[i] - decay).coerceAtLeast(0f))
            }
            return SmoothedLevels(smoothed.copyOf(), peaks.copyOf())
        }

        fun reset() {
            smoothed.fill(0f)
            peaks.fill(0f)
        }

        fun levelsSnapshot(): FloatArray = smoothed.copyOf()
        fun peaksSnapshot(): FloatArray = peaks.copyOf()
    }

    /** FFT radix-2 in-place; panjang harus pangkat dua. */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wRe = cos(angle).toFloat()
            val wIm = sin(angle).toFloat()
            var i = 0
            while (i < n) {
                var curRe = 1f
                var curIm = 0f
                for (k in 0 until len / 2) {
                    val i0 = i + k
                    val i1 = i0 + len / 2
                    val uRe = re[i0]
                    val uIm = im[i0]
                    val vRe = re[i1] * curRe - im[i1] * curIm
                    val vIm = re[i1] * curIm + im[i1] * curRe
                    re[i0] = uRe + vRe
                    im[i0] = uIm + vIm
                    re[i1] = uRe - vRe
                    im[i1] = uIm - vIm
                    val nextRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nextRe
                }
                i += len
            }
            len = len shl 1
        }
    }
}
