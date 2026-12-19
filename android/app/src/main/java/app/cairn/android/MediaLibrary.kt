package app.cairn.android

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import java.security.MessageDigest

internal class MediaLibrary(private val context: Context) {
    fun listAlbums(): List<Album> {
        val albums = LinkedHashMap<String, AlbumSummary>()
        collectAlbums(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, albums)
        collectAlbums(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, albums)
        return albums.map { (id, album) -> Album(id, album.name, album.count) }
            .sortedBy { it.name.lowercase() }
    }

    fun hashAll(
        selectedAlbumIds: Set<String>?,
        onProgress: (completed: Int, total: Int) -> Unit
    ): HashScan {
        val items = queryItems(selectedAlbumIds)
        if (items.isEmpty()) return HashScan(emptyList())

        val hashedItems = ArrayList<HashedMedia>(items.size)
        items.forEachIndexed { index, item ->
            val digest = MessageDigest.getInstance("SHA-1")
            val contentUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    throw SecurityException(
                        "Allow access to photo location metadata so Android can provide original file bytes for checksum matching."
                    )
                }
                MediaStore.setRequireOriginal(item.uri)
            } else {
                item.uri
            }
            val stream = context.contentResolver.openInputStream(contentUri)
                ?: throw IllegalStateException("Could not read ${item.name}. Allow full photo and video access, then try again.")
            stream.use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            hashedItems.add(
                HashedMedia(
                    localId = item.localId,
                    name = item.name,
                    checksum = Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
                )
            )
            onProgress(index + 1, items.size)
        }
        return HashScan(hashedItems)
    }

    private fun queryItems(selectedAlbumIds: Set<String>?): List<MediaItem> {
        if (selectedAlbumIds != null && selectedAlbumIds.isEmpty()) return emptyList()
        val items = ArrayList<MediaItem>()
        collect(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, selectedAlbumIds, items)
        collect(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, selectedAlbumIds, items)
        return items
    }

    private fun collectAlbums(collection: Uri, albums: MutableMap<String, AlbumSummary>) {
        val projection = mutableListOf(
            MediaStore.Images.ImageColumns.BUCKET_ID,
            MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME
        )
        val relativePathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.RELATIVE_PATH)
            projection.lastIndex
        } else {
            -1
        }
        context.contentResolver.query(collection, projection.toTypedArray(), null, null, null)?.use { cursor ->
            val bucketIdColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.BUCKET_ID)
            val bucketNameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val bucketId = cursor.getString(bucketIdColumn) ?: continue
                val bucketName = cursor.getString(bucketNameColumn)?.takeIf(String::isNotBlank) ?: "Other"
                val relativePath = if (relativePathColumn >= 0) {
                    cursor.getString(relativePathColumn)?.trimEnd('/')?.takeIf(String::isNotBlank)
                } else {
                    null
                }
                val album = albums.getOrPut(bucketId) { AlbumSummary(relativePath ?: bucketName) }
                album.count++
            }
        } ?: throw IllegalStateException("Android could not read the media library.")
    }

    private fun collect(collection: Uri, selectedAlbumIds: Set<String>?, destination: MutableList<MediaItem>) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.Images.ImageColumns.BUCKET_ID
        )
        context.contentResolver.query(collection, projection, null, null, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val bucketIdColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.BUCKET_ID)
            while (cursor.moveToNext()) {
                val bucketId = cursor.getString(bucketIdColumn) ?: continue
                if (selectedAlbumIds != null && bucketId !in selectedAlbumIds) continue

                val id = cursor.getLong(idColumn)
                val uri = Uri.withAppendedPath(collection, id.toString())
                val name = cursor.getString(nameColumn)?.takeIf(String::isNotBlank) ?: "media item"
                destination.add(MediaItem("$collection/$id", uri, name))
            }
        } ?: throw IllegalStateException("Android could not read the media library.")
    }

    internal data class Album(val id: String, val name: String, val itemCount: Int)

    internal data class HashedMedia(
        val localId: String,
        val name: String,
        val checksum: String
    )

    internal data class HashScan(val items: List<HashedMedia>) {
        val checksumsByLocalId: Map<String, String>
            get() = items.associate { it.localId to it.checksum }
    }

    private data class AlbumSummary(val name: String, var count: Int = 0)

    private data class MediaItem(
        val localId: String,
        val uri: Uri,
        val name: String
    )

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
    }
}
