package com.otoradio.app

import com.otoradio.app.ui.components.cappedArtworkDp
import com.otoradio.app.ui.components.isWideArtwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Aturan tampil logo (Bug 3 — logo pecah): logo kecil tidak boleh di-upscale
 * lebih dari 2x ukuran intrinsiknya, dan logo jauh-dari-persegi harus Fit,
 * bukan Crop. Angka-angka di sini mereplikasi kasus nyata katalog:
 * favicon 128 px di Now Playing ~320 dp pada layar xxhdpi (density 3.0)
 * berarti upscale 7.5x bila dipaksa mengisi penuh.
 */
class ArtworkSizeTest {

    @Test
    fun smallLogoIsCappedAtTwiceIntrinsicSize() {
        // 128 px @ density 3.0 = 42.7 dp intrinsik; maks 2x = ~85 dp, bukan 320 dp.
        assertEquals(85, cappedArtworkDp(128, 128, 3.0f, 320))
        // 192 px -> ~128 dp, bukan 320 dp.
        assertEquals(128, cappedArtworkDp(192, 192, 3.0f, 320))
    }

    @Test
    fun largeLogoFillsTheTile() {
        // 512 px @ density 3.0 = 170 dp intrinsik; 2x = 341 dp > 320 dp -> penuh.
        assertEquals(320, cappedArtworkDp(512, 512, 3.0f, 320))
        assertEquals(132, cappedArtworkDp(512, 512, 3.0f, 132))
    }

    @Test
    fun smallTilesCapToo() {
        // Favicon 48 px di baris daftar 48 dp @ 3.0: intrinsik 16 dp, maks 32 dp.
        assertEquals(32, cappedArtworkDp(48, 48, 3.0f, 48))
        // Logo 128 px di kartu grid 132 dp @ 3.0: maks ~85 dp.
        assertEquals(85, cappedArtworkDp(128, 128, 3.0f, 132))
    }

    @Test
    fun invalidInputFallsBackToRequestedSize() {
        assertEquals(100, cappedArtworkDp(0, 0, 3.0f, 100))
        assertEquals(100, cappedArtworkDp(128, 128, 0f, 100))
    }

    @Test
    fun wideAndTallLogosAreDetected() {
        assertTrue(isWideArtwork(192, 45))   // banner stasiun, kasus nyata
        assertTrue(isWideArtwork(256, 108))
        assertTrue(isWideArtwork(45, 192))   // logo vertikal
        assertFalse(isWideArtwork(192, 192))
        assertFalse(isWideArtwork(200, 180)) // hampir persegi -> tetap Crop
        assertFalse(isWideArtwork(0, 0))
    }
}
