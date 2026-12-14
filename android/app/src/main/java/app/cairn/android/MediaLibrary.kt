package app.cairn.android

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.security.MessageDigest
import android.util.Base64

internal class MediaLibrary(private val context: Context) {
    fun hashAll(onProgress: (completed: Int, total: Int) -> Unit): Map<String, String> {
        val items = queryItems()
        if (items.isEmpty()) return emptyMap()

        val checksums = LinkedHashMap<String, String>(items.size)
        items.forEachIndexed { index, item ->
            val digest = MessageDigest.getInstance("SHA-1")
            val stream = context.contentResolver.openInputStream(item.uri)
                ?: throw IllegalStateException("Could not read ${item.name}. Allow full photo and video access, then try again.")
            stream.use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            checksums[item.localId] = Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
            onProgress(index + 1, items.size)
        }
        return checksums
    }

    private fun queryItems(): List<MediaItem> {
        val items = ArrayList<MediaItem>()
        collect(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, items)
        collect(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, items)
        return items
    }

    private fun collect(collection: Uri, destination: MutableList<MediaItem>) {
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        context.contentResolver.query(collection, projection, null, null, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                val uri = Uri.withAppendedPath(collection, id.toString())
                val name = cursor.getString(nameColumn)?.takeIf(String::isNotBlank) ?: "media item"
                destination.add(MediaItem("${collection}/$id", uri, name))
            }
        } ?: throw IllegalStateException("Android could not read the media library.")
    }

    private data class MediaItem(val localId: String, val uri: Uri, val name: String)

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
    }
}
