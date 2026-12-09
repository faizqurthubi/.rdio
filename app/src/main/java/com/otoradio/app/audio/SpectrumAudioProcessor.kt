package com.otoradio.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Menyalurkan level spektrum audio yang SEDANG diputar ke UI.
 * Satu-satunya objek yang ditulis dari audio thread; UI hanya membaca [levels]/[peaks].
 */
object SpectrumBus {

    const val BANDS = 28

    private val _levels = MutableStateFlow(FloatArray(BANDS))
    val levels: StateFlow<FloatArray> = _levels

    /** Puncak tiap pita yang ditahan lalu meluruh (untuk cap/garis puncak di UI). */
    private val _peaks = MutableStateFlow(FloatArray(BANDS))
    val peaks: StateFlow<FloatArray> = _peaks

    @Volatile private var lastPublish = 0L

    fun publish(values: FloatArray, peaks: FloatArray) {
        val now = System.currentTimeMillis()
        if (now - lastPublish < 40) return      // ±25 pembaruan/detik
        lastPublish = now
        if (values.size == BANDS) _levels.value = values
        if (peaks.size == BANDS) _peaks.value = peaks
    }

    fun clear() {
        _levels.value = FloatArray(BANDS)
        _peaks.value = FloatArray(BANDS)
    }
}

/**
 * AudioProcessor yang menyadap PCM tepat sebelum masuk speaker, menghitung spektrum,
 * lalu meneruskan audio apa adanya. Tidak butuh izin RECORD_AUDIO seperti
 * `android.media.audiofx.Visualizer`.
 *
 * Perbaikan jitter (Bug 5, 2026-12-09) — yang diubah dari versi 1.4/1.5:
 * 1. Jendela analisis 1024 sampel (23 ms) tanpa overlap -> 4096 sampel (±93 ms)
 *    dengan hop 40 ms (overlap ±57%). Jendela pendek tanpa overlap membuat tiap
 *    frame FFT hampir tidak berkorelasi dengan frame sebelumnya -> batang bergetar.
 * 2. Strided sampling (`frame = i * frames / fftSize`) diganti sampel KONTIGU yang
 *    paling baru. Strided sampling adalah desimasi tanpa filter anti-alias: kalau
 *    buffer 4096 frame, tiap sampel ke-4 diambil -> frekuensi tinggi terlipat
 *    (aliasing) ke pita bawah. Kalau buffer kecil, indeks dijepit dan sampel
 *    ujung terduplikasi. Keduanya menambah noise pada FFT.
 * 3. Smoothing per-panggilan (koefisien tetap per buffer, cadence tak terkontrol)
 *    diganti [SpectrumMath.SpectrumSmoother] berbasis WAKTU (attack 50 ms /
 *    release 300 ms + peak hold). Perilaku kini sama berapa pun ukuran buffer
 *    yang dikirim ExoPlayer.
 * 4. Sample rate tidak lagi hard-coded 44_100 — dipakai sample rate keluaran
 *    sebenarnya dari [onConfigure] (sebagian device mengeluarkan 48 kHz).
 * 5. PCM float (ENCODING_PCM_FLOAT) kini ditangani eksplisit. Sebelumnya kode
 *    selalu membaca sebagai short 16-bit; kalau rantai mengirim float, spektrum
 *    yang dihasilkan adalah sampah (bar ngaco total di sebagian device).
 *
 * Biaya: satu FFT 4096 tiap 40 ms (±25/detik) + salinan ring buffer — jauh di
 * bawah 1% CPU satu core; tidak ada alokasi di luar array yang dipakai ulang,
 * kecuali array hasil `bands()`/`update()` yang memang diterbitkan ke UI.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SpectrumAudioProcessor(
    private val bandCount: Int = SpectrumBus.BANDS,
    private val fftSize: Int = 4096,
    private val analyzeIntervalMs: Long = 40L
) : BaseAudioProcessor() {

    // Buffer linier mono (downmix). Cukup untuk 1 jendela FFT + 1 hop analisis;
    // sampel tertua dibuang (digeser) kalau buffer sempat penuh.
    private val ring = FloatArray(fftSize * 2)
    private var ringCount = 0
    private val window = FloatArray(fftSize)
    private val smoother = SpectrumMath.SpectrumSmoother(bandCount)

    private var channels = 2
    private var sampleRate = 44_100
    private var encoding = C.ENCODING_PCM_16BIT
    private var lastAnalyzeMs = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        sampleRate = inputAudioFormat.sampleRate.takeIf { it > 0 } ?: 44_100
        encoding = inputAudioFormat.encoding
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        appendMono(inputBuffer.asReadOnlyBuffer())
        maybeAnalyze()
        val size = inputBuffer.remaining()
        if (size == 0) return
        // Teruskan audio apa adanya: salin ke output buffer milik BaseAudioProcessor.
        val out = replaceOutputBuffer(size)
        out.put(inputBuffer)
        out.flip()
    }

    override fun onFlush() {
        ringCount = 0
        smoother.reset()
        lastAnalyzeMs = 0L
    }

    override fun onReset() {
        ringCount = 0
        smoother.reset()
        lastAnalyzeMs = 0L
        SpectrumBus.clear()
    }

    /** Jumlah sampel mono dalam satu hop analisis (40 ms pada sample rate aktif). */
    private fun hopSamples(): Int =
        (sampleRate * analyzeIntervalMs / 1000L).toInt().coerceAtLeast(1)

    /** Downmix buffer ke mono (-1..1) lalu tempel ke ring buffer. */
    private fun appendMono(buffer: ByteBuffer) {
        // appendShorts/appendFloats melakukan compaction sendiri bila ring penuh,
        // lalu menulis pada posisi ringCount; di sini ringCount hanya dimajukan.
        val frames = when (encoding) {
            C.ENCODING_PCM_FLOAT -> appendFloats(buffer)
            else -> appendShorts(buffer)
        }
        ringCount += frames
    }

    private fun appendShorts(buffer: ByteBuffer): Int {
        val shorts = buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val totalFrames = shorts.remaining() / channels
        if (totalFrames <= 0) return 0
        // Satu buffer tidak pernah lebih besar dari ring: kalau sampai terjadi,
        // hanya sebesar ring (sampel terakhir) yang dipakai.
        val frames = minOf(totalFrames, ring.size)
        val skip = totalFrames - frames
        val start = shorts.position() + skip * channels
        // Compaction dulu bila perlu, baru tulis pada posisi yang benar.
        if (ringCount + frames > ring.size) {
            val drop = (ringCount + frames - ring.size).coerceIn(0, ringCount)
            System.arraycopy(ring, drop, ring, 0, ringCount - drop)
            ringCount -= drop
        }
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += shorts.get(start + i * channels + c).toFloat()
            }
            ring[ringCount + i] = sum / channels / 32768f
        }
        return frames
    }

    private fun appendFloats(buffer: ByteBuffer): Int {
        val floats = buffer.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val totalFrames = floats.remaining() / channels
        if (totalFrames <= 0) return 0
        val frames = minOf(totalFrames, ring.size)
        val skip = totalFrames - frames
        val start = floats.position() + skip * channels
        if (ringCount + frames > ring.size) {
            val drop = (ringCount + frames - ring.size).coerceIn(0, ringCount)
            System.arraycopy(ring, drop, ring, 0, ringCount - drop)
            ringCount -= drop
        }
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += floats.get(start + i * channels + c)
            }
            ring[ringCount + i] = (sum / channels).coerceIn(-1f, 1f)
        }
        return frames
    }

    /** Analisis terjadwal: tiap 40 ms, atas fftSize sampel TERBARU (overlap ±57%). */
    private fun maybeAnalyze() {
        if (ringCount < fftSize) return
        val now = System.currentTimeMillis()
        val dtMs = if (lastAnalyzeMs == 0L) {
            analyzeIntervalMs
        } else {
            (now - lastAnalyzeMs).coerceIn(0L, 1000L)
        }
        if (lastAnalyzeMs != 0L && now - lastAnalyzeMs < analyzeIntervalMs) return
        lastAnalyzeMs = now

        // Jendela = fftSize sampel terbaru, kontigu (bukan strided sampling).
        val base = ringCount - fftSize
        for (i in 0 until fftSize) window[i] = ring[base + i]

        val raw = SpectrumMath.bands(window, sampleRate, bandCount)
        val (levels, peaks) = smoother.update(raw, dtMs.toFloat())
        SpectrumBus.publish(levels, peaks)

        // Geser jendela: buang satu hop sampel tertua.
        val hop = hopSamples().coerceAtMost(ringCount)
        System.arraycopy(ring, hop, ring, 0, ringCount - hop)
        ringCount -= hop
    }
}
