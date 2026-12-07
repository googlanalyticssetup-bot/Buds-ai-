package com.example.music

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.example.util.PermissionHealth

data class LocalAudioTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val displayName: String,
    val contentUri: Uri
) {
    val label: String
        get() = title.ifBlank { displayName.substringBeforeLast('.') }.ifBlank { "Audio Track" }
}

/**
 * Low-RAM Android MediaStore.Audio.Media searcher.
 * - Sorted by DATE_ADDED DESC
 * - Capped at MAX_QUEUE_TRACKS to keep memory overhead negligible (< 1 MB)
 * - Gracefully returns empty list if READ_MEDIA_AUDIO / READ_EXTERNAL_STORAGE is not granted
 */
object LocalMusicLibrary {

    private const val MAX_QUEUE_TRACKS = 120
    private const val MIN_DURATION_MS = 3_000L

    fun searchTracks(context: Context, query: String): List<LocalAudioTrack> {
        if (!PermissionHealth.hasAudioMedia(context)) {
            return emptyList()
        }

        val cleanQuery = query.trim()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION
        )

        val matched = queryMediaStore(
            context = context,
            projection = projection,
            query = cleanQuery,
            limit = MAX_QUEUE_TRACKS
        )

        if (cleanQuery.isEmpty() || matched.isEmpty()) {
            return matched
        }

        // Append additional library songs after the matched result(s) so Zero-Gap Auto-Next
        // continues smoothly into the user's library after the requested song ends.
        val remainingBudget = (MAX_QUEUE_TRACKS - matched.size).coerceAtLeast(0)
        if (remainingBudget == 0) return matched

        val matchedIds = matched.map { it.id }.toHashSet()
        val libraryTail = queryMediaStore(
            context = context,
            projection = projection,
            query = "",
            limit = MAX_QUEUE_TRACKS
        ).filter { it.id !in matchedIds }.take(remainingBudget)

        return matched + libraryTail
    }

    private fun queryMediaStore(
        context: Context,
        projection: Array<String>,
        query: String,
        limit: Int
    ): List<LocalAudioTrack> {
        val selection: String?
        val selectionArgs: Array<String>?

        if (query.isNotBlank()) {
            val likeArg = "%$query%"
            selection = "(${MediaStore.Audio.Media.TITLE} LIKE ? OR ${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ? OR ${MediaStore.Audio.Media.ARTIST} LIKE ?)"
            selectionArgs = arrayOf(likeArg, likeArg, likeArg)
        } else {
            selection = null
            selectionArgs = null
        }

        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"
        val results = ArrayList<LocalAudioTrack>(minOf(limit, 32))

        return runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)

                while (cursor.moveToNext() && results.size < limit) {
                    val durationMs = cursor.getLong(durationCol)
                    // Skip tiny UI notification blips while keeping real audio files/voice songs
                    if (durationMs in 1L until MIN_DURATION_MS) continue

                    val id = cursor.getLong(idCol)
                    val title = cursor.getString(titleCol).orEmpty().trim()
                    val rawArtist = cursor.getString(artistCol).orEmpty().trim()
                    val artist = if (rawArtist.equals("<unknown>", ignoreCase = true)) "" else rawArtist
                    val displayName = cursor.getString(nameCol).orEmpty().trim()
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        id
                    )

                    results.add(
                        LocalAudioTrack(
                            id = id,
                            title = title,
                            artist = artist,
                            displayName = displayName,
                            contentUri = contentUri
                        )
                    )
                }
            }
            results
        }.getOrDefault(emptyList())
    }
}
