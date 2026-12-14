package app.cairn.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors

class CairnActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var credentialStore: CredentialStore
    private lateinit var serverInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var connectButton: Button
    private lateinit var syncButton: Button
    private lateinit var trashButton: Button
    private lateinit var statusText: TextView
    private lateinit var resultText: TextView
    private lateinit var candidateList: LinearLayout
    private var currentApi: ImmichApi? = null
    private var database: CairnDatabase? = null
    private var pendingCandidates: List<ImmichApi.ServerAsset> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        credentialStore = CredentialStore(this)
        buildScreen()
        try {
            credentialStore.read()?.let { credentials ->
                serverInput.setText(credentials.serverUrl)
                apiKeyInput.setText(credentials.apiKey)
            }
        } catch (error: Exception) {
            credentialStore.clear()
            showStatus("Saved credentials could not be decrypted. Enter them again: ${error.message}")
        }
    }

    override fun onDestroy() {
        executor.shutdown()
        database?.close()
        super.onDestroy()
    }

    private fun buildScreen() {
        val background = 0xFFF4F1EA.toInt()
        val ink = 0xFF20231F.toInt()
        val muted = 0xFF666B63.toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(background)
            setPadding(dp(24), dp(28), dp(24), dp(24))
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)

        content.addView(label("cairn", 34f, ink, bold = true))
        content.addView(label("Keep your phone library and Immich in step.", 16f, muted).withBottom(24))
        content.addView(label("IMMICH SERVER", 12f, muted, bold = true).withBottom(6))
        serverInput = EditText(this).apply {
            hint = "photos.example.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setTextColor(ink)
            setHintTextColor(muted)
        }
        content.addView(serverInput, matchWrap())
        content.addView(label("API KEY", 12f, muted, bold = true).withTop(14).withBottom(6))
        apiKeyInput = EditText(this).apply {
            hint = "Immich API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setTextColor(ink)
            setHintTextColor(muted)
        }
        content.addView(apiKeyInput, matchWrap())

        connectButton = button("Connect to Immich")
        content.addView(connectButton, matchWrap().withTop(12))
        connectButton.setOnClickListener { connect() }

        statusText = label("Connect to your Immich server to begin.", 14f, muted).withTop(18)
        content.addView(statusText)
        syncButton = button("Scan phone library")
        syncButton.isEnabled = false
        content.addView(syncButton, matchWrap().withTop(12))
        syncButton.setOnClickListener { scan() }

        resultText = label("", 15f, ink).withTop(18)
        content.addView(resultText)
        candidateList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(candidateList)
        trashButton = button("Move listed candidates to Immich Trash")
        trashButton.isEnabled = false
        content.addView(trashButton, matchWrap().withTop(16))
        trashButton.setOnClickListener { confirmTrash() }

        content.addView(
            label(
                "cairn never deletes from this phone. It only moves confirmed matches to Immich Trash, where they remain recoverable according to your server's retention policy.",
                13f,
                muted
            ).withTop(24)
        )
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun connect() {
        val serverUrl = serverInput.text.toString().trim()
        val apiKey = apiKeyInput.text.toString()
        if (serverUrl.isBlank() || apiKey.isBlank()) {
            showStatus("Enter both your Immich server URL and API key.")
            return
        }
        currentApi = null
        database?.close()
        database = null
        pendingCandidates = emptyList()
        setBusy(true, "Checking the Immich connection…")
        executor.execute {
            try {
                val api = ImmichApi(serverUrl, apiKey)
                val userId = api.verify()
                val databaseName = databaseName(serverUrl, userId)
                val newDatabase = CairnDatabase(this, databaseName)
                credentialStore.save(serverUrl, apiKey)
                runOnUiThread {
                    database?.close()
                    database = newDatabase
                    currentApi = api
                    syncButton.isEnabled = true
                    setBusy(false, "Connected to Immich. Scan your phone library when ready.")
                }
            } catch (error: Exception) {
                runOnUiThread { setBusy(false, "Connection failed: ${error.message ?: "Unexpected error"}") }
            }
        }
    }

    private fun scan() {
        val api = currentApi
        val db = database
        if (api == null || db == null) {
            showStatus("Connect to Immich before scanning.")
            return
        }
        if (!hasFullMediaPermission()) {
            requestMediaPermission()
            return
        }
        pendingCandidates = emptyList()
        candidateList.removeAllViews()
        trashButton.isEnabled = false
        setBusy(true, "Reading your phone library…")
        executor.execute {
            try {
                val currentMediaChecksums = MediaLibrary(this).hashAll { completed, total ->
                    if (completed % 20 == 0 || completed == total) {
                        runOnUiThread { statusText.text = "Hashing phone media: $completed of $total" }
                    }
                }
                if (currentMediaChecksums.isEmpty()) {
                    throw IllegalStateException("No local photos or videos were found. No changes were made.")
                }
                val localChecksums = currentMediaChecksums.values.toSet()
                runOnUiThread { statusText.text = "Checking Immich assets…" }
                val serverAssets = api.listAssets()
                if (serverAssets.isEmpty()) {
                    throw IllegalStateException("Immich returned no assets. No changes were made.")
                }
                val reconciliation = db.reconcile(
                    currentMediaChecksums = currentMediaChecksums,
                    serverAssets = serverAssets,
                    nowMillis = System.currentTimeMillis(),
                    quarantineMillis = QUARANTINE_DAYS * DAY_MILLIS
                )
                if (reconciliation.isBaseline) {
                    runOnUiThread {
                        renderResult(
                            "First scan complete. ${currentMediaChecksums.size} phone media items are now the safety baseline. " +
                                "Nothing was deleted. Scan again after deleting a phone item to review it."
                        )
                    }
                } else {
                    val candidates = reconciliation.candidates
                    val denominator = reconciliation.assetsInObserved
                    if (candidates.size > DELETE_FLOOR && denominator > 0 &&
                        candidates.size.toDouble() / denominator > DELETE_CAP
                    ) {
                        throw IOException(
                            "Safety stop: ${candidates.size} candidates exceed the 1% limit for " +
                                "$denominator previously observed server assets. No changes were made."
                        )
                    }
                    runOnUiThread { renderReconciliation(reconciliation) }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    pendingCandidates = emptyList()
                    trashButton.isEnabled = false
                    resultText.text = ""
                    candidateList.removeAllViews()
                    setBusy(false, "Scan stopped: ${error.message ?: "Unexpected error"}. No assets were moved.")
                }
            }
        }
    }

    private fun renderReconciliation(result: CairnDatabase.Reconciliation) {
        pendingCandidates = result.candidates
        val candidateCount = result.candidates.size
        val message = buildString {
            append("$candidateCount eligible server asset")
            if (candidateCount != 1) append("s")
            append(" found.")
            if (result.pendingCount > 0) {
                append("\n${result.pendingCount} additional deletion")
                if (result.pendingCount != 1) append("s")
                append(" waiting for the 14-day safety period.")
            }
            if (candidateCount == 0 && result.pendingCount == 0) append("\nEverything is in sync.")
            append("\n\nReview the names below. Nothing moves until you confirm.")
        }
        resultText.text = message
        candidateList.removeAllViews()
        result.candidates.forEach { asset ->
            candidateList.addView(
                label("• ${asset.fileName ?: asset.id}", 14f, 0xFF20231F.toInt()).withTop(6)
            )
        }
        trashButton.isEnabled = candidateCount > 0
        setBusy(false, "Scan complete.")
    }

    private fun renderResult(message: String) {
        pendingCandidates = emptyList()
        resultText.text = message
        candidateList.removeAllViews()
        trashButton.isEnabled = false
        setBusy(false, "Scan complete.")
    }

    private fun confirmTrash() {
        val count = pendingCandidates.size
        if (count == 0) return
        AlertDialog.Builder(this)
            .setTitle("Move $count asset${if (count == 1) "" else "s"} to Immich Trash?")
            .setMessage(
                "This does not delete anything from your phone. The listed Immich assets will be tagged for this run and moved to your server's Trash."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Move to Trash") { _, _ -> trashCandidates() }
            .show()
    }

    private fun trashCandidates() {
        val api = currentApi ?: return
        val candidates = pendingCandidates
        if (candidates.isEmpty()) return
        trashButton.isEnabled = false
        setBusy(true, "Tagging assets and moving them to Immich Trash…")
        executor.execute {
            try {
                api.trashWithRunTag(candidates)
                runOnUiThread {
                    pendingCandidates = emptyList()
                    renderResult("${candidates.size} asset${if (candidates.size == 1) "" else "s"} moved to Immich Trash.")
                }
            } catch (error: Exception) {
                runOnUiThread {
                    pendingCandidates = emptyList()
                    trashButton.isEnabled = false
                    setBusy(false, "Could not complete the trash run: ${error.message ?: "Unexpected error"}. Scan again to check server state.")
                }
            }
        }
    }

    private fun hasFullMediaPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestMediaPermission() {
        val permissions = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        requestPermissions(permissions, MEDIA_PERMISSION_REQUEST)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MEDIA_PERMISSION_REQUEST) {
            if (hasFullMediaPermission()) {
                showStatus("Full photo and video access granted. Tap Scan phone library to continue.")
            } else {
                showStatus(
                    "Full access to photos and videos is required. Limited access is unsafe for deletion checks; " +
                        "change the permission in Android Settings and try again."
                )
            }
        }
    }

    private fun setBusy(busy: Boolean, message: String) {
        connectButton.isEnabled = !busy
        syncButton.isEnabled = !busy && currentApi != null
        trashButton.isEnabled = !busy && pendingCandidates.isNotEmpty()
        showStatus(message)
    }

    private fun showStatus(message: String) {
        if (::statusText.isInitialized) statusText.text = message
    }

    private fun databaseName(serverUrl: String, userId: String): String {
        val partition = "${serverUrl.trim().trimEnd('/')}|$userId"
        val digest = MessageDigest.getInstance("SHA-256").digest(partition.toByteArray(Charsets.UTF_8))
        val suffix = digest.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "cairn_$suffix.db"
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.START
        }

    private fun button(text: String): Button = Button(this).apply { this.text = text }

    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)

    private fun LinearLayout.LayoutParams.withTop(value: Int): LinearLayout.LayoutParams {
        topMargin = dp(value)
        return this
    }

    private fun <T : View> T.withTop(value: Int): T {
        layoutParams = (layoutParams as? LinearLayout.LayoutParams ?: matchWrap()).apply {
            topMargin = dp(value)
        }
        return this
    }

    private fun <T : View> T.withBottom(value: Int): T {
        layoutParams = (layoutParams as? LinearLayout.LayoutParams ?: matchWrap()).apply {
            bottomMargin = dp(value)
        }
        return this
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MEDIA_PERMISSION_REQUEST = 100
        const val QUARANTINE_DAYS = 14
        const val DAY_MILLIS = 24 * 60 * 60 * 1000L
        const val DELETE_FLOOR = 5
        const val DELETE_CAP = 0.01
    }
}
