package com.pranav.ytmposterwidget.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.pranav.ytmposterwidget.media.MediaTrackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

private val Context.trackCacheDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "ytm_track_cache"
)

/**
 * Persists the latest YouTube Music track metadata in DataStore Preferences
 * and caches the latest album art Bitmap to internal filesDir (last_album_art.png)
 * so the home-screen widget survives when YouTube Music is closed.
 */
object TrackCacheStore {

    private const val TAG = "YTM_CACHE"
    private const val ALBUM_ART_FILENAME = "last_album_art.png"

    private val KEY_TITLE = stringPreferencesKey("title")
    private val KEY_ARTIST = stringPreferencesKey("artist")
    private val KEY_ALBUM = stringPreferencesKey("album")
    private val KEY_DURATION_MS = longPreferencesKey("duration_ms")
    private val KEY_POSITION_MS = longPreferencesKey("position_ms")
    private val KEY_IS_PLAYING = booleanPreferencesKey("is_playing")
    private val KEY_IS_LIKED = intPreferencesKey("is_liked") // -1 = unknown, 0 = false, 1 = true
    private val KEY_HAS_CACHED_ART = booleanPreferencesKey("has_cached_art")
    private val KEY_ART_SIGNATURE = intPreferencesKey("art_signature")

    @Volatile
    private var lastSavedArtSignature: Int? = null

    suspend fun save(context: Context, state: MediaTrackState) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val art = state.albumArtBitmap
        val artSignature = computeArtSignature(state, art)

        val artSaved = if (art != null && artSignature != lastSavedArtSignature) {
            writeAlbumArt(appContext, art).also { ok ->
                if (ok) lastSavedArtSignature = artSignature
            }
        } else {
            art != null && artFile(appContext).exists()
        }

        val likedInt = when (state.isLiked) {
            true -> 1
            false -> 0
            null -> -1
        }

        runCatching {
            appContext.trackCacheDataStore.edit { prefs ->
                prefs[KEY_TITLE] = state.title
                prefs[KEY_ARTIST] = state.artist
                prefs[KEY_ALBUM] = state.album
                prefs[KEY_DURATION_MS] = state.durationMs
                prefs[KEY_POSITION_MS] = state.positionMs.coerceAtLeast(0L)
                prefs[KEY_IS_PLAYING] = state.isPlaying
                prefs[KEY_IS_LIKED] = likedInt
                prefs[KEY_HAS_CACHED_ART] = artSaved
                prefs[KEY_ART_SIGNATURE] = artSignature
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed to persist track cache to DataStore", e)
        }
    }

    /**
     * Loads the last persisted track state and cached album art Bitmap.
     * Returned with hasActiveSession = false and isPlaying = false since it's offline cache.
     */
    suspend fun load(context: Context): MediaTrackState? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val prefs = runCatching { appContext.trackCacheDataStore.data.first() }.getOrNull()
            ?: return@withContext null

        val title = prefs[KEY_TITLE].orEmpty()
        val artist = prefs[KEY_ARTIST].orEmpty()
        val album = prefs[KEY_ALBUM].orEmpty()
        val hasCachedArt = prefs[KEY_HAS_CACHED_ART] ?: false

        if (title.isBlank() && artist.isBlank() && !hasCachedArt) {
            return@withContext null
        }

        val artBitmap = if (hasCachedArt) readAlbumArt(appContext) else null
        lastSavedArtSignature = prefs[KEY_ART_SIGNATURE]

        val isLiked = when (prefs[KEY_IS_LIKED] ?: -1) {
            1 -> true
            0 -> false
            else -> null
        }

        MediaTrackState(
            hasActiveSession = false,
            title = title,
            artist = artist,
            album = album,
            durationMs = prefs[KEY_DURATION_MS] ?: 0L,
            positionMs = prefs[KEY_POSITION_MS] ?: 0L,
            lastPositionUpdateTimeMs = 0L,
            playbackSpeed = 0f,
            isPlaying = false,
            albumArtBitmap = artBitmap,
            availableCustomActions = emptyList(),
            isLiked = isLiked
        )
    }

    private fun artFile(context: Context): File = File(context.filesDir, ALBUM_ART_FILENAME)

    private fun writeAlbumArt(context: Context, bitmap: Bitmap): Boolean {
        return runCatching {
            val file = artFile(context)
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
            true
        }.onFailure { e ->
            Log.w(TAG, "Failed to write $ALBUM_ART_FILENAME", e)
        }.getOrDefault(false)
    }

    private fun readAlbumArt(context: Context): Bitmap? {
        val file = artFile(context)
        if (!file.exists()) return null
        return runCatching {
            BitmapFactory.decodeFile(file.absolutePath)
        }.onFailure { e ->
            Log.w(TAG, "Failed to read $ALBUM_ART_FILENAME", e)
        }.getOrNull()
    }

    private fun computeArtSignature(state: MediaTrackState, bitmap: Bitmap?): Int {
        if (bitmap == null) return 0
        var hash = state.title.hashCode()
        hash = 31 * hash + state.artist.hashCode()
        hash = 31 * hash + bitmap.width
        hash = 31 * hash + bitmap.height
        hash = 31 * hash + bitmap.generationId
        return hash
    }
}
