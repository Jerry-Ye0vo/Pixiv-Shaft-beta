package ceui.pixiv.download.maintenance

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract as Docs
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CancellationException

@Keep
internal object EmptyDirectoryNative {
    init { System.loadLibrary("shaft_filter") }
    external fun remove(path: ByteArray, anchor: Int, device: Long, inode: Long): Boolean
}

internal class EmptyDirectoryCleanup(private val app: Context, private val tree: Uri) {
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences("artist_organizer_v1", Context.MODE_PRIVATE)
    val root = Docs.getTreeDocumentId(tree)
    private val volume = root.substringBefore(':')
    private val base by lazy {
        if (Build.VERSION.SDK_INT < 30) null else
            app.getSystemService(StorageManager::class.java)?.storageVolumes?.singleOrNull {
                if (volume == "primary") it.isPrimary else it.uuid.equals(volume, true)
            }?.directory
    }

    init {
        require(tree.authority == ArchiveRestore.LOCAL && ':' in root &&
            root.substringAfter(':').split('/').all(EmptyDirectoryPlan::valid))
    }

    var nativeRestricted = false
        private set

    private fun protectedRoots(): Set<String> {
        val grants = resolver.persistedUriPermissions
        check(grants.any { it.uri == tree && it.isReadPermission && it.isWritePermission })
        return grants.mapNotNull {
            val uri = it.uri
            if (uri.authority == tree.authority && Docs.isTreeUri(uri)) Docs.getTreeDocumentId(uri).lowercase() else null
        }.toSet()
    }

    private fun list(id: String, progress: (Int) -> Unit = {}, checkActive: () -> Unit): EmptyDirectoryPlan.Listing? = try {
        val dirs = mutableListOf<String>()
        var blocked = false
        val uri = Docs.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_MIME_TYPE)
        resolver.query(uri, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.position % 256 == 0) {
                    checkActive()
                    progress(c.position + 1)
                }
                if (c.getString(1) != Docs.Document.MIME_TYPE_DIR) {
                    blocked = true
                    continue
                }
                val child = c.getString(0)
                if (child == null || !child.startsWith("$id/")) blocked = true
                else dirs.add(child.removePrefix("$id/"))
            }
            if (c.extras.getBoolean(Docs.EXTRA_LOADING) || c.extras.containsKey(Docs.EXTRA_ERROR)) null
            else EmptyDirectoryPlan.Listing(dirs, blocked)
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun path(id: String): File {
        require(id.startsWith("$root/") && id.substringAfter(':').split('/').all(EmptyDirectoryPlan::valid))
        val dir = File(requireNotNull(base), id.substringAfter(':'))
        check(dir.canonicalFile == dir)
        return dir
    }

    private fun identify(id: String): EmptyDirectoryPlan.Node? = try {
        val dir = path(id)
        val stat = Os.lstat(dir.path)
        if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_ino == 0L || !dir.canRead() ||
            !Os.access(requireNotNull(dir.parent), OsConstants.W_OK or OsConstants.X_OK)) null
        else EmptyDirectoryPlan.Node(id, stat.st_dev, stat.st_ino)
    } catch (_: Exception) { null }

    suspend fun preview(newGrant: Boolean, progress: (Int, Int) -> Unit) = withContext(Dispatchers.IO) {
        if (newGrant) resolver.takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val ctx = currentCoroutineContext()
        val protected = protectedRoots()
        nativeRestricted = base == null
        var directories = 0
        var last = 0L
        fun report(entries: Int) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (last == 0L || now - last >= 200) {
                last = now
                progress(directories, entries)
            }
        }
        EmptyDirectoryPlan.scan(root, protected, { id ->
            directories++
            report(0)
            val listing = list(id, ::report) { ctx.ensureActive() }
            if (listing == null || id == root || listing.blocked || base == null) listing
            else {
                // Providers may filter dotfiles. Never infer emptiness from a filtered view.
                val direct = try { path(id).list() } catch (_: Exception) { null }
                when {
                    direct == null -> { nativeRestricted = true; null }
                    direct.toSet() != listing.dirs.toSet() -> listing.copy(blocked = true)
                    else -> listing
                }
            }
        }, { id ->
            identify(id).also { if (it == null) nativeRestricted = true }
        }, { ctx.ensureActive() })
    }

    suspend fun clean(plan: EmptyDirectoryPlan.Preview) = withContext(Dispatchers.IO) {
        ArtistOrganizer.lock.withLock {
            val ctx = currentCoroutineContext()
            val skipped = mutableListOf<String>()
            val protected = protectedRoots()
            for (node in plan.candidates) {
                ctx.ensureActive()
                val id = node.id
                val listing = list(id) { ctx.ensureActive() }
                if (listing == null || listing.blocked || listing.dirs.isNotEmpty() ||
                    id.lowercase() in protected || identify(id) != node ||
                    runCatching { path(id).list()?.isEmpty() }.getOrNull() != true) {
                    skipped.add(id)
                    continue
                }
                ctx.ensureActive()
                val removed = try {
                    EmptyDirectoryNative.remove(path(id).path.toByteArray(),
                        requireNotNull(base).path.toByteArray().size, node.device, node.inode)
                } catch (_: Exception) { false } catch (_: LinkageError) { false }
                if (!removed) skipped.add(id)
                else if (prefs.contains(ArtistFolders.key(id))) prefs.edit().remove(ArtistFolders.key(id)).apply()
            }
            skipped
        }
    }
}
