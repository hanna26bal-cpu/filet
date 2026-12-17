package dev.niccc2007.filet.index

import android.content.Context
import android.database.Cursor
import io.requery.android.database.sqlite.SQLiteDatabase
// R3 exception, stated: SQLite opens a database by file handle and nothing else. This is the
// index's own private file under the app's data directory - never a user path.
import java.io.File

/**
 * The index database: schema, pragmas, and the one place that knows which SQLite this is.
 *
 * **Bundled SQLite, not the system one** (SEARCH.md §2.1). FTS5 is not guaranteed on every
 * OEM's build and you find that out from a crash report on a device you do not own; the
 * `trigram` tokenizer additionally needs SQLite >= 3.34, which the platform library only
 * reaches around API 33 against a floor of API 26. The bundled build makes every device
 * behave the same, which is the same argument that picks ARSCLib over a native aapt2.
 *
 * Even so, [hasFts] is probed rather than assumed: a build flag can change under us, and the
 * retrieve-then-rerank design degrades to a prefix scan without losing a single result -
 * only speed. An index that throws on an unexpected device is worse than a slower one.
 */
class IndexDb private constructor(val db: SQLiteDatabase, val hasFts: Boolean) {

    companion object {
        const val NAME = "filet-index.db"
        const val VERSION = 1

        /** The meta key holding [epoch]. */
        private const val EPOCH = "index_epoch"
        private const val LOCATION_MIGRATION = "location_migration_v1"

        /**
         * @param inDir where to keep the database, as a plain path, or null for the app's own
         *   database directory.
         *
         * A String and not a `File` on purpose: R3 keeps storage handles out of every layer
         * but the providers and a short allow-list, and a `File` in a signature counts even
         * when the body never touches it. The app layer decides the location - see
         * `FiletStore.dirPath` - so that the one setting governing where derived files live
         * governs this too.
         */
        fun open(context: Context, inDir: String? = null): IndexDb {
            val legacy = File(context.getDatabasePath(NAME).absolutePath)
            val file = if (inDir == null) legacy else File(inDir, NAME)
            file.parentFile?.mkdirs()

            // Recover from a process interrupted during migration. If copying still fails,
            // use the intact legacy path for this session rather than opening an empty target.
            val databaseFile = if (inDir != null && legacy.absolutePath != file.absolutePath &&
                !migrateLegacy(legacy, file)
            ) legacy else file

            val db = openOrRebuild(databaseFile)
            // Every pragma goes through rawQuery, not execSQL. Several of them - journal_mode
            // and mmap_size among them - RETURN a row with the value they settled on, and
            // execSQL refuses any statement that produces data. Using execSQL here is what
            // makes the whole index fail to open, on every device.
            configurePragmas(db)

            val fts = probeFts(db)
            createSchema(db, fts)
            return IndexDb(db, fts)
        }

        /**
         * Copy a legacy database without deleting the only known-good copy first.
         * False tells the caller to keep using the original path for this session.
         */
        private fun migrateLegacy(legacy: File, destination: File): Boolean {
            if (!legacy.isFile) return true
            if (hasMigrationMarker(destination)) return true

            val suffixes = listOf("", "-wal", "-shm")
            if (destination.exists() || suffixes.any { File(destination.absolutePath + it).exists() }) {
                val stamp = System.currentTimeMillis()
                val movedAside = ArrayList<Pair<File, File>>()
                for (suffix in suffixes) {
                    val old = File(destination.absolutePath + suffix)
                    if (!old.exists()) continue
                    val aside = File(destination.absolutePath + ".incomplete-" + stamp + suffix)
                    if (!old.renameTo(aside)) {
                        movedAside.asReversed().forEach { (from, to) -> runCatching { to.renameTo(from) } }
                        android.util.Log.w("FiletIndexDb", "Could not quarantine an incomplete migration target.")
                        return false
                    }
                    movedAside += old to aside
                }
            }

            destination.parentFile?.mkdirs()
            try {
                for (suffix in suffixes) {
                    val source = File(legacy.absolutePath + suffix)
                    if (!source.isFile) continue
                    val target = File(destination.absolutePath + suffix)
                    source.copyTo(target, overwrite = false)
                    check(target.length() == source.length()) { "Incomplete database migration copy: $suffix" }
                }
                val copied = SQLiteDatabase.openOrCreateDatabase(destination, null)
                try {
                    copied.execSQL(
                        "INSERT OR REPLACE INTO meta(k, v) VALUES(?, ?)",
                        arrayOf<Any>(LOCATION_MIGRATION, "1"),
                    )
                } finally {
                    copied.close()
                }
                check(isHealthyIndexDb(destination)) {
                    "Migrated database failed SQLite quick_check, schema, or migration-marker validation"
                }
                for (suffix in suffixes) runCatching { File(legacy.absolutePath + suffix).delete() }
                return true
            } catch (failure: Exception) {
                for (suffix in suffixes) runCatching { File(destination.absolutePath + suffix).delete() }
                android.util.Log.w("FiletIndexDb", "Legacy database migration failed; original retained.", failure)
                return false
            }
        }

        private fun hasMigrationMarker(file: File): Boolean {
            // A durable marker alone is not proof that migration completed: the process may
            // have died after writing it but before the destination passed validation.
            if (!isHealthyIndexDb(file)) return false
            return try {
                val candidate = SQLiteDatabase.openOrCreateDatabase(file, null)
                try {
                    candidate.rawQuery(
                        "SELECT 1 FROM meta WHERE k = ? AND v = '1' LIMIT 1",
                        arrayOf(LOCATION_MIGRATION),
                    ).use { it.moveToFirst() }
                } finally {
                    candidate.close()
                }
            } catch (_: Exception) {
                false
            }
        }

        private fun isHealthyIndexDb(file: File): Boolean {
            if (!file.isFile || file.length() == 0L) return false
            return try {
                val candidate = SQLiteDatabase.openOrCreateDatabase(file, null)
                try {
                    val quickCheck = candidate.rawQuery("PRAGMA quick_check", null).use { cursor ->
                        cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true)
                    }
                    val hasIndexTable = candidate.rawQuery(
                        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'node' LIMIT 1",
                        null,
                    ).use { it.moveToFirst() }
                    quickCheck && hasIndexTable
                } finally {
                    candidate.close()
                }
            } catch (_: Exception) {
                false
            }
        }

        /** Verify essential settings; optional performance tuning may safely degrade. */
        private fun configurePragmas(db: SQLiteDatabase) {
            val journal = runCatching { pragmaValue(db, "PRAGMA journal_mode = WAL") }.getOrNull()
            if (!journal.equals("wal", ignoreCase = true)) {
                val fallback = pragmaValue(db, "PRAGMA journal_mode = DELETE")
                check(fallback.equals("delete", ignoreCase = true)) {
                    "SQLite could not enable WAL or fall back to DELETE journal mode"
                }
            }

            val synchronous = runCatching { pragmaValue(db, "PRAGMA synchronous = NORMAL") }.getOrNull()
            if (synchronous != "1") {
                val fallback = pragmaValue(db, "PRAGMA synchronous = FULL")
                check(fallback == "2") { "SQLite synchronous mode could not be verified" }
            }

            val foreignKeys = pragmaValue(db, "PRAGMA foreign_keys = ON")
            check(foreignKeys == "1" && pragmaValue(db, "PRAGMA foreign_keys") == "1") {
                "SQLite foreign-key enforcement could not be enabled"
            }
            optionalPragma(db, "PRAGMA temp_store = MEMORY") { it == "2" }
            optionalPragma(db, "PRAGMA mmap_size = 268435456") { it?.toLongOrNull() != null }
        }

        private fun pragmaValue(db: SQLiteDatabase, sql: String): String? =
            db.rawQuery(sql, null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }

        private fun optionalPragma(db: SQLiteDatabase, sql: String, accepted: (String?) -> Boolean) {
            val value = runCatching { pragmaValue(db, sql) }.getOrNull()
            if (!accepted(value)) android.util.Log.w("FiletIndexDb", "Optional SQLite tuning was not applied: $sql")
        }

        /**
         * Open the database, setting a broken one aside rather than destroying it.
         *
         * Refusing to start is not an option - a file manager that will not open because its
         * search index is corrupt has turned a degraded feature into no app at all. But the
         * first version of this DELETED the unreadable file and recreated it, and a wipe and a
         * quarantine cost exactly the same while only one of them can be undone.
         *
         * It matters more now the database can live in shared storage, where somebody can
         * delete half of it while it is open: the folder is visible on purpose, so this is a
         * thing that will happen rather than a hypothetical. Renamed aside, a later build - or
         * a person - can still look at what was there. Deleted, nobody can.
         *
         * The quarantined copy is left for good. Pruning it would mean deciding how long to
         * keep something whose whole purpose is to be available when somebody eventually
         * notices, and it sits in a visible folder where it can be removed by hand.
         */
        private fun openOrRebuild(file: File): SQLiteDatabase =
            runCatching { SQLiteDatabase.openOrCreateDatabase(file, null) }.getOrElse {
                val stamp = System.currentTimeMillis()
                for (suffix in listOf("", "-wal", "-shm")) {
                    val bad = File(file.absolutePath + suffix)
                    if (!bad.isFile) continue
                    val aside = File(file.absolutePath + ".broken-" + stamp + suffix)
                    // Only deleted when it could not even be set aside, because the alternative
                    // is failing to open at all.
                    if (!runCatching { bad.renameTo(aside) }.getOrDefault(false)) {
                        runCatching { bad.delete() }
                    }
                }
                SQLiteDatabase.openOrCreateDatabase(file, null)
            }

        /**
         * Build a throwaway FTS5 trigram table. The only honest probe is to try it: a
         * compile-option string can claim FTS5 while the tokenizer is missing.
         */
        private fun probeFts(db: SQLiteDatabase): Boolean = try {
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS fts_probe USING fts5(x, tokenize=\"trigram case_sensitive 0\")")
            db.execSQL("DROP TABLE IF EXISTS fts_probe")
            true
        } catch (e: Throwable) {
            false
        }

        private fun createSchema(db: SQLiteDatabase, fts: Boolean) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS volume (
                  id      INTEGER PRIMARY KEY,
                  kind    TEXT,
                  uuid    TEXT UNIQUE,
                  label   TEXT,
                  root    TEXT,
                  mounted INTEGER DEFAULT 1
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS node (
                  id        INTEGER PRIMARY KEY,
                  vol_id    INTEGER NOT NULL REFERENCES volume(id) ON DELETE CASCADE,
                  parent_id INTEGER,
                  name      TEXT    NOT NULL,
                  name_fold TEXT    NOT NULL,
                  is_dir    INTEGER NOT NULL,
                  size      INTEGER,
                  mtime     INTEGER,
                  dir_mtime INTEGER,
                  flags     INTEGER DEFAULT 0,
                  gen       INTEGER NOT NULL,
                  inode     INTEGER DEFAULT 0
                )
                """.trimIndent()
            )
            // parent_id, never a stored path: moving a folder of 3,000 photos is one row
            // update instead of rewriting every descendant.
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS node_uq ON node(vol_id, parent_id, name)")
            db.execSQL("CREATE INDEX IF NOT EXISTS node_par ON node(parent_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS node_gen ON node(gen)")
            db.execSQL("CREATE INDEX IF NOT EXISTS node_pfx ON node(name_fold COLLATE BINARY)")

            // Additive migration. The table above is created with IF NOT EXISTS, so a
            // database written by an earlier build keeps its old shape and never gains a new
            // column. ADD COLUMN is the one migration SQLite does cheaply and in place; a
            // duplicate-column error here just means it is already present.
            runCatching { db.execSQL("ALTER TABLE node ADD COLUMN inode INTEGER DEFAULT 0") }
            // The two ways a moved file is recognised: by inode where the volume has one,
            // and by an exact (name, size) signature where it does not.
            db.execSQL("CREATE INDEX IF NOT EXISTS node_ino ON node(vol_id, inode)")
            db.execSQL("CREATE INDEX IF NOT EXISTS node_sig ON node(vol_id, name, size)")
            db.execSQL("CREATE INDEX IF NOT EXISTS node_size ON node(size) WHERE is_dir = 0")

            db.execSQL(
                """
                -- SEARCH.md calls this table `inner`; SQLite reserves INNER (as in INNER
                -- JOIN), so the real name carries a suffix rather than quotes at every
                -- call site. Same columns, same purpose.
                CREATE TABLE IF NOT EXISTS inner_fact (
                  rowid   INTEGER PRIMARY KEY,
                  node_id INTEGER NOT NULL REFERENCES node(id) ON DELETE CASCADE,
                  kind    TEXT NOT NULL,
                  value   TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS inner_node ON inner_fact(node_id)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS usage (
                  node_id INTEGER PRIMARY KEY REFERENCES node(id) ON DELETE CASCADE,
                  opens   INTEGER DEFAULT 0,
                  last_at INTEGER,
                  pinned  INTEGER DEFAULT 0
                )
                """.trimIndent()
            )

            // Provenance: where a file came from. Android has no mark-of-the-web and no
            // kMDItemWhereFroms, so this table is the only memory a file has.
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS provenance (
                  node_id    INTEGER PRIMARY KEY REFERENCES node(id) ON DELETE CASCADE,
                  source_app TEXT,
                  origin     TEXT,
                  page_title TEXT,
                  uploader   TEXT,
                  fmt        TEXT,
                  at         INTEGER,
                  extra      TEXT
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS prov_origin ON provenance(origin)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS saved_search (
                  id INTEGER PRIMARY KEY, name TEXT, query TEXT, icon TEXT, sort INTEGER
                )
                """.trimIndent()
            )

            // The frontier of a pass in flight: directories discovered and not yet listed.
            //
            // Keyed by generation, because that is what decides whether it can be resumed. A
            // truncated pass does not advance META_GEN - the sweep and the stamp both happen only
            // on a complete one - so the next pass computes the same generation, and rows left
            // here under it are that pass's own unfinished half. See CrawlFrontier.
            //
            // The path is stored beside the node id rather than resolved from it. Resolving means
            // walking parent_id per entry at the moment the walk is trying to start, and the
            // frontier is small: directories only, about 1,821 of them on a phone holding 40,714
            // files.
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS crawl_queue (
                  gen     INTEGER NOT NULL,
                  ord     INTEGER NOT NULL,
                  node_id INTEGER NOT NULL,
                  scheme  TEXT    NOT NULL,
                  path    TEXT    NOT NULL,
                  PRIMARY KEY (gen, ord)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS crawl_queue_gen ON crawl_queue(gen)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS meta (
                  k TEXT PRIMARY KEY, v TEXT
                )
                """.trimIndent()
            )

            if (fts) {
                // external content: names are stored once, in node
                db.execSQL(
                    """
                    CREATE VIRTUAL TABLE IF NOT EXISTS node_fts USING fts5(
                      name_fold, content='node', content_rowid='id',
                      tokenize="trigram case_sensitive 0"
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE VIRTUAL TABLE IF NOT EXISTS inner_fts USING fts5(
                      value, content='inner_fact', content_rowid='rowid',
                      tokenize="trigram case_sensitive 0"
                    )
                    """.trimIndent()
                )
                // Triggers keep the external-content tables in step. Doing it by hand at
                // every call site is how an FTS index silently drifts from its content table.
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS node_ai AFTER INSERT ON node BEGIN
                      INSERT INTO node_fts(rowid, name_fold) VALUES (new.id, new.name_fold);
                    END
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS node_ad AFTER DELETE ON node BEGIN
                      INSERT INTO node_fts(node_fts, rowid, name_fold) VALUES('delete', old.id, old.name_fold);
                    END
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS node_au AFTER UPDATE ON node BEGIN
                      INSERT INTO node_fts(node_fts, rowid, name_fold) VALUES('delete', old.id, old.name_fold);
                      INSERT INTO node_fts(rowid, name_fold) VALUES (new.id, new.name_fold);
                    END
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS inner_ai AFTER INSERT ON inner_fact BEGIN
                      INSERT INTO inner_fts(rowid, value) VALUES (new.rowid, new.value);
                    END
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS inner_ad AFTER DELETE ON inner_fact BEGIN
                      INSERT INTO inner_fts(inner_fts, rowid, value) VALUES('delete', old.rowid, old.value);
                    END
                    """.trimIndent()
                )
            }
        }
    }

    fun meta(key: String, def: String? = null): String? =
        db.rawQuery("SELECT v FROM meta WHERE k = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else def
        }

    fun putMeta(key: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO meta(k, v) VALUES(?, ?)", arrayOf<Any>(key, value))
    }

    fun close() = db.close()

    /**
     * This build of the index, made the first time it is asked for and again by [wipe]. See
     * [FileIndex.epoch].
     */
    fun epoch(): String = meta(EPOCH) ?: newEpoch().also { putMeta(EPOCH, it) }

    private fun newEpoch(): String = java.lang.Long.toString(System.currentTimeMillis(), 36) +
        "-" + java.lang.Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(1L shl 30), 36)

    /** Drop every row but keep the schema: a rebuild, not a reinstall. */
    fun wipe() {
        db.execSQL("DELETE FROM node")
        db.execSQL("DELETE FROM volume")
        db.execSQL("DELETE FROM inner_fact")
        db.execSQL("DELETE FROM meta")
        // Ids start again from 1 after this, so every id handed out before names nothing now.
        putMeta(EPOCH, newEpoch())
        if (hasFts) {
            db.execSQL("INSERT INTO node_fts(node_fts) VALUES('rebuild')")
            db.execSQL("INSERT INTO inner_fts(inner_fts) VALUES('rebuild')")
        }
        db.execSQL("VACUUM")
    }
}

internal inline fun <T> Cursor.map(block: (Cursor) -> T): List<T> {
    val out = ArrayList<T>(count.coerceAtMost(1024))
    use { while (it.moveToNext()) out += block(it) }
    return out
}
