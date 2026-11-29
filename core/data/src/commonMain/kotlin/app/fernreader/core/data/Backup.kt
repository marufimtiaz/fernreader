package app.fernreader.core.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Why a file could not be restored. */
sealed class BackupException(message: String) : Exception(message) {
    class NotABackup(detail: String) : BackupException(detail)
    /** Written by a newer app version than this one understands. */
    class TooNew(val version: Int) : BackupException("backup version $version")
}

/** What a restore did (shown to the user). Books "waiting" are not on this device yet; they attach when found. */
data class RestoreResult(
    val booksMatched: Int, val booksWaiting: Int, val positions: Int, val collections: Int, val settings: Int,
    /** Rows taken from the file (new or newer here), tombstones included. */
    val bookmarks: Int = 0, val annotations: Int = 0,
)

/**
 * F-090 / R-009 / C-011: the backup file. Library metadata, reading positions, bookmarks, annotations (highlights,
 * underlines and notes; C-041: added to version 1 by M6), collections and settings — never the books themselves or where
 * their files are (device-local), except the last location of a separate copy (C-096), the only way to tell its file
 * from the identical ones. Every entry keeps its stable id, change timestamp and tombstone (F-115), so
 * tombstones are exported too. Search history is not (C-043).
 *
 * Restore merges: books are matched by identity key; for the same item the newer `updatedAt` wins, so neither an
 * older backup nor an older local state undoes a later change, and a newer tombstone deletes. A book that is not on
 * this device is kept as a pending identity (a book row with no file), which a later scan or open attaches to; its
 * position, bookmarks and annotations wait on that row. Rows whose book is not in the file at all are skipped.
 * A separate copy (C-096) has a key of its own, so it arrives as such a row and then takes its file from the book of
 * the same content, if this device has one to spare ([LibraryDao.adoptCopyFiles]); else it waits for a scan.
 * Older file versions are upgraded by [migrations] first, so every backup ever written stays restorable.
 */
class Backup(
    private val db: AppDatabase,
    private val clock: HybridClock,
    /** Whether a folder exists here: another device's discovery folder is not restored (every scan would fail). */
    private val folderExists: (String) -> Boolean = { true },
) {
    suspend fun export(appVersion: String): String {
        val d = db.backupDao()
        val file = BackupFileV1(
            createdAt = clock.now(), app = appVersion,
            books = d.books().map { BackupBook(it.id, it.identityKey, it.title, it.authors.split('\n').filter(String::isNotBlank), it.addedAt, it.lastOpenedAt, it.hidden, it.hiddenUpdatedAt, it.updatedAt, it.deleted, it.separateOf, it.separatePath, it.separateMtimeMs, it.format) },
            positions = d.positions(),
            bookmarks = d.bookmarks(),
            annotations = d.annotations(),
            collections = db.collectionDao().all(),
            collectionBooks = db.collectionDao().memberships(),
            settings = d.settings().filter { it.key !in SettingsStore.LOCAL_KEYS }, // C-122: tabs are this device's
        )
        return JSON.encodeToString(BackupFileV1.serializer(), file)
    }

    suspend fun restore(text: String): RestoreResult = restore(parse(text))

    /** Restores a file already [parse]d (off the main thread). One transaction: all of it or nothing. */
    suspend fun restore(parsed: BackupFileV1): RestoreResult {
        val file = bounded(parsed, clock.wallNow() + MAX_SKEW_MS)
        val result = db.useWriterConnection { t -> t.immediateTransaction { merge(file) } }
        // Later local changes get later stamps than anything restored (seedClock repeats this at every start).
        clock.observe(newestStamp(file))
        return result
    }

    private fun newestStamp(f: BackupFileV1): Long =
        (f.books.map { maxOf(it.updatedAt, it.hiddenUpdatedAt) } + f.positions.map { it.updatedAt } + f.bookmarks.map { it.updatedAt } +
            f.annotations.map { it.updatedAt } + f.collections.map { it.updatedAt } +
            f.collectionBooks.map { it.updatedAt } + f.settings.map { it.updatedAt }).maxOrNull() ?: 0L

    /**
     * Stamps from another device's clock are accepted up to [limit] (a day ahead of this device): a damaged or hostile
     * file with a far-future stamp would otherwise make its rows impossible to change here.
     */
    private fun bounded(f: BackupFileV1, limit: Long): BackupFileV1 {
        fun b(x: Long) = minOf(x, limit)
        return f.copy(
            books = f.books.map { it.copy(updatedAt = b(it.updatedAt), hiddenUpdatedAt = b(it.hiddenUpdatedAt), addedAt = b(it.addedAt), lastOpenedAt = it.lastOpenedAt?.let(::b)) },
            positions = f.positions.map { it.copy(updatedAt = b(it.updatedAt)) },
            bookmarks = f.bookmarks.map { it.copy(updatedAt = b(it.updatedAt), createdAt = b(it.createdAt)) },
            annotations = f.annotations.map { it.copy(updatedAt = b(it.updatedAt), createdAt = b(it.createdAt)) },
            collections = f.collections.map { it.copy(updatedAt = b(it.updatedAt), createdAt = b(it.createdAt)) },
            collectionBooks = f.collectionBooks.map { it.copy(updatedAt = b(it.updatedAt)) },
            settings = f.settings.map { it.copy(updatedAt = b(it.updatedAt)) },
        )
    }

    private suspend fun merge(f: BackupFileV1): RestoreResult {
        val d = db.backupDao(); val lib = db.libraryDao(); val cd = db.collectionDao()
        // Books: backup id → local id.
        val bookIds = HashMap<String, String>()
        var matched = 0; var waiting = 0
        for (b in f.books) {
            // Same stable id = same book (F-115), even if its file changed in place since the backup (new identity, C-009).
            val local = lib.byIdentity(b.identityKey) ?: lib.byId(b.id)
            if (local != null) {
                bookIds[b.id] = local.id
                if (!local.deleted || lib.filesOf(local.id).isNotEmpty()) matched++ else waiting++
                val hiddenNewer = b.hiddenUpdatedAt > local.hiddenUpdatedAt
                d.mergeBook(
                    local.id,
                    hidden = if (hiddenNewer) b.hidden else local.hidden,
                    hiddenUpdatedAt = maxOf(b.hiddenUpdatedAt, local.hiddenUpdatedAt),
                    addedAt = minOf(b.addedAt, local.addedAt),
                    lastOpenedAt = listOfNotNull(b.lastOpenedAt, local.lastOpenedAt).maxOrNull(),
                    updatedAt = maxOf(b.updatedAt, local.updatedAt),
                )
            } else {
                val id = if (lib.byId(b.id) == null) b.id else newId()
                bookIds[b.id] = id
                waiting++
                // No file here yet: a tombstoned row that keeps the identity. A scan that finds the file revives it.
                val authors = b.authors.joinToString("\n")
                lib.insertBook(
                    BookEntity(
                        id = id, identityKey = b.identityKey, title = b.title, sortTitle = app.fernreader.core.epub.meta.MetadataReader.sortKey(b.title),
                        authors = authors, sortAuthor = b.authors.firstOrNull()?.lowercase() ?: "", language = null, titleDirection = "auto",
                        coverThumb = null, addedAt = b.addedAt, lastOpenedAt = b.lastOpenedAt, hidden = b.hidden, updatedAt = b.updatedAt,
                        deleted = true, hiddenUpdatedAt = b.hiddenUpdatedAt,
                        separateOf = b.separateOf, separatePath = b.separatePath, separateMtimeMs = b.separateMtimeMs,
                        format = b.format,
                    ),
                )
            }
        }
        for (key in f.books.mapNotNull { it.separateOf }.distinct()) {
            val found = lib.adoptCopyFiles(key, clock.now())
            matched += found; waiting -= found
        }
        // Positions: one per book; the newer one wins.
        var positions = 0
        for (p in f.positions) {
            val bookId = bookIds[p.bookId] ?: continue
            val cur = db.positionDao().anyRow(bookId)
            if (cur == null || p.updatedAt > cur.updatedAt) {
                // A row id another book already uses here is never taken over (upsert would move that row).
                val id = cur?.id ?: if (d.positionIdTaken(p.id)) newId() else p.id
                db.positionDao().upsert(p.copy(id = id, bookId = bookId)); positions++
            }
        }
        // Bookmarks and annotations: by row id (F-115); the newer stamp wins, equal keeps the local row, so a newer
        // tombstone deletes and an older one is ignored. A row new here is taken as it is, tombstone included (it keeps
        // the deletion for a later sync). Same rule as positions for the book: the local (or pending) book, else skipped.
        var bookmarks = 0
        for (b in f.bookmarks) {
            val bookId = bookIds[b.bookId] ?: continue
            val cur = db.bookmarkDao().anyRow(b.id)
            if (cur == null || b.updatedAt > cur.updatedAt) { db.bookmarkDao().upsert(b.copy(bookId = bookId)); bookmarks++ }
        }
        var annotations = 0
        for (a in f.annotations) {
            val bookId = bookIds[a.bookId] ?: continue
            val cur = db.annotationDao().anyRow(a.id)
            if (cur == null || a.updatedAt > cur.updatedAt) { db.annotationDao().upsert(a.copy(bookId = bookId)); annotations++ }
        }
        // Collections: by id, else by name among this device's live collections (no doubled "Classics").
        val collectionIds = HashMap<String, String>()
        var collections = 0
        val byName = cd.all().filter { !it.deleted }.associateBy { it.name.trim().lowercase() }
        for (c in f.collections) {
            val cur = cd.byId(c.id) ?: if (!c.deleted) byName[c.name.trim().lowercase()] else null
            collectionIds[c.id] = cur?.id ?: c.id
            if (cur == null) { cd.upsert(c); collections++ }
            else if (cur.id == c.id && c.updatedAt > cur.updatedAt) { cd.upsert(c.copy(createdAt = minOf(c.createdAt, cur.createdAt))); collections++ }
        }
        for (m in f.collectionBooks) {
            val cid = collectionIds[m.collectionId] ?: continue
            val bid = bookIds[m.bookId] ?: continue
            val cur = cd.membership(cid, bid)
            if (cur == null) cd.upsertMembership(m.copy(id = if (d.membershipIdTaken(m.id)) newId() else m.id, collectionId = cid, bookId = bid))
            else if (m.updatedAt > cur.updatedAt) cd.upsertMembership(cur.copy(updatedAt = m.updatedAt, deleted = m.deleted))
        }
        // Settings: by key, newer wins.
        var settings = 0
        for (s in f.settings) {
            if (s.key == SettingsStore.LIBRARY_SCOPE && !s.deleted && !scopeUsable(s.json)) continue
            if (s.key in SettingsStore.LOCAL_KEYS) continue // C-122: never another device's tabs
            val cur = d.setting(s.key)
            if (cur == null || s.updatedAt > cur.updatedAt) { d.upsertSetting(s.copy(id = cur?.id ?: s.id)); settings++ }
        }
        return RestoreResult(matched, waiting, positions, collections, settings, bookmarks, annotations)
    }

    private fun scopeUsable(json: String): Boolean {
        val v = runCatching { Json.parseToJsonElement(json).jsonPrimitive.content }.getOrNull() ?: return false
        return v == "everywhere" || folderExists(v)
    }

    companion object {
        /** C-054: the format id written since the rename to FernReader. */
        const val FORMAT = "app.fernreader.backup"
        /** The id written before the rename; restore still accepts it (same format, same versions). */
        const val LEGACY_FORMAT = "app.epubreader.backup"
        private val FORMATS = setOf(FORMAT, LEGACY_FORMAT)
        const val VERSION = 1
        /** How far ahead of this device's clock a restored stamp may be. */
        const val MAX_SKEW_MS = 86_400_000L
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }

        /**
         * Upgrades an older file to the next version: `migrations[n]` turns version n into n + 1. Add an entry whenever
         * [VERSION] goes up; never change an old one (R-009: old backups stay restorable).
         */
        val migrations: Map<Int, (JsonObject) -> JsonObject> = emptyMap()

        /** "fernreader-backup-2026-10-31.json" for the system save dialog. */
        fun fileName(year: Int, month: Int, day: Int) = "fernreader-backup-%04d-%02d-%02d.json".format(year, month, day)

        fun parse(text: String): BackupFileV1 {
            if (FORMATS.none(text::contains)) throw BackupException.NotABackup("format") // cheap check before building a JSON tree
            var o = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: throw BackupException.NotABackup("not JSON")
            if ((o["format"] as? kotlinx.serialization.json.JsonPrimitive)?.content !in FORMATS) throw BackupException.NotABackup("format")
            var v = (o["version"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: throw BackupException.NotABackup("version")
            if (v > VERSION) throw BackupException.TooNew(v)
            if (v < 1) throw BackupException.NotABackup("version $v")
            while (v < VERSION) { o = migrations.getValue(v)(o); v++ }
            return try { JSON.decodeFromJsonElement(BackupFileV1.serializer(), o) } catch (e: Exception) { throw BackupException.NotABackup("damaged: ${e.message}") }
        }
    }
}

/**
 * Seeds [clock] with the newest stamp stored in any synced table, so every change made in this process is stamped
 * later than everything already stored, including rows restored from a device whose clock ran ahead (C-011).
 */
suspend fun seedClock(db: AppDatabase, clock: HybridClock) { clock.observe(db.backupDao().maxStamp() ?: 0L) }

private fun String.format(vararg a: Any): String {
    // commonMain has no String.format: only %0Nd is used here.
    var i = 0
    return Regex("%0(\\d)d").replace(this) { m -> a[i++].toString().padStart(m.groupValues[1].toInt(), '0') }
}

@Serializable
data class BackupBook(
    val id: String, val identityKey: String, val title: String, val authors: List<String>, val addedAt: Long, val lastOpenedAt: Long?,
    val hidden: Boolean, val hiddenUpdatedAt: Long = 0, val updatedAt: Long, val deleted: Boolean,
    /** C-096; absent in older files, which have no separate copies. */
    val separateOf: String? = null, val separatePath: String? = null, val separateMtimeMs: Long? = null,
    /** C-118; absent in older files, which hold EPUBs only. */
    val format: String = BookFormat.EPUB,
)

/**
 * Version 1 of the file. Every list is optional on parse (an M7 file has empty `bookmarks` and the placeholder
 * `highlights`, which is ignored like any unknown key); M6 writes `bookmarks` and `annotations` (C-041).
 */
@Serializable
data class BackupFileV1(
    val format: String = Backup.FORMAT,
    val version: Int = Backup.VERSION,
    val createdAt: Long,
    val app: String = "",
    val books: List<BackupBook> = emptyList(),
    val positions: List<ReadingPositionEntity> = emptyList(),
    val bookmarks: List<BookmarkEntity> = emptyList(),
    /** Highlights, underlines and notes: every annotation column. */
    val annotations: List<AnnotationEntity> = emptyList(),
    val collections: List<CollectionEntity> = emptyList(),
    @SerialName("collectionBooks") val collectionBooks: List<CollectionBookEntity> = emptyList(),
    val settings: List<SettingEntity> = emptyList(),
)

@Dao
interface BackupDao {
    @Query("SELECT * FROM book") suspend fun books(): List<BookEntity>
    @Query("SELECT * FROM reading_position") suspend fun positions(): List<ReadingPositionEntity>
    @Query("SELECT * FROM bookmark") suspend fun bookmarks(): List<BookmarkEntity>
    @Query("SELECT * FROM annotation") suspend fun annotations(): List<AnnotationEntity>
    @Query("SELECT * FROM setting") suspend fun settings(): List<SettingEntity>
    @Query("SELECT * FROM setting WHERE `key` = :key") suspend fun setting(key: String): SettingEntity?
    @Upsert suspend fun upsertSetting(s: SettingEntity)
    @Query("SELECT EXISTS(SELECT 1 FROM collection_book WHERE id = :id)") suspend fun membershipIdTaken(id: String): Boolean
    @Query("SELECT EXISTS(SELECT 1 FROM reading_position WHERE id = :id)") suspend fun positionIdTaken(id: String): Boolean
    /** The newest change stamp in any synced table (seeds the clock at start, see [seedClock]). */
    @Query(
        "SELECT MAX(x) FROM (SELECT MAX(updatedAt) AS x FROM book UNION ALL SELECT MAX(hiddenUpdatedAt) FROM book " +
            "UNION ALL SELECT MAX(updatedAt) FROM reading_position UNION ALL SELECT MAX(updatedAt) FROM collection " +
            "UNION ALL SELECT MAX(updatedAt) FROM collection_book UNION ALL SELECT MAX(updatedAt) FROM setting " +
            "UNION ALL SELECT MAX(updatedAt) FROM bookmark UNION ALL SELECT MAX(updatedAt) FROM annotation)",
    )
    suspend fun maxStamp(): Long?
    @Query("UPDATE book SET hidden = :hidden, hiddenUpdatedAt = :hiddenUpdatedAt, addedAt = :addedAt, lastOpenedAt = :lastOpenedAt, updatedAt = :updatedAt WHERE id = :id")
    suspend fun mergeBook(id: String, hidden: Boolean, hiddenUpdatedAt: Long, addedAt: Long, lastOpenedAt: Long?, updatedAt: Long)
}
