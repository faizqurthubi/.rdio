package com.otoradio.app.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.otoradio.app.audio.SpectrumBus
import com.otoradio.app.audio.SpectrumMath
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.sin

/**
 * Spektrum audio sungguhan untuk siaran langsung.
 *
 * Sumber datanya [SpectrumBus] yang diisi [com.otoradio.app.audio.SpectrumAudioProcessor]
 * dari PCM yang benar-benar dikirim ke speaker. Bila belum ada sinyal (mis. audio belum
 * mulai), tampil datar. Batang memenuhi lebar layar dengan lebar sama rata.
 *
 * Perbaikan jitter (Bug 5, 2026-12-09):
 * - Smoothing UI yang lama memakai koefisien per-tick (`0.3/0.7` naik, `0.7/0.3`
 *   turun) — diganti [SpectrumMath.smoothBands] berbasis WAKTU (attack 60 ms /
 *   release 200 ms pada tick 50 ms), supaya konsisten dengan lapisan processor.
 * - Cap puncak: garis tipis 2 dp di posisi peak hold (dari [SpectrumBus.peaks],
 *   meluruh 0,5 level/detik) supaya puncak ketukan tetap terbaca.
 * - Riak fallback kini dipicu saat tidak ada sinyal sama sekali (semua pita ~0),
 *   bukan saat ukuran array tidak cocok — kondisi lama tidak pernah terjadi
 *   (live selalu 28 pita) sehingga riak itu kode mati.
 *
 * Perbaikan kontainer bergerak (Bug 7, 2026-12-09) — spektrum digambar di Canvas:
 * - Versi lama memakai `Row` berisi 28 `Box`, tiap `Box` berisi batang yang
 *   tingginya berubah (`fullHeight * level`) plus garis puncak dengan
 *   `offset(y = -(fullHeight * peak))`. Setiap tick 50 ms, `shown` berubah,
 *   semua `Box` itu diukur-ulang dan dipindah-pindah — re-measurement itu
 *   merambat ke `Column` NowPlayingScreen dan menggeser kontainer di atasnya
 *   (artwork `BoxWithConstraints(weight(1f))` + judul), sehingga kontainer
 *   tampak "bernapas" mengikuti spektrum.
 * - Versi baru memakai satu `Canvas` berukuran TETAP (`fillMaxWidth()` +
 *   tinggi tetap `fullHeight`). Ke-28 batang + garis puncak DIGAMBAR di dalam
 *   `onDraw` — yang berubah hanya piksel di dalam canvas, tidak pernah ukuran
 *   layout. Perubahan `shown` hanya menginvalidasi gambar (draw), bukan
 *   measure/layout, jadi kontainer tidak bisa lagi bergerak.
 * - Pendekatan ini meniru prinsip visualizer Svara (app.js `drawWave` +
 *   style.css `canvas.spec { width: 100%; height: 34px; }`): elemen canvas
 *   berukuran tetap, spektrum hanya digambar di dalamnya. Diterjemahkan ke
 *   Compose `Canvas` — bukan menyalin kode web Svara.
 */
@Composable
fun AudioSpectrum(
    active: Boolean,
    modifier: Modifier = Modifier,
    barCount: Int = 28,
    barColor: Color = Color.White,
    fullHeight: Dp = 28.dp
) {
    val live by SpectrumBus.levels.collectAsState()
    val livePeaks by SpectrumBus.peaks.collectAsState()

    // Nilai yang ditampilkan; dianimasikan menuju data nyata agar tidak berkedip.
    var shown by remember { mutableStateOf(FloatArray(barCount)) }
    var fallbackPhase by remember { mutableStateOf(0f) }

    LaunchedEffect(active) {
        while (true) {
            val hasSignal = live.size == barCount && live.any { it > 0.01f }
            val target = when {
                hasSignal -> live
                active -> {
                    // Belum ada sampel audio: tampilkan riak tenang sebagai penanda "hidup".
                    fallbackPhase += 0.18f
                    FloatArray(barCount) { i ->
                        0.16f + 0.16f * abs(sin(fallbackPhase + i * 0.4f))
                    }
                }
                else -> FloatArray(barCount)
            }
            // Lapisan smoothing UI (ringan — processor sudah menghaluskan duluan),
            // berbasis waktu supaya tidak bergantung pada cadence tick.
            shown = SpectrumMath.smoothBands(
                prev = shown,
                target = target,
                dtMs = 50f,
                attackTauMs = 60f,
                releaseTauMs = 200f
            )
            delay(50)
        }
    }

    // Satu-satunya elemen layout: Canvas berukuran tetap. Semua batang + garis
    // puncak digambar di dalam onDraw, jadi tidak ada lagi child composable yang
    // tingginya berubah-ubah dan tidak ada re-measurement yang merambat ke parent.
    // State dibaca DI DALAM onDraw supaya perubahannya hanya menginvalidasi
    // gambar (draw), bukan komposisi/layout.
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(fullHeight)
    ) {
        val gapPx = 2.dp.toPx()
        val barWidth = (size.width - gapPx * (barCount - 1)) / barCount
        val barCorner = 2.dp.toPx()
        val peakHeightPx = 2.dp.toPx()
        val peakCorner = 1.dp.toPx()
        val barAlpha = if (active) 0.95f else 0.3f

        // Cap puncak: dari processor saat ada sinyal, dari batang itu sendiri saat riak.
        val hasSignal = live.size == barCount && live.any { it > 0.01f }
        val peaks = if (hasSignal) livePeaks else shown

        for (i in 0 until barCount) {
            val level = shown.getOrElse(i) { 0f }.coerceIn(0.02f, 1f)
            val barHeight = size.height * level
            val x = i * (barWidth + gapPx)
            // Batang: dari bawah, sudut membulat (sama seperti Box lama).
            drawRoundRect(
                color = barColor.copy(alpha = barAlpha),
                topLeft = Offset(x, size.height - barHeight),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barCorner, barCorner)
            )
            // Garis puncak (peak hold): menandai puncak terakhir sebelum meluruh.
            val peak = peaks.getOrElse(i) { 0f }.coerceIn(0f, 1f)
            if (active && peak > 0.03f) {
                val peakTop = (size.height - size.height * peak - peakHeightPx)
                    .coerceAtLeast(0f)
                drawRoundRect(
                    color = barColor.copy(alpha = 0.9f),
                    topLeft = Offset(x, peakTop),
                    size = Size(barWidth, peakHeightPx),
                    cornerRadius = CornerRadius(peakCorner, peakCorner)
                )
            }
        }
    }
}

/**
 * Status siaran:
 * - buffering  → spinner berputar + "MENYAMBUNG"
 * - berbunyi   → titik merah berpendar + "LIVE"
 * - selain itu → titik abu-abu + "OFFLINE"
 */
@Composable
fun LiveStatus(
    isPlaying: Boolean,
    isBuffering: Boolean,
    activeColor: Color = Color(0xFFFF5252),
    idleColor: Color = Color(0x99FFFFFF)
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        when {
            isBuffering -> {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.6.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer4()
                Text(
                    "MENYAMBUNG",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            isPlaying -> {
                LiveDot(color = activeColor)
                Spacer4()
                Text("LIVE", style = MaterialTheme.typography.labelSmall, color = activeColor)
            }
            else -> {
                Box(Modifier.size(9.dp).background(idleColor, CircleShape))
                Spacer4()
                Text(
                    "OFFLINE",
                    style = MaterialTheme.typography.labelSmall,
                    color = idleColor
                )
            }
        }
    }
}

@Composable
private fun Spacer4() {
    Box(Modifier.width(6.dp))
}

/** Titik berpendar: halo yang melebar lalu memudar. */
@Composable
fun LiveDot(color: Color = Color(0xFFFF5252), size: Dp = 9.dp) {
    val transition = rememberInfiniteTransition(label = "liveDot")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse"
    )
    Box(contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(size * (1.6f + pulse * 1.2f))
                .alpha((1f - pulse) * 0.5f)
                .background(color, CircleShape)
        )
        Box(Modifier.size(size).background(color, CircleShape))
    }
}
