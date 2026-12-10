package com.otoradio.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.otoradio.app.data.local.LogoStore
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.otoradio.app.data.model.Station

/** Gradien deterministik dari nama stasiun — pengganti artwork (stasiun radio tanpa cover). */
fun stationGradient(station: Station): Brush {
    val seed = station.accentSeed
    val h1 = (seed % 360).toFloat()
    val h2 = ((seed / 7) % 360).toFloat()
    val c1 = Color.hsv(h1, 0.45f, 0.92f)
    val c2 = Color.hsv(h2, 0.55f, 0.55f)
    return Brush.linearGradient(listOf(c1, c2))
}

fun stationInitials(station: Station): String =
    station.name.split(" ").filter { it.isNotBlank() }.take(2)
        .joinToString("") { it.first().uppercase() }

/**
 * Memuat logo stasiun secara asinkron sekali per path (LruCache di LogoStore).
 * Memakai LaunchedEffect (bukan produceState) agar ramah lint & mudah diuji.
 */
@Composable
fun rememberStationLogo(store: LogoStore?, assetPath: String?): ImageBitmap? {
    val state = remember(assetPath, store) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(assetPath, store) { state.value = store?.load(assetPath) }
    return state.value
}

/**
 * Ukuran tampil artwork (dp) supaya logo kecil tidak di-upscale sampai pecah.
 * Logo dibatasi maksimal [maxUpscale]x dari ukuran intrinsiknya (sisi terpanjang,
 * px -> dp menurut densitas layar); sisanya diisi gradien/plate. Logo besar
 * (>= ukuran tampil) tetap tampil penuh. Pure function — lihat ArtworkSizeTest.
 */
fun cappedArtworkDp(
    bitmapWidthPx: Int,
    bitmapHeightPx: Int,
    density: Float,
    requestedDp: Int,
    maxUpscale: Float = 2f,
): Int {
    if (bitmapWidthPx <= 0 || bitmapHeightPx <= 0 || density <= 0f) return requestedDp
    val intrinsicDp = maxOf(bitmapWidthPx, bitmapHeightPx) / density
    return minOf(requestedDp.toFloat(), intrinsicDp * maxUpscale).toInt().coerceAtLeast(1)
}

/** True bila bitmap jauh dari persegi — lebih aman Fit (utuh) daripada Crop (terpotong). */
fun isWideArtwork(bitmapWidthPx: Int, bitmapHeightPx: Int): Boolean {
    if (bitmapWidthPx <= 0 || bitmapHeightPx <= 0) return false
    val aspect = bitmapWidthPx.toFloat() / bitmapHeightPx
    return aspect > 1.3f || aspect < 1f / 1.3f
}

@Composable
fun StationArtwork(
    station: Station,
    size: Int,
    corner: Int = 16,
    modifier: Modifier = Modifier,
    logoStore: LogoStore? = null,
    /** Latar solid agar logo berlatar transparan tetap terbaca (dipakai mini player). */
    solidBackground: Color? = null,
    /** Piring di belakang logo. Logo katalog banyak yang garis hitam transparan:
     *  di atas permukaan gelap ia "menghilang", jadi diberi piring terang. */
    plateColor: Color? = null
) {
    val logo = rememberStationLogo(logoStore, station.logoAsset)
    Box(
        modifier = modifier
            .size(size.dp)
            .clip(RoundedCornerShape(corner.dp))
            .then(
                if (solidBackground != null) Modifier.background(solidBackground)
                else Modifier.background(stationGradient(station))
            ),
        contentAlignment = Alignment.Center
    ) {
        if (plateColor != null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(size.dp * 0.07f)
                    .clip(RoundedCornerShape((corner * 0.6f).dp))
                    .background(plateColor)
            )
        }
        val bmp = logo
        if (bmp != null) {
            // Logo kecil (mis. favicon 32-128 px) jangan dipaksa mengisi tile:
            // di layar xxhdpi itu berarti upscale 3-8x dan tampak pecah.
            // Logo lebar/sempit jangan di-Crop (isinya terpotong) — pakai Fit.
            val density = androidx.compose.ui.platform.LocalDensity.current.density
            val wide = isWideArtwork(bmp.width, bmp.height)
            val shownDp = cappedArtworkDp(bmp.width, bmp.height, density, size)
            val imgMod = if (shownDp < size) {
                Modifier.size(shownDp.dp)
            } else {
                Modifier
                    .fillMaxSize()
                    .padding(if (plateColor != null) size.dp * 0.14f else 0.dp)
            }
            // Backdrop (Bug 8): bila logo dibatasi cap dan tidak mengisi tile,
            // gambar logo yang sama secara full-bleed dan redup di belakang logo
            // tajam — tile terisi warna/gambar stasiun, bukan gradien kosong.
            // Hanya saat logo memang kecil; logo besar sudah mengisi tile.
            if (shownDp < size) {
                Image(
                    bitmap = bmp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(0.22f)
                )
            }
            Image(
                bitmap = bmp,
                contentDescription = station.name,
                contentScale = if (wide) ContentScale.Fit else ContentScale.Crop,
                modifier = imgMod
            )
        } else {
            Text(
                text = stationInitials(station),
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = (size * 0.32f).sp
            )
        }
    }
}

@Composable
fun StationRow(
    station: Station,
    isFavorite: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onMore: (() -> Unit)? = null,
    showFavorite: Boolean = true,
    logoStore: LogoStore? = null
) {
    Surface(
        color = if (isPlaying) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else Color.Transparent,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StationArtwork(station = station, size = 48, corner = 14, logoStore = logoStore)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = station.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = station.subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (showFavorite) IconButton(onClick = onToggleFavorite) {
                Icon(
                    imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = if (isFavorite) "Hapus favorit" else "Tambah favorit",
                    tint = if (isFavorite) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (onMore != null) {
                IconButton(onClick = onMore) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = "Lainnya")
                }
            }
        }
    }
}

@Composable
fun SectionHeader(title: String, action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        action?.invoke()
    }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, message: String, action: (@Composable () -> Unit)? = null) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(96.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.primary)
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(6.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (action != null) {
            Spacer(Modifier.height(16.dp))
            action()
        }
    }
}

@Composable
fun MiniPlayer(
    title: String,
    subtitle: String,
    station: Station?,
    isPlaying: Boolean,
    isBuffering: Boolean,
    onClick: () -> Unit,
    onToggle: () -> Unit,
    logoStore: LogoStore? = null,
    /** Diisi hanya bila antrean punya lebih dari satu stasiun. */
    onPrev: (() -> Unit)? = null,
    onNext: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(24.dp)),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
        shape = RoundedCornerShape(24.dp)
    ) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onClick)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (station != null) {
                    // Latar solid + cincin tipis: logo tidak lagi pudar ditelan warna dinamis.
                    StationArtwork(
                        station = station,
                        size = 48,
                        corner = 15,
                        logoStore = logoStore,
                        solidBackground = MaterialTheme.colorScheme.surfaceContainerLowest,
                        plateColor = Color.White
                    )
                } else {
                    Box(
                        Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                if (onPrev != null) {
                    IconButton(onClick = onPrev, modifier = Modifier.size(38.dp)) {
                        Icon(
                            Icons.Rounded.SkipPrevious,
                            contentDescription = "Sebelumnya",
                            modifier = Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(onClick = onToggle, modifier = Modifier.size(42.dp)) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (isPlaying) "Jeda" else "Putar",
                        modifier = Modifier.size(30.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                if (onNext != null) {
                    IconButton(onClick = onNext, modifier = Modifier.size(38.dp)) {
                        Icon(
                            Icons.Rounded.SkipNext,
                            contentDescription = "Berikutnya",
                            modifier = Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            AnimatedVisibility(visible = isBuffering) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                )
            }
        }
    }
}

@Composable
fun PillButton(text: String, onClick: () -> Unit, filled: Boolean = true) {
    val bg = if (filled) MaterialTheme.colorScheme.primary else Color.Transparent
    val fg = if (filled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(50),
        color = bg,
        border = if (filled) null else androidx.compose.foundation.BorderStroke(
            1.dp, MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text,
            color = fg,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
        )
    }
}

@Composable
fun AnimatedPlayFab(isPlaying: Boolean, isBuffering: Boolean, onClick: () -> Unit) {
    val scale by animateFloatAsState(
        targetValue = if (isBuffering) 0.92f else 1f,
        animationSpec = spring(dampingRatio = 0.6f),
        label = "fab-scale"
    )
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier
            .size((72 * scale).dp)
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = if (isPlaying) "Jeda" else "Putar",
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(36.dp)
            )
        }
    }
}
