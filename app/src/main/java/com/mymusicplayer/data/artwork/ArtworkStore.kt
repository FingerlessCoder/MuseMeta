package com.mymusicplayer.data.artwork

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Single source of truth for where album and artist artwork lives on disk.
 *
 * Why not `cacheDir`: artwork paths are surfaced through the whole UI (and were
 * previously persisted into the Room DB as absolute `cacheDir` paths). The OS,
 * "Clear cache", storage cleaners and low-storage eviction can delete `cacheDir`
 * at any time, while the database (in `databases/`) survives — so every cover
 * vanished at once and could never recover.
 *
 * `noBackupFilesDir` is durable across cache purges and excluded from cloud
 * backup, so multi-megabyte artwork is never pushed to the user's Drive.
 *
 * Art paths are DERIVED from ids (`{id}.jpg`) and resolved on read, so a stale
 * absolute path can never be handed to the UI.
 */
object ArtworkStore {

    private const val TAG = "ArtworkStore"
    private const val ROOT_DIR = "artwork"
    private const val ALBUM_DIR = "album_art"
    private const val ARTIST_DIR = "artist_art"
    private const val MIGRATION_MARKER = ".migrated_from_cache"

    /**
     * Bumped whenever files on disk change (art re-extracted, artist image
     * fetched/cleared). UI memos (e.g. the artist-art map) key off this so they
     * re-resolve instead of handing out paths that no longer exist.
     */
    private val _generation = MutableStateFlow(0)
    val generation: StateFlow<Int> = _generation.asStateFlow()

    fun bumpGeneration() {
        _generation.value += 1
    }

    // ── Directories ──────────────────────────────────────────────────────────

    fun albumArtDir(context: Context): File = ensureDir(context, ALBUM_DIR)

    fun artistArtDir(context: Context): File = ensureDir(context, ARTIST_DIR)

    // ── Files ────────────────────────────────────────────────────────────────

    fun albumArtFile(context: Context, albumId: Long): File =
        File(ensureDir(context, ALBUM_DIR), "$albumId.jpg")

    fun artistArtFile(context: Context, artistId: Long): File =
        File(ensureDir(context, ARTIST_DIR), "$artistId.jpg")

    /** Negative-cache marker for "we looked and this artist has no image". */
    fun artistNoImageMarker(context: Context, artistId: Long): File =
        File(ensureDir(context, ARTIST_DIR), "$artistId.none")

    // ── Existence-aware resolution (callers get a valid path or null) ────────

    fun albumArtPath(context: Context, albumId: Long): String? =
        albumArtFile(context, albumId).takeIf { it.isFile }?.absolutePath

    fun artistArtPath(context: Context, artistId: Long): String? =
        artistArtFile(context, artistId).takeIf { it.isFile }?.absolutePath

    fun albumArtExists(context: Context, albumId: Long): Boolean =
        albumArtFile(context, albumId).isFile

    // ── Legacy cacheDir migration ────────────────────────────────────────────

    /**
     * One-shot copy of artwork still sitting in the old `cacheDir` layout into
     * the durable layout, so an install that still has a populated cache does
     * not have to re-extract every cover from the audio files. Safe to call on
     * every launch; it no-ops after the first successful run.
     */
    fun migrateFromCacheIfNeeded(context: Context) {
        val root = File(context.noBackupFilesDir, ROOT_DIR)
        if (File(root, MIGRATION_MARKER).exists()) return
        try {
            copyMissing(File(context.cacheDir, ALBUM_DIR), File(root, ALBUM_DIR))
            copyMissing(File(context.cacheDir, ARTIST_DIR), File(root, ARTIST_DIR))
            runCatching { root.mkdirs(); File(root, MIGRATION_MARKER).createNewFile() }
        } catch (e: Exception) {
            Log.w(TAG, "Artwork cacheDir migration failed; will retry next launch", e)
        }
    }

    private fun copyMissing(from: File, to: File) {
        val files = from.listFiles() ?: return
        if (files.isEmpty()) return
        to.mkdirs()
        for (file in files) {
            if (!file.isFile) continue
            val dest = File(to, file.name)
            if (dest.exists()) continue
            runCatching { file.copyTo(dest, overwrite = false) }
        }
    }

    private fun ensureDir(context: Context, name: String): File {
        val dir = File(File(context.noBackupFilesDir, ROOT_DIR), name)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }
}
