package com.otoradio.app.playback

import com.otoradio.app.data.model.Station
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Jembatan state ringan antara RadioPlayerService dan UI (proses yang sama).
 * MediaController tetap jadi sumber kebenaran untuk state pemutaran.
 */
object PlaybackBus {
    val icyTitle = MutableStateFlow<String?>(null)
    val icyStation = MutableStateFlow<String?>(null)
    val lastError = MutableStateFlow<String?>(null)
    val reconnectAttempt = MutableStateFlow(0)
    val currentStation = MutableStateFlow<Station?>(null)
    val sleepDeadline = MutableStateFlow<Long?>(null)
    val bufferedPercent = MutableStateFlow(0)

    /**
     * Antrean konteks yang sedang aktif (Favorit / playlist / hasil cari / katalog).
     * Dipublikasikan MainViewModel.play() setiap kali memutar; dibaca RadioPlayerService
     * untuk tombol next/prev headset Bluetooth & notifikasi, karena MediaSession tidak
     * tahu antrean yang hanya hidup di ViewModel. Bila kosong, service memakai
     * repository.allStations() sebagai fallback (semantik yang sama seperti UI).
     */
    val queue = MutableStateFlow<List<Station>>(emptyList())
    /** Total byte audio yang diunduh sejak service dibuat (untuk "Hemat Data"). */
    val bytesLoadedSession = MutableStateFlow(0L)

    fun addBytesLoaded(n: Long) {
        if (n > 0) bytesLoadedSession.value += n
    }
}
