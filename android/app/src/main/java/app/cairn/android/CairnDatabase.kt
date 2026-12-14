package app.cairn.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal class CairnDatabase(context: Context, databaseName: String) :
    SQLiteOpenHelper(context, databaseName, null, DATABASE_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE metadata (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        db.execSQL("CREATE TABLE observed (checksum TEXT PRIMARY KEY NOT NULL)")
        db.execSQL(
            "CREATE TABLE pending (checksum TEXT PRIMARY KEY NOT NULL, first_missing_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE media_anchor (media_id TEXT PRIMARY KEY NOT NULL, first_checksum TEXT NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException("Unsupported cairn database upgrade: $oldVersion to $newVersion")
    }

    @Synchronized
    fun reconcile(
        currentMediaChecksums: Map<String, String>,
        serverAssets: List<ImmichApi.ServerAsset>,
        nowMillis: Long,
        quarantineMillis: Long
    ): Reconciliation {
        val localChecksums = currentMediaChecksums.values.toSet()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val isBaseline = getMetadata(db, BASELINE_KEY) != "complete"
            if (isBaseline) {
                insertChecksums(db, localChecksums)
                insertMediaAnchors(db, currentMediaChecksums)
                putMetadata(db, BASELINE_KEY, "complete")
                db.setTransactionSuccessful()
                return Reconciliation(isBaseline = true, candidates = emptyList(), pendingCount = 0, assetsInObserved = 0)
            }

            val previouslyObserved = readChecksums(db)
            val previousAnchors = readMediaAnchors(db)
            val protectedChecksums = currentMediaChecksums.keys
                .mapNotNull(previousAnchors::get)
                .toSet()
            insertMediaAnchors(db, currentMediaChecksums.filterKeys { it !in previousAnchors })
            deleteRemovedMediaAnchors(db, previousAnchors.keys - currentMediaChecksums.keys)
            insertChecksums(db, localChecksums)
            removePendingForLocalChecksums(db, localChecksums + protectedChecksums)

            val activeAssets = serverAssets.filter { it.checksum in previouslyObserved }
            val absentChecksums = activeAssets.asSequence()
                .map { it.checksum }
                .filterNot { it in localChecksums || it in protectedChecksums }
                .toSet()
            for (checksum in absentChecksums) {
                db.execSQL(
                    "INSERT OR IGNORE INTO pending(checksum, first_missing_at) VALUES(?, ?)",
                    arrayOf(checksum, nowMillis)
                )
            }

            val pendingDates = readPending(db)
            val eligibleChecksums = pendingDates
                .filter { (checksum, firstMissingAt) ->
                    checksum in absentChecksums && nowMillis - firstMissingAt >= quarantineMillis
                }
                .keys
            val candidates = activeAssets.filter { it.checksum in eligibleChecksums }
            val pendingCount = pendingDates.keys.count { it in absentChecksums && it !in eligibleChecksums }
            db.setTransactionSuccessful()
            return Reconciliation(
                isBaseline = false,
                candidates = candidates,
                pendingCount = pendingCount,
                assetsInObserved = activeAssets.size
            )
        } finally {
            db.endTransaction()
        }
    }

    private fun insertChecksums(db: SQLiteDatabase, checksums: Set<String>) {
        val statement = db.compileStatement("INSERT OR IGNORE INTO observed(checksum) VALUES(?)")
        try {
            for (checksum in checksums) {
                statement.clearBindings()
                statement.bindString(1, checksum)
                statement.executeInsert()
            }
        } finally {
            statement.close()
        }
    }

    private fun removePendingForLocalChecksums(db: SQLiteDatabase, checksums: Set<String>) {
        if (checksums.isEmpty()) return
        val statement = db.compileStatement("DELETE FROM pending WHERE checksum = ?")
        try {
            for (checksum in checksums) {
                statement.clearBindings()
                statement.bindString(1, checksum)
                statement.executeUpdateDelete()
            }
        } finally {
            statement.close()
        }
    }

    private fun insertMediaAnchors(db: SQLiteDatabase, anchors: Map<String, String>) {
        if (anchors.isEmpty()) return
        val statement = db.compileStatement(
            "INSERT OR IGNORE INTO media_anchor(media_id, first_checksum) VALUES(?, ?)"
        )
        try {
            for ((mediaId, checksum) in anchors) {
                statement.clearBindings()
                statement.bindString(1, mediaId)
                statement.bindString(2, checksum)
                statement.executeInsert()
            }
        } finally {
            statement.close()
        }
    }

    private fun deleteRemovedMediaAnchors(db: SQLiteDatabase, removedIds: Set<String>) {
        if (removedIds.isEmpty()) return
        val statement = db.compileStatement("DELETE FROM media_anchor WHERE media_id = ?")
        try {
            for (mediaId in removedIds) {
                statement.clearBindings()
                statement.bindString(1, mediaId)
                statement.executeUpdateDelete()
            }
        } finally {
            statement.close()
        }
    }

    private fun readChecksums(db: SQLiteDatabase): Set<String> {
        val checksums = HashSet<String>()
        db.rawQuery("SELECT checksum FROM observed", null).use { cursor ->
            while (cursor.moveToNext()) checksums.add(cursor.getString(0))
        }
        return checksums
    }

    private fun readPending(db: SQLiteDatabase): Map<String, Long> {
        val pending = HashMap<String, Long>()
        db.rawQuery("SELECT checksum, first_missing_at FROM pending", null).use { cursor ->
            while (cursor.moveToNext()) pending[cursor.getString(0)] = cursor.getLong(1)
        }
        return pending
    }

    private fun readMediaAnchors(db: SQLiteDatabase): Map<String, String> {
        val anchors = HashMap<String, String>()
        db.rawQuery("SELECT media_id, first_checksum FROM media_anchor", null).use { cursor ->
            while (cursor.moveToNext()) anchors[cursor.getString(0)] = cursor.getString(1)
        }
        return anchors
    }

    private fun getMetadata(db: SQLiteDatabase, key: String): String? =
        db.rawQuery("SELECT value FROM metadata WHERE key = ?", arrayOf(key)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private fun putMetadata(db: SQLiteDatabase, key: String, value: String) {
        db.execSQL(
            "INSERT OR REPLACE INTO metadata(key, value) VALUES(?, ?)",
            arrayOf(key, value)
        )
    }

    internal data class Reconciliation(
        val isBaseline: Boolean,
        val candidates: List<ImmichApi.ServerAsset>,
        val pendingCount: Int,
        val assetsInObserved: Int
    )

    private companion object {
        const val DATABASE_VERSION = 1
        const val BASELINE_KEY = "baseline"
    }
}
