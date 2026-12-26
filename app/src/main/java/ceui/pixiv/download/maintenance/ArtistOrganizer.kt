package ceui.pixiv.download.maintenance

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Docs
import ceui.lisa.core.ManagerReactive
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.Params
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.download.importer.DownloadTreeScanner
import ceui.pixiv.download.importer.NameParser
import ceui.pixiv.download.importer.ScannedFile
import ceui.pixiv.download.queue.ContentPhases
import ceui.pixiv.download.queue.ContentQueueStore.Pool
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.profile.ProfileMetadataReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Only local ExternalStorageProvider has the path-based IDs needed for crash reconciliation. */
internal class ArtistOrganizer(private val app: Context, private val tree: Uri, private val destination: Uri? = null) {
    data class Record(val path: String, val indexedPid: Long, val pid: Long, val name: String, val author: Long)
    data class Move(val file: ScannedFile, val record: Record?, val folder: String, val proof: ArtistResolver.Proof, val uid: Long)
    data class Calibration(val shape: String, val column: Int?, val confirmedUid: Long? = null)
    class Group(val shape: String, val rule: Int?, val confirmedUid: Long?) {
        var count = 0
        var matched = 0
        val examples = mutableListOf<String>()
    }
    class Plan {
        val moves = mutableListOf<Move>()
        val groups = mutableListOf<Group>()
        var conflicts = 0
        var total = 0
        var already = 0
        var unsupported = 0
        var recordConflicts = 0
        var unverified = 0
    }

    private val db get() = AppDatabase.getAppDatabase(app)
    private val resolver get() = app.contentResolver
    private val prefs get() = app.getSharedPreferences("artist_organizer_v1", Context.MODE_PRIVATE)
    val rootId = Docs.getTreeDocumentId(tree)
    private val formatKey = "format/$tree"
    val format get() = prefs.getString(formatKey, null) ?: ArtistFolders.DEFAULT
    private val rulePrefix = "rule/$tree/"
    private val uidPrefix = "confirmed/$tree/"
    private val journal = "pending/$tree"
    private fun doc(id: String): Uri = Docs.buildDocumentUriUsingTree(tree, id)
    private fun child(id: String, name: String) = id + (if (id.endsWith(':')) "" else "/") + name

    suspend fun plan(progress: (Int) -> Unit, change: Calibration? = null, newFormat: String? = null) = withContext(Dispatchers.IO) {
        require(tree.authority == "com.android.externalstorage.documents")
        lock.withLock {
            recover()
            newFormat?.let {
                require(ArtistFolders.render(it, Long.MAX_VALUE, "画师") != null)
                check(prefs.edit().putString(formatKey, it).commit())
            }
            val pattern = format
            change?.let { (shape, rule, confirmedUid) ->
                val editor = prefs.edit()
                if (rule == null) editor.remove(rulePrefix + shape) else editor.putInt(rulePrefix + shape, rule)
                if (confirmedUid == null) editor.remove(uidPrefix + shape)
                else editor.putLong(uidPrefix + shape, confirmedUid)
                check(editor.commit())
            }
            val files = ArrayList<ScannedFile>()
            DownloadTreeScanner.scan(app, tree, { n, _ -> progress(n) }) { files.add(it) }
            val plan = Plan()
            plan.total = files.size
            if (files.isEmpty()) return@withLock plan
            val names = ArtistResolver(NameParser.buildCandidates())
            val records = loadIndex(names, files.mapTo(HashSet()) { Docs.getDocumentId(it.docUri) })
            for (file in files) {
                val record = records[Docs.getDocumentId(file.docUri)] ?: continue
                if (record.name == file.displayName) names.observe(file.displayName, record.pid)
            }
            val groups = HashMap<String, Group>()
            val rules = prefs.all
            val folders = HashMap<Long, String>()
            val existing = HashMap<Long, String>()
            val recognized = mutableMapOf<String, Long>()
            if (pattern == ArtistFolders.DEFAULT) {
                for (file in files) {
                    val segment = Docs.getDocumentId(file.docUri).removePrefix(child(rootId, "")).substringBefore('/')
                    val artist = ArtistFolders.legacyUid(segment) ?: continue
                    if (ArtistFolders.key(child(rootId, segment)) in rules &&
                        rules[ArtistFolders.key(child(rootId, segment))] != artist) continue
                    existing[artist] = if ((existing[artist] ?: segment) == segment) segment else ""
                }
            }
            for ((i, file) in files.withIndex()) {
                if (i % 128 == 0) currentCoroutineContext().ensureActive()
                val id = Docs.getDocumentId(file.docUri)
                val name = file.displayName
                if (!id.endsWith("/$name") && id != child(rootId, name)) continue
                if (!id.startsWith(child(rootId, "")) || name.isBlank() || '/' in name || '\\' in name ||
                    name == "." || name == "..") continue
                if (ArtistFolders.archived(id, rules)) {
                    plan.already++
                    continue
                }
                val record = records[id]
                val fields = ArtistResolver.fields(name)
                val group = groups.getOrPut(fields.shape) {
                    Group(fields.shape, rules[rulePrefix + fields.shape] as? Int, rules[uidPrefix + fields.shape] as? Long)
                }
                group.count++
                if (group.examples.size < 3) group.examples.add(name)
                val decision = names.decide(name, record?.let { if (it.name == name) it.pid else -1L }, group.rule, fields, group.confirmedUid)
                if (decision.proof == ArtistResolver.Proof.CONFLICT) plan.conflicts++
                val uid = decision.uid ?: continue
                if (uid <= 0 || existing[uid] == "") {
                    plan.conflicts++
                    continue
                }
                val folder = existing[uid] ?: folders.getOrPut(uid) {
                    ArtistFolders.render(pattern, uid, names.artist(uid)).orEmpty()
                }
                val folderId = child(rootId, folder)
                val owner = rules[ArtistFolders.key(folderId)]
                if (folder.isEmpty() || (owner != null && owner != uid)) {
                    plan.conflicts++
                    continue
                }
                if (id.startsWith("$folderId/", ignoreCase = true)) {
                    recognized[ArtistFolders.key(folderId)] = uid
                    plan.already++
                    continue
                }
                group.matched++
                plan.moves.add(Move(file, record, folder, decision.proof, uid))
            }
            // Remember exact, UID-backed matches even if there is nothing to move.
            if (recognized.isNotEmpty()) {
                val editor = prefs.edit()
                recognized.forEach { (key, uid) -> editor.putLong(key, uid) }
                check(editor.commit())
            }
            plan.groups.addAll(groups.values.filter { '#' in it.shape }.sortedByDescending { it.count - it.matched })
            plan
        }
    }

    private suspend fun loadIndex(index: ArtistResolver, wanted: Set<String>): Map<String, Record> {
        val dao = db.profileAnalyticsDao()
        val uid = SessionManager.loggedInUid
        if (uid > 0) for (restrict in MirrorRestrict.entries) {
            val key = BookmarkShelf(uid, MirrorContentType.ILLUST, restrict).key
            var after = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val rows = dao.bookmarkBatch(key, after, 96)
                if (rows.isEmpty()) break
                for (row in rows) {
                    val m = ProfileMetadataReader.read(row.payloadJson, row.targetId, includeTags = false)
                    if (m.id == row.targetId && m.kind != "novel") index.remember(m.id, m.authorId, m.authorName)
                }
                after = rows.last().targetId
            }
        }
        val records = HashMap<String, Record>()
        val ceiling = dao.downloadCeiling()
        var after = 0L
        while (after < ceiling) {
            currentCoroutineContext().ensureActive()
            val rows = dao.downloadBatch(after, ceiling, 96)
            if (rows.isEmpty()) break
            for (row in rows) {
                if (Params.NOVEL_KEY in row.fileName) continue
                val m = ProfileMetadataReader.read(row.illustGson, row.illustId, includeTags = false)
                val valid = m.kind != "novel" && (row.illustId <= 0L || m.id == row.illustId)
                if (valid) index.remember(m.id, m.authorId, m.authorName)
                val uri = Uri.parse(row.filePath)
                if (uri.authority != tree.authority) continue
                val id = runCatching { Docs.getDocumentId(uri) }.getOrNull() ?: continue
                if (id !in wanted) continue
                val pid = if (valid && id !in records) m.id else -1L
                records[id] = Record(row.filePath, row.illustId, pid, row.fileName, m.authorId)
            }
            after = rows.last().sequence
        }
        return records
    }

    class Restore(val total: Int, val occupied: Set<String>) {
        var already = 0
        val candidates = mutableListOf<ArchiveRestore.Candidate<Move>>()

        fun select(scope: String, includeUnverified: Boolean = false): Plan {
            val selected = ArchiveRestore.select(candidates, occupied, scope, includeUnverified)
            return Plan().apply {
                total = this@Restore.total
                already = this@Restore.already
                moves.addAll(selected.moves)
                conflicts = selected.duplicates
                unsupported = selected.unsupported
                recordConflicts = selected.recordConflicts
                unverified = selected.unverified
            }
        }

        fun scopes(includeUnverified: Boolean) = ArchiveRestore.scopes(candidates, includeUnverified)
    }

    val targetId get() = Docs.getTreeDocumentId(requireNotNull(destination))

    class UnsupportedDestination : IllegalStateException()

    private fun checkDestination() {
        val target = requireNotNull(destination)
        val grants = resolver.persistedUriPermissions.filter { it.isReadPermission && it.isWritePermission }
        check(RestoreTrees(tree, target).authorized(grants.mapTo(hashSetOf()) { it.uri }))
        check(resolver.getType(doc(rootId)) == Docs.Document.MIME_TYPE_DIR)
        val dir = Docs.buildDocumentUriUsingTree(target, targetId)
        check(resolver.getType(dir) == Docs.Document.MIME_TYPE_DIR)
        val writable = resolver.query(dir, arrayOf(Docs.Document.COLUMN_FLAGS), null, null, null)?.use {
            it.moveToFirst() && RestoreTrees.writable(it.getInt(0))
        }
        if (writable != true) throw UnsupportedDestination()
    }

    suspend fun restorePreview(progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        require(tree.authority == "com.android.externalstorage.documents")
        lock.withLock {
            recover()
            checkDestination()
            val files = arrayListOf<ScannedFile>()
            val excluded = ArchiveRestore.excluded(rootId, targetId)
            DownloadTreeScanner.scanExcluding(app, tree, excluded, { n, _ -> progress(n) }) { files.add(it) }
            val result = Restore(files.size, children(targetId, requireNotNull(destination)))
            if (files.size >= DownloadTreeScanner.MAX_FILES) return@withLock result
            val records = loadIndex(ArtistResolver(NameParser.buildCandidates()),
                files.mapTo(HashSet()) { Docs.getDocumentId(it.docUri) })
            val history = prefs.all
            for (file in files) {
                currentCoroutineContext().ensureActive()
                val id = Docs.getDocumentId(file.docUri)
                val location = ArchiveRestore.location(rootId, targetId, id, file.displayName) ?: continue
                if (location.already) {
                    result.already++
                    continue
                }
                val parent = location.relativeParent
                val parentId = location.parentId
                val record = records[id]
                val recordConflict = record != null && (record.pid <= 0 || record.name != file.displayName)
                val owner = history[ArtistFolders.key(parentId)] as? Long
                val moved = history["moved/$id"] == ArchiveRestore.stamp(file.size, file.lastModified)
                val verified = !recordConflict &&
                    ArchiveRestore.trusted(parentId.substringAfter(':'), owner, record?.author, moved)
                val supported = !recordConflict && file.size > 0 && file.lastModified > 0 &&
                    runCatching { matches(file.docUri, file.size, file.lastModified, true) }.getOrDefault(false)
                // A missing history record is not a conflict: explicit physical scope may move
                // it without inventing a record. An existing contradictory/duplicate record
                // stays untouched, because the crash journal cannot safely reconcile it.
                result.candidates.add(ArchiveRestore.Candidate(parent, file.displayName,
                    Move(file, if (recordConflict) null else record, "",
                        if (verified) ArtistResolver.Proof.RECORD else ArtistResolver.Proof.UNKNOWN, 0),
                    verified, supported, recordConflict))
            }
            result
        }
    }

    suspend fun apply(plan: Plan, progress: (Int, Int) -> Unit): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            recover()
            if (destination != null) checkDestination()
            var moved = 0
            val folders = HashMap<String, Destination>()
            try {
                for (batch in plan.moves.chunked(16)) {
                    ContentPhases.run("artist-organizer", "move", tree.toString(), Pool.COPY) {
                        for (entry in batch) {
                            currentCoroutineContext().ensureActive()
                            if (move(entry, folders)) moved++
                        }
                    }
                    progress(moved, plan.moves.size)
                }
            } finally {
                if (moved > 0) ManagerReactive.pokeDoneTable()
            }
            moved
        }
    }

    private class Destination(val uri: Uri, val files: MutableSet<String>)

    // Query a directory just once. DocumentsProvider may return null for a missing document,
    // which is indistinguishable from provider failure on a per-document query.
    private fun children(id: String, grant: Uri = tree): MutableSet<String> {
        val names = HashSet<String>()
        val uri = Docs.buildChildDocumentsUriUsingTree(grant, id)
        checkNotNull(resolver.query(uri, arrayOf(Docs.Document.COLUMN_DISPLAY_NAME), null, null, null)).use {
            while (it.moveToNext()) names.add(it.getString(0).lowercase())
        }
        return names
    }

    private fun move(entry: Move, folders: MutableMap<String, Destination>): Boolean {
        val file = entry.file
        val src = file.docUri
        val name = file.displayName
        val parentId = Docs.getDocumentId(src).removeSuffix(name).trimEnd('/')
        val restoring = entry.folder.isEmpty()
        val grant = if (restoring) requireNotNull(destination) else tree
        val folderId = if (restoring) targetId else child(rootId, entry.folder)
        if (parentId.equals(folderId, ignoreCase = true)) return false
        if (restoring) {
            if (src.authority != tree.authority || Docs.getTreeDocumentId(src) != rootId) return false
            val location = ArchiveRestore.location(rootId, folderId, Docs.getDocumentId(src), name) ?: return false
            if (location.already || location.parentId != parentId) return false
        }
        val dest = Docs.buildDocumentUriUsingTree(grant, child(folderId, name))
        if (file.size <= 0 || file.lastModified <= 0 || src == dest) return false
        val target = try {
            if (!matches(src, file.size, file.lastModified, true)) return false
            folders.getOrPut(folderId) {
                var parent = rootId
                if (!restoring) for (segment in entry.folder.split('/')) {
                    val next = child(parent, segment)
                    if (prefs.getLong(ArtistFolders.key(next), entry.uid) != entry.uid) return false
                    val dir = doc(next)
                    if (resolver.getType(dir) == null) {
                        check(segment.lowercase() !in children(parent))
                        check(Docs.createDocument(resolver, doc(parent), Docs.Document.MIME_TYPE_DIR, segment) == dir)
                    }
                    check(resolver.getType(dir) == Docs.Document.MIME_TYPE_DIR)
                    parent = next
                }
                val dir = Docs.buildDocumentUriUsingTree(grant, folderId)
                Destination(dir, children(folderId, grant))
            }
        } catch (_: Exception) { return false }
        val key = ArtistFolders.key(folderId)
        if (!restoring && prefs.getLong(key, entry.uid) != entry.uid) return false
        if (!ArtistFolders.reserve(target.files, name)) return false

        // One durable intent at a time. Never copy/delete as a fallback, even on provider failure.
        val intent = JSONObject().put("src", src.toString()).put("dest", dest.toString())
            .put("size", file.size).put("time", file.lastModified).put("name", name)
        entry.record?.let { intent.put("path", it.path).put("pid", it.indexedPid) }
        if (!restoring && entry.record == null) intent.put("remember", true)
        val editor = prefs.edit().putString(journal, intent.toString())
        if (!restoring) editor.putLong(key, entry.uid)
        check(editor.commit())
        // The local provider also rejects a target created after the directory snapshot.
        val moved = runCatching { Docs.moveDocument(resolver, src, doc(parentId), target.uri) }.getOrNull()
        return reconcile(intent, moved == dest)
    }

    private val projection = arrayOf(Docs.Document.COLUMN_SIZE, Docs.Document.COLUMN_LAST_MODIFIED,
        Docs.Document.COLUMN_FLAGS)
    private fun matches(uri: Uri, size: Long, time: Long, requireMove: Boolean = false): Boolean =
        resolver.query(uri, projection, null, null, null)?.use {
            it.moveToFirst() && it.getLong(0) == size && it.getLong(1) == time &&
                (!requireMove || RestoreTrees.movable(it.getInt(2)))
        } == true

    private fun clearJournal() = check(prefs.edit().remove(journal).commit())
    private fun recover() {
        val pending = prefs.getString(journal, null) ?: return
        if (reconcile(JSONObject(pending))) ManagerReactive.pokeDoneTable()
    }

    private fun reconcile(intent: JSONObject, confirmed: Boolean = false): Boolean {
        val src = Uri.parse(intent.getString("src"))
        val dest = Uri.parse(intent.getString("dest"))
        val size = intent.getLong("size")
        val time = intent.getLong("time")
        if (!confirmed) {
            val name = intent.getString("name")
            val parent = Docs.getDocumentId(src).removeSuffix(name).trimEnd('/')
            if (name.lowercase() in children(parent)) {
                clearJournal()
                return false
            }
        }
        check(matches(dest, size, time))
        val dao = db.profileAnalyticsDao()
        db.runInTransaction {
            if (intent.has("path")) {
                val old = intent.getString("path")
                val name = intent.getString("name")
                val pid = intent.getLong("pid")
                check(dao.relocateDownload(name, pid, old, dest.toString()) == 1 ||
                    dao.relocateDownload(name, pid, dest.toString(), dest.toString()) == 1)
                if (old != src.toString()) dao.relocateTags(old, dest.toString())
            }
            dao.relocateTags(src.toString(), dest.toString())
        }
        val editor = prefs.edit().remove(journal).remove("moved/${Docs.getDocumentId(src)}")
        if (intent.optBoolean("remember")) {
            editor.putString("moved/${Docs.getDocumentId(dest)}", ArchiveRestore.stamp(size, time))
        }
        check(editor.commit())
        return true
    }

    companion object {
        internal val lock = Mutex()
    }
}
