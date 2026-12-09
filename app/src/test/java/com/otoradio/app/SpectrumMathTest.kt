package com.otoradio.app

import com.otoradio.app.audio.SpectrumMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * Regresi untuk bug 1.4: semua batang spektrum mentok penuh karena magnitudo FFT
 * tidak dinormalisasi (puncak ±N/4 sehingga dB melampaui batas atas).
 *
 * Ditambah regresi Bug 5 (2026-12-09, jitter): smoothing harus berbasis waktu
 * (attack cepat / release pelan), lonjakan sesaat tidak boleh membuat batang
 * melonjak penuh, dan peak hold harus menahan lalu meluruh. Ambang-ambang di
 * bawah diverifikasi secara numerik lewat simulasi Python
 * (otoradio-bugfixes/bug5-spectrum/sim-spectrum.py) sebelum ditulis di sini.
 */
class SpectrumMathTest {

    private val sampleRate = 44_100
    private val n = 1024

    private fun sine(freq: Double, amplitude: Double = 0.5): FloatArray =
        FloatArray(n) { (amplitude * sin(2 * PI * freq * it / sampleRate)).toFloat() }

    private fun peakBand(levels: FloatArray): Int =
        levels.indices.maxByOrNull { levels[it] } ?: -1

    // ---- 6 test lama (1.4/1.5), tidak diubah — harus tetap lolos dengan agregasi RMS ----

    @Test
    fun heningMenghasilkanSemuaNol() {
        val levels = SpectrumMath.bands(FloatArray(n), sampleRate, 28)
        assertTrue(levels.all { it == 0f })
    }

    @Test
    fun sinusTidakMentokPenuh() {
        // Amplitudo 0.5 (-6 dB) tidak boleh menghasilkan level 1.0 di semua pita.
        val levels = SpectrumMath.bands(sine(1000.0), sampleRate, 28)
        assertTrue("tidak boleh ada pita yang mentok", levels.all { it < 1.0f })
        assertTrue("pita terkuat harus jelas", levels.max() > 0.55f)
        assertTrue("pita lain harus rendah", levels.min() < 0.5f)
    }

    @Test
    fun semuaPitaTidakSamaRata() {
        val levels = SpectrumMath.bands(sine(1000.0), sampleRate, 28)
        val distinct = levels.map { (it * 20).toInt() }.distinct().size
        assertTrue("bentuk harus bervariasi, bukan blok rata", distinct >= 3)
    }

    @Test
    fun frekuensiRendahDanTinggiJatuhDiPitaBerbeda() {
        val low = peakBand(SpectrumMath.bands(sine(150.0), sampleRate, 28))
        val mid = peakBand(SpectrumMath.bands(sine(1000.0), sampleRate, 28))
        val high = peakBand(SpectrumMath.bands(sine(9000.0), sampleRate, 28))
        assertTrue("150 Hz harus di pita bawah", low <= 6)
        assertTrue("1 kHz harus di tengah", mid in 8..18)
        assertTrue("9 kHz harus di pita atas", high >= 22)
        assertTrue("urutan naik", low < mid && mid < high)
    }

    @Test
    fun amplitudoLebihBesarMenghasilkanLevelLebihTinggi() {
        val quiet = SpectrumMath.bands(sine(1000.0, 0.05), sampleRate, 28).max()
        val loud = SpectrumMath.bands(sine(1000.0, 0.9), sampleRate, 28).max()
        assertTrue("sinyal kuat > sinyal lemah", loud > quiet + 0.2f)
        assertTrue("sinyal kuat tetap < 1", loud <= 1f)
    }

    @Test
    fun jumlahPitaSesuaiPermintaan() {
        assertEquals(20, SpectrumMath.bands(sine(440.0), sampleRate, 20).size)
    }

    // ---- 6 test baru (Bug 5, jitter) ----

    @Test
    fun lonjakanSesaatTidakMembuatBatangMelonjakPenuh() {
        // Satu frame 40 ms bernilai 1.0 (transient/klik acak) tidak boleh membuat
        // batang langsung penuh: attack 50 ms hanya mengangkatnya ke ~0,55.
        val smoother = SpectrumMath.SpectrumSmoother(28)
        val (levels, _) = smoother.update(FloatArray(28) { 1f }, 40f)
        assertTrue("lonjakan 1 frame tidak boleh melonjak penuh", levels.all { it < 0.70f })
        assertTrue("tapi harus tetap merespons", levels.all { it > 0.3f })
    }

    @Test
    fun naikCepatTurunPelan() {
        // Inti perbaikan jitter: ketukan naik cepat, tapi jatuhnya pelan.
        val smoother = SpectrumMath.SpectrumSmoother(28)
        var out = smoother.update(FloatArray(28) { 1f }, 40f)
        repeat(3) { out = smoother.update(FloatArray(28) { 1f }, 40f) }
        assertTrue("naik: setelah 160 ms target 1.0 harus > 0.90", out.levels.all { it > 0.90f })
        repeat(3) { out = smoother.update(FloatArray(28), 40f) }
        assertTrue("turun: setelah 120 ms target 0 masih > 0.50", out.levels.all { it > 0.50f })
        // ...dan turunnya monoton (tidak bergetar naik-turun).
        var prev = out.levels[0]
        repeat(3) {
            out = smoother.update(FloatArray(28), 40f)
            assertTrue("turun harus monoton", out.levels[0] < prev)
            prev = out.levels[0]
        }
    }

    @Test
    fun smoothingTergantungWaktuBukanJumlahPanggilan() {
        // Bukti perbaikan akar masalah: hasil smoothing ditentukan SELISIH WAKTU,
        // bukan berapa kali fungsi dipanggil. 10 langkah 10 ms == 1 langkah 100 ms.
        val target = FloatArray(28) { 1f }
        var a = FloatArray(28)
        repeat(10) { a = SpectrumMath.smoothBands(a, target, 10f) }
        val b = SpectrumMath.smoothBands(FloatArray(28), target, 100f)
        for (i in a.indices) {
            assertEquals("langkah kecil vs besar harus sama", a[i].toDouble(), b[i].toDouble(), 0.02)
        }
    }

    @Test
    fun smoothingTidakOvershoot() {
        // Satu-pole low-pass tidak pernah melampaui target maupun nilai sebelumnya.
        val smoother = SpectrumMath.SpectrumSmoother(28)
        var prev = 0f
        for (t in listOf(0.3f, 0.9f, 0.1f, 0.7f, 0f, 1f, 0.5f)) {
            val (levels, _) = smoother.update(FloatArray(28) { t }, 40f)
            val v = levels[0]
            assertTrue(
                "harus di antara $prev dan $t, dapat $v",
                v >= minOf(prev, t) - 1e-6f && v <= maxOf(prev, t) + 1e-6f
            )
            prev = v
        }
    }

    @Test
    fun peakHoldMenahanLaluMeluruh() {
        // Puncak ditahan sesaat (mata sempat membaca), lalu meluruh ~0,5/detik.
        val smoother = SpectrumMath.SpectrumSmoother(28)
        smoother.update(FloatArray(28) { 0.8f }, 40f)
        val (_, peaks1) = smoother.update(FloatArray(28), 40f)
        assertTrue("peak menahan setelah spike", peaks1.all { it >= 0.75f })
        var peaks = peaks1
        repeat(25) { peaks = smoother.update(FloatArray(28), 40f).peaks }
        assertTrue("peak meluruh ~0,5/detik setelah 1 detik", peaks.all { it in 0.2f..0.4f })
    }

    @Test
    fun steadyStateMencapaiTarget() {
        // Sinyal konstan harus berakhir tepat di target, tanpa osilasi.
        val smoother = SpectrumMath.SpectrumSmoother(28)
        var out = smoother.update(FloatArray(28) { 0.6f }, 40f)
        repeat(50) { out = smoother.update(FloatArray(28) { 0.6f }, 40f) }
        assertTrue(out.levels.all { it in 0.59f..0.61f })
    }
}
