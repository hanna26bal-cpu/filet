package dev.niccc2007.filet.index

import android.content.Context
import android.system.Os
import io.requery.android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.niccc2007.filet.vfs.VNode
import dev.niccc2007.filet.vfs.VPath
import dev.niccc2007.filet.vfs.Vfs
import dev.niccc2007.filet.vfs.provider.LocalProvider
import dev.niccc2007.filet.vfs.provider.OsStats
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class IndexSafetyOnDeviceTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Context>().createDeviceProtectedStorageContext()

    @Test fun legacyMigrationKeepsSourceUntilDestinationPassesQuickCheck() {
        val ctx = context
        val legacy = ctx.getDatabasePath(IndexDb.NAME)
        legacy.parentFile?.mkdirs()
        listOf("", "-wal", "-shm").forEach { File(legacy.absolutePath + it).delete() }
        val targetDir = File(ctx.cacheDir, "migration-" + System.nanoTime()).apply {
            mkdirs()
            File(this, IndexDb.NAME).writeText("interrupted partial copy")
        }

        val original = IndexDb.open(ctx)
        original.db.execSQL(
            "INSERT OR REPLACE INTO meta(k, v) VALUES(?, ?)",
            arrayOf<Any>("migration-regression", "preserved"),
        )
        original.db.close()

        val migrated = IndexDb.open(ctx, targetDir.absolutePath)
        try {
            val value = migrated.db.rawQuery(
                "SELECT v FROM meta WHERE k = ?",
                arrayOf("migration-regression"),
            ).use { if (it.moveToFirst()) it.getString(0) else null }
            assertEquals("preserved", value)
            assertFalse("old database is retired only after validation", legacy.exists())
            assertTrue(
                "the interrupted target is retained separately for diagnosis",
                targetDir.listFiles().orEmpty().any { it.name.contains(".incomplete-") },
            )
            val foreignKeys = migrated.db.rawQuery("PRAGMA foreign_keys", null).use {
                assertTrue(it.moveToFirst())
                it.getInt(0)
            }
            assertEquals(1, foreignKeys)
            val synchronous = migrated.db.rawQuery("PRAGMA synchronous", null).use {
                assertTrue(it.moveToFirst())
                it.getInt(0)
            }
            assertEquals(1, synchronous)
            val journal = migrated.db.rawQuery("PRAGMA journal_mode", null).use {
                assertTrue(it.moveToFirst())
                it.getString(0).lowercase()
            }
            assertTrue(journal == "wal" || journal == "delete")
        } finally {
            migrated.db.close()
            targetDir.deleteRecursively()
            listOf("", "-wal", "-shm").forEach { File(legacy.absolutePath + it).delete() }
        }
    }

    @Test fun migrationMarkerDoesNotBypassDestinationHealthCheck() {
        val ctx = context
        val legacy = ctx.getDatabasePath(IndexDb.NAME)
        legacy.parentFile?.mkdirs()
        listOf("", "-wal", "-shm").forEach { File(legacy.absolutePath + it).delete() }
        val targetDir = File(ctx.cacheDir, "migration-marker-" + System.nanoTime()).apply { mkdirs() }
        val destination = File(targetDir, IndexDb.NAME)

        val original = IndexDb.open(ctx)
        original.db.execSQL(
            "INSERT OR REPLACE INTO meta(k, v) VALUES(?, ?)",
            arrayOf<Any>("migration-marker-regression", "preserved"),
        )
        original.db.close()

        // Simulate a process death after the marker was committed but before the
        // destination passed the final schema/quick_check validation.
        val interrupted = SQLiteDatabase.openOrCreateDatabase(destination, null)
        try {
            interrupted.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT)")
            interrupted.execSQL(
                "INSERT INTO meta(k, v) VALUES(?, ?)",
                arrayOf<Any>("location_migration_v1", "1"),
            )
        } finally {
            interrupted.close()
        }

        val migrated = IndexDb.open(ctx, targetDir.absolutePath)
        try {
            val value = migrated.db.rawQuery(
                "SELECT v FROM meta WHERE k = ?",
                arrayOf("migration-marker-regression"),
            ).use { if (it.moveToFirst()) it.getString(0) else null }
            assertEquals("preserved", value)
            assertFalse("legacy source is retired only after the replacement validates", legacy.exists())
            assertTrue(
                "the marker-bearing but unhealthy target is quarantined",
                targetDir.listFiles().orEmpty().any { it.name.contains(".incomplete-") },
            )
        } finally {
            migrated.db.close()
            targetDir.deleteRecursively()
            listOf("", "-wal", "-shm").forEach { File(legacy.absolutePath + it).delete() }
        }
    }

    @Test fun localIndexDoesNotFollowSymlinkBackToAnAncestor() = runBlocking {
        val ctx = context
        val root = File(ctx.cacheDir, "symlink-cycle-" + System.nanoTime()).apply { mkdirs() }
        val child = File(root, "child").apply { mkdirs() }
        val back = File(child, "back")
        val dbDir = File(ctx.cacheDir, "symlink-cycle-db-" + System.nanoTime())
        Os.symlink(root.absolutePath, back.absolutePath)
        val index = SqliteIndex(ctx, Vfs(listOf(LocalProvider(listOf(root), stats = OsStats))), dbDir = dbDir.absolutePath)
        try {
            val result = index.crawl(listOf(vpath(root)), budgetMs = 20_000)
            assertTrue(result.complete)
            assertTrue("the symlink itself remains visible", index.idFor(vpath(back)) != null)
            assertNull("the scanner must not recurse through the symlink into an ancestor",
                index.idFor(vpath(File(back, "child"))))
        } finally {
            index.close()
            back.delete()
            root.deleteRecursively()
            dbDir.deleteRecursively()
        }
    }

    @Test fun successfulEmptyExtractionRemovesOldFacts() = runBlocking {
        val ctx = context
        val root = File(ctx.cacheDir, "facts-empty-" + System.nanoTime()).apply { mkdirs() }
        val dbDir = File(ctx.cacheDir, "facts-db-" + System.nanoTime())
        val file = File(root, "sample.apk").apply { writeText("first") }
        val extractor = MutableExtractor().apply {
            answer = mapOf("pkg" to listOf("dev.old.app"), "label" to listOf("Old"))
        }
        val vfs = Vfs(listOf(LocalProvider(listOf(root))))
        val index = SqliteIndex(ctx, vfs, extractors = listOf(extractor), dbDir = dbDir.absolutePath)
        try {
            index.crawl(listOf(vpath(root)), budgetMs = 20_000)
            val id = index.idFor(vpath(file))!!
            assertEquals(listOf("dev.old.app"), index.innerOf(id, "pkg"))
            assertEquals(listOf("Old"), index.innerOf(id, "label"))

            extractor.answer = emptyMap()
            file.writeText("second-content")
            file.setLastModified(file.lastModified() + 5_000)
            File(root, "directory-change.marker").writeText("changed")
            root.setLastModified(root.lastModified() + 10_000)
            index.crawl(listOf(vpath(root)), budgetMs = 20_000)

            assertTrue(index.innerOf(id, "pkg").isEmpty())
            assertTrue(index.innerOf(id, "label").isEmpty())
        } finally {
            index.close()
            root.deleteRecursively()
            dbDir.deleteRecursively()
        }
    }

    @Test fun failedExtractionPreservesOldFactsAndRetriesOnNextCrawl() = runBlocking {
        val ctx = context
        val root = File(ctx.cacheDir, "facts-retry-" + System.nanoTime()).apply { mkdirs() }
        val dbDir = File(ctx.cacheDir, "facts-retry-db-" + System.nanoTime())
        val file = File(root, "sample.apk").apply { writeText("apk-old") }
        val extractor = MutableExtractor().apply {
            answer = mapOf("pkg" to listOf("dev.old.app"))
        }
        val vfs = Vfs(listOf(LocalProvider(listOf(root))))
        val index = SqliteIndex(ctx, vfs, extractors = listOf(extractor), dbDir = dbDir.absolutePath)
        try {
            index.crawl(listOf(vpath(root)), budgetMs = 20_000)
            val id = index.idFor(vpath(file))!!
            assertEquals(listOf("dev.old.app"), index.innerOf(id, "pkg"))

            extractor.answer = mapOf("pkg" to listOf("dev.recovered.app"))
            extractor.failuresRemaining = 1
            file.writeText("apk-new")
            File(root, "directory-change.marker").writeText("changed")
            root.setLastModified(root.lastModified() + 10_000)
            index.crawl(listOf(vpath(root)), budgetMs = 20_000)
            assertEquals(2, extractor.calls)
            assertEquals("failed parsing must not erase the last known facts",
                listOf("dev.old.app"), index.innerOf(id, "pkg"))

            index.crawl(listOf(vpath(root)), budgetMs = 20_000)
            assertEquals(3, extractor.calls)
            assertEquals(listOf("dev.recovered.app"), index.innerOf(id, "pkg"))
        } finally {
            index.close()
            root.deleteRecursively()
            dbDir.deleteRecursively()
        }
    }

    private class MutableExtractor : FactExtractor {
        override val extensions = setOf("apk")
        override val factKinds = setOf("pkg", "label")
        var answer: Map<String, List<String>> = emptyMap()
        var failuresRemaining = 0
        var calls = 0

        override suspend fun facts(node: VNode): Map<String, List<String>> {
            calls++
            if (failuresRemaining > 0) {
                failuresRemaining--
                throw IOException("simulated extraction failure")
            }
            return answer
        }
    }

    private fun vpath(file: File) =
        VPath.of("local", file.absolutePath.replace(File.separatorChar, '/'))
}
