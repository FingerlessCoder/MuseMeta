package com.mymusicplayer

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.multidex.MultiDex
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.mymusicplayer.data.artwork.ArtworkStore
import com.mymusicplayer.data.scanner.MediaLibraryObserver
import com.mymusicplayer.data.scanner.ScanRepository
import com.mymusicplayer.data.preferences.SettingsDataStore
import com.mymusicplayer.di.appModule
import com.mymusicplayer.di.databaseModule
import com.mymusicplayer.domain.repository.MusicRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.jaudiotagger.tag.TagOptionSingleton
import org.koin.android.ext.koin.androidContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.context.startKoin

class MusicPlayerApp : Application(), ImageLoaderFactory, KoinComponent {
    private val musicRepository: MusicRepository by inject()
    private val settingsDataStore: SettingsDataStore by inject()
    private val scanRepository: ScanRepository by inject()
    private var mediaLibraryObserver: MediaLibraryObserver? = null

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        MultiDex.install(this)
    }

    override fun onCreate() {
        super.onCreate()
        TagOptionSingleton.getInstance().isAndroid = true
        startKoin {
            androidContext(this@MusicPlayerApp)
            modules(appModule, databaseModule)
        }
        mediaLibraryObserver = MediaLibraryObserver(this, musicRepository, settingsDataStore, scanRepository)
            .also { it.register() }
        repairArtworkOncePerProcess()
    }

    /**
     * Migrates art left behind in the old `cacheDir` layout and re-extracts
     * covers whose file is gone.
     *
     * Runs off the main thread, once per process, and never blocks startup. This
     * is the only self-heal for installs whose artwork was purged from
     * `cacheDir` by the OS: scans are incremental, so nothing else recovers it.
     */
    private fun repairArtworkOncePerProcess() {
        appScope.launch {
            runCatching { ArtworkStore.migrateFromCacheIfNeeded(this@MusicPlayerApp) }
                .onFailure { Log.w(TAG, "Artwork migration failed", it) }
            runCatching { scanRepository.reconcileMissingArt() }
                .onFailure { Log.w(TAG, "Artwork reconcile failed", it) }
        }
    }

    override fun newImageLoader(): ImageLoader {
        val memoryCache = MemoryCache.Builder(this)
            .maxSizePercent(0.25)
            .build()

        // Cache decoded album art in memory + disk so list rows don't re-decode
        // (and re-read from disk) the same art on every scroll reveal. DiskCache
        // stays in cacheDir deliberately: a purge only costs a re-decode.
        val diskCache = try {
            DiskCache.Builder()
                .directory(cacheDir.resolve("coil_disk_cache"))
                .maxSizeBytes(256L * 1024 * 1024)
                .build()
        } catch (e: Exception) {
            // e.g. no writable cacheDir — degrade to memory-only instead of
            // crashing the whole app while building its ImageLoader.
            Log.w(TAG, "Coil disk cache unavailable; using memory cache only", e)
            null
        }

        return ImageLoader.Builder(this)
            .memoryCache(memoryCache)
            .diskCache(diskCache)
            // Cover art is rewritten in place (same path, new bytes). Pinned to
            // true (Coil's default) so the last-modified time is part of the
            // memory cache key and a rewritten file is never served from a stale
            // decode. Local File data never reaches the disk cache.
            .addLastModifiedToFileCacheKey(true)
            .build()
    }

    companion object {
        private const val TAG = "MusicPlayerApp"
    }
}
