package app.cairn.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

internal class ImmichApi(serverUrl: String, private val apiKey: String) {
    private val apiRoot = normalizeServerUrl(serverUrl)

    fun verify(): String {
        val response = request("GET", "users/me")
        val user = JSONObject(response)
        return user.optString("id").takeIf { it.isNotBlank() }
            ?: throw IOException("Immich did not return a user ID.")
    }

    fun listAssets(): List<ServerAsset> {
        val assetsById = LinkedHashMap<String, ServerAsset>()
        for (visibility in listOf("timeline", "archive", "hidden")) {
            var page = 1
            val requestedPages = HashSet<Int>()
            while (true) {
                if (!requestedPages.add(page)) {
                    throw IOException("Immich returned a repeating asset search page.")
                }
                val body = JSONObject()
                    .put("page", page)
                    .put("size", PAGE_SIZE)
                    .put("withDeleted", false)
                    .put("withExif", false)
                    .put("visibility", visibility)
                val result = JSONObject(request("POST", "search/metadata", body))
                val group = result.optJSONObject("assets")
                    ?: throw IOException("Immich returned an invalid asset search response.")
                val items = group.optJSONArray("items")
                    ?: throw IOException("Immich returned an invalid asset list.")
                for (index in 0 until items.length()) {
                    val asset = items.getJSONObject(index)
                    val id = asset.optString("id")
                    val checksum = asset.optString("checksum")
                    if (id.isNotBlank() && checksum.isNotBlank() && !asset.optBoolean("isTrashed", false)) {
                        assetsById.putIfAbsent(
                            id,
                            ServerAsset(
                                id = id,
                                checksum = checksum,
                                fileName = asset.optString("originalFileName").takeIf(String::isNotBlank),
                                livePhotoVideoId = asset.optString("livePhotoVideoId").takeIf(String::isNotBlank)
                            )
                        )
                    }
                }
                val nextPage = group.optString("nextPage").toIntOrNull() ?: break
                if (nextPage < 1) throw IOException("Immich returned an invalid next page.")
                page = nextPage
            }
        }
        return assetsById.values.toList()
    }

    fun trashWithRunTag(assets: List<ServerAsset>) {
        if (assets.isEmpty()) return
        val tagValue = "cairn/v1/run/${runId()}"
        val tagsResponse = JSONArray(
            request("PUT", "tags", JSONObject().put("tags", JSONArray().put(tagValue)))
        )
        var tagId: String? = null
        for (index in 0 until tagsResponse.length()) {
            val tag = tagsResponse.optJSONObject(index) ?: continue
            if (tag.optString("value") == tagValue) {
                tagId = tag.optString("id").takeIf(String::isNotBlank)
                break
            }
        }
        val resolvedTagId = tagId ?: throw IOException("Immich did not return the run tag.")

        val assetIds = LinkedHashSet<String>()
        for (asset in assets) {
            assetIds.add(asset.id)
            asset.livePhotoVideoId?.let(assetIds::add)
        }
        request(
            "PUT",
            "tags/assets",
            JSONObject()
                .put("tagIds", JSONArray().put(resolvedTagId))
                .put("assetIds", JSONArray(assetIds.toList()))
        )
        request(
            "DELETE",
            "assets",
            JSONObject()
                .put("ids", JSONArray(assetIds.toList()))
                .put("force", false)
        )
    }

    private fun request(method: String, path: String, body: JSONObject? = null): String {
        val connection = URL("$apiRoot/$path").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("x-api-key", apiKey)
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val detail = response.take(400).ifBlank { connection.responseMessage.orEmpty() }
                throw IOException("Immich returned HTTP $status: $detail")
            }
            return response
        } finally {
            connection.disconnect()
        }
    }

    private fun runId(): String {
        val timestamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(java.time.ZoneOffset.UTC)
            .format(java.time.Instant.now())
        val deviceId = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        return "$timestamp-$deviceId"
    }

    internal data class ServerAsset(
        val id: String,
        val checksum: String,
        val fileName: String?,
        val livePhotoVideoId: String?
    )

    private companion object {
        const val PAGE_SIZE = 1000
        const val TIMEOUT_MS = 30_000

        fun normalizeServerUrl(raw: String): String {
            val candidate = raw.trim().let {
                when {
                    it.startsWith("http://", ignoreCase = true) ||
                        it.startsWith("https://", ignoreCase = true) -> it
                    "://" in it -> throw IllegalArgumentException("Use an http or https server URL.")
                    else -> "https://$it"
                }
            }.trimEnd('/')
            val uri = try {
                URI(candidate)
            } catch (error: Exception) {
                throw IllegalArgumentException("Enter a valid Immich server URL.", error)
            }
            require(uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) {
                "Use an http or https server URL."
            }
            require(!uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null) {
                "Enter a server address without credentials, query, or fragment."
            }
            if (uri.scheme.equals("http", true)) {
                require(isLocalHost(uri.host)) {
                    "Unencrypted HTTP is allowed only for a local Immich server. Use HTTPS for public hosts."
                }
            }
            val root = candidate.trimEnd('/')
            return if (root.endsWith("/api", ignoreCase = true)) root else "$root/api"
        }

        private fun isLocalHost(rawHost: String): Boolean {
            val host = rawHost.lowercase().removePrefix("[").removeSuffix("]")
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
            if (host.contains(':')) {
                return host == "::1" || host.startsWith("fe80:") ||
                    host.startsWith("fc") || host.startsWith("fd")
            }
            val parts = host.split('.')
            if (parts.size != 4) return false
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val (first, second) = octets
            return first == 10 ||
                first == 127 ||
                first == 192 && second == 168 ||
                first == 172 && second in 16..31 ||
                first == 169 && second == 254
        }
    }
}
