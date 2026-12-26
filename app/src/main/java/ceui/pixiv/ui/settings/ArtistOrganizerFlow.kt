package ceui.pixiv.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import ceui.pixiv.download.maintenance.CleanupGrant
import ceui.pixiv.download.maintenance.EmptyDirectoryCleanup
import ceui.pixiv.download.maintenance.EmptyDirectoryPlan
import android.provider.DocumentsContract as Docs
import ceui.pixiv.download.maintenance.ArchiveRestore
import ceui.pixiv.download.maintenance.RestoreTrees
import android.view.View
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import ceui.pixiv.download.maintenance.ArtistFolders
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.pixiv.download.importer.DownloadTreeScanner
import ceui.pixiv.download.maintenance.ArtistOrganizer
import ceui.pixiv.download.maintenance.ArtistResolver
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ArtistOrganizerFlow(private val host: Fragment, private val restore: Boolean = false, private val cleanup: Boolean = false) {
    private var active: WitDialog? = null
    private var job: Job? = null
    private var trees = RestoreTrees()
    private val title get() = if (cleanup) R.string.empty_dir_title else if (restore) R.string.restore_title else R.string.artist_sort

    private val picker = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (restore) {
            if (uri != null) trees = trees.copy(source = uri)
            chooseTrees()
        } else if (uri != null) {
            if (uri.authority != ArchiveRestore.LOCAL) message(text(R.string.artist_local))
            else if (cleanup) previewCleanup(uri, true)
            else scan(uri, null)
        }
    }
    private val targetPicker = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) trees = trees.copy(target = uri)
        chooseTrees()
    }

    fun start() {
        if (cleanup) return chooseCleanup()
        if (!restore) return picker.launch(null)
        trees = RestoreTrees()
        chooseTrees()
    }

    private fun chooseCleanup() {
        val resolver = host.requireContext().applicationContext.contentResolver
        work {
            val grants = withContext(Dispatchers.IO) {
                resolver.persistedUriPermissions.mapNotNull {
                    CleanupGrant.from(it.uri, it.isReadPermission, it.isWritePermission)
                }.distinctBy { it.id }.sortedBy { it.id }
            }
            showCleanupGrants(grants)
        }
    }

    internal fun showCleanupGrants(grants: List<CleanupGrant>) {
        check(cleanup)
        panel(title, {
            row(text(R.string.cleanup_grants))
            row(text(R.string.cleanup_other)) {
                active?.dismiss()
                picker.launch(null)
            }
            grants.forEach { grant ->
                row(grant.id) { previewCleanup(grant.uri, false) }
            }
        })
    }

    private fun previewCleanup(uri: Uri, newGrant: Boolean) {
        val app = host.requireContext().applicationContext
        work { status ->
            val cleaner = EmptyDirectoryCleanup(app, uri)
            val plan = cleaner.preview(newGrant) { dirs, entries ->
                status(app.getString(R.string.cleanup_progress, dirs, entries))
            }
            cleanupPage(cleaner, plan)
        }
    }

    private fun chooseTrees() {
        val (from, to) = trees
        val ready = trees.ready
        val supported = trees.supported
        panel(title, {
            row(text(R.string.restore_source) + (from?.let { "\n" + Docs.getTreeDocumentId(it) } ?: "")) {
                active?.dismiss()
                picker.launch(null)
            }
            row(text(R.string.restore_choose) + (to?.let { "\n" + Docs.getTreeDocumentId(it) } ?: "")) {
                active?.dismiss()
                targetPicker.launch(null)
            }
            row(text(if (ready && !supported) R.string.restore_unavailable else R.string.restore_info))
        }, action = if (supported) R.string.restore_preview else null) {
            scan(requireNotNull(from), requireNotNull(to))
        }
    }

    private fun scan(uri: Uri, destination: Uri?) {
        val app = host.requireContext().applicationContext
        val organizer = ArtistOrganizer(app, uri, destination)
        work { status ->
            withContext(Dispatchers.IO) {
                for (grant in listOfNotNull(uri, destination).distinct()) {
                    app.contentResolver.takePersistableUriPermission(grant,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
            }
            if (restore) {
                val result = organizer.restorePreview { n -> status(app.getString(R.string.artist_progress, n)) }
                if (result.total >= DownloadTreeScanner.MAX_FILES) message(text(R.string.artist_limit))
                else restorePage(organizer, result, "")
            } else {
                val plan = organizer.plan({ n -> status(app.getString(R.string.artist_progress, n)) })
                preview(organizer, plan)
            }
        }
    }

    fun close() {
        job?.cancel()
        active?.dismiss()
        active = null
    }

    private fun text(id: Int, vararg args: Any) = host.getString(id, *args)
    private fun dp(n: Int) = (host.resources.displayMetrics.density * n).toInt()
    private fun message(body: String) {
        active?.dismiss()
        active = WitDialog.MessageDialogBuilder(host.requireContext())
            .setTitle(title).setMessage(body)
            .addAction(R.string.sure) { d, _ -> d.dismiss() }.create().also { it.show() }
    }

    private fun work(block: suspend ((String) -> Unit) -> Unit) {
        val status = TextView(host.requireContext()).apply { setText(R.string.rename_dl_scanning_start) }
        panel(title, { addView(status) }, cancel = { job?.cancel() })
        job = host.viewLifecycleOwner.lifecycleScope.launch {
            try {
                block { value -> status.post { status.text = value } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: ArtistOrganizer.UnsupportedDestination) {
                message(text(R.string.restore_readonly))
            } catch (_: Exception) {
                message(text(if (cleanup) R.string.empty_dir_failed else if (restore) R.string.artist_restore_failed else R.string.artist_failed))
            }
        }
    }

    private fun panel(title: Int, content: LinearLayout.() -> Unit, cancel: () -> Unit = {},
                      action: Int? = null, confirm: () -> Unit = {}) {
        active?.dismiss()
        val builder = object : WitDialog.CustomDialogBuilder(host.requireContext()) {
            override fun onCreateContent(dialog: WitDialog, parent: WitDialogView, context: Context): View =
                ScrollView(context).apply {
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(20), dp(8), dp(20), dp(12))
                        content()
                    })
                }
        }.setTitle(text(title)).addAction(text(R.string.cancel)) { d, _ -> d.dismiss(); cancel() }
        if (action != null) builder.addAction(text(action)) { d, _ -> d.dismiss(); confirm() }
        active = builder.create().also {
            it.setCanceledOnTouchOutside(false)
            it.setOnCancelListener { cancel() }
            it.show()
        }
    }

    private fun LinearLayout.row(label: String, click: (() -> Unit)? = null) {
        addView(TextView(context).apply {
            text = label
            setPadding(dp(8), dp(10), dp(8), dp(10))
            if (click != null) {
                setBackgroundResource(R.drawable.bg_v3_pill_secondary)
                gravity = android.view.Gravity.CENTER
                minimumHeight = dp(48)
                isFocusable = true
                setOnClickListener { click() }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    private fun LinearLayout.pages(page: Int, size: Int, go: (Int) -> Unit) {
        if (page > 0) row(text(R.string.artist_prev)) { go(page - 1) }
        if ((page + 1) * PAGE < size) row(text(R.string.artist_next)) { go(page + 1) }
    }

    private fun cleanupPage(cleaner: EmptyDirectoryCleanup, plan: EmptyDirectoryPlan.Preview,
                            skipped: List<String>? = null, page: Int = 0) {
        val count = plan.candidates.size
        val paths = if (skipped == null) count else skipped.size
        val total = paths + plan.unavailable.size
        panel(title, {
            row(cleaner.root)
            row(text(if (cleaner.nativeRestricted) R.string.cleanup_restricted else R.string.cleanup_checked))
            row(text(R.string.empty_dir_info))
            if (skipped == null) row(text(R.string.empty_dir_counts, count, plan.kept, plan.unavailable.size))
            else row(text(R.string.empty_dir_done, count - skipped.size, total))
            for (i in page * PAGE until minOf(total, (page + 1) * PAGE)) {
                val id = if (i >= paths) plan.unavailable[i - paths] else skipped?.get(i) ?: plan.candidates[i].id
                row((if (skipped != null || i >= paths) "⚠ " else "• ") + id)
            }
            pages(page, total) { cleanupPage(cleaner, plan, skipped, it) }
        }, action = if (count > 0 && skipped == null) R.string.empty_dir_confirm else null) {
            work { cleanupPage(cleaner, plan, cleaner.clean(plan)) }
        }
    }

    private fun restorePage(org: ArtistOrganizer, result: ArtistOrganizer.Restore, scope: String,
                            includeUnverified: Boolean = false,
                            plan: ArtistOrganizer.Plan = result.select(scope, includeUnverified), page: Int = 0) {
        val mode = text(if (includeUnverified) R.string.restore_physical_mode else R.string.restore_all)
        val label = if (scope.isEmpty()) mode else "$scope\n$mode"
        panel(title, {
            row(text(R.string.restore_target, org.rootId, org.targetId)) { chooseTrees() }
            row(text(R.string.restore_scope, label)) {
                scopePage(org, result, includeUnverified = true, page = 0)
            }
            row(text(R.string.restore_counts, plan.moves.size, plan.already, plan.conflicts,
                plan.unsupported, result.total - plan.moves.size - plan.already - plan.conflicts -
                    plan.unsupported - plan.recordConflicts))
            if (plan.recordConflicts > 0) row(text(R.string.restore_record_conflict, plan.recordConflicts))
            if (includeUnverified) row(text(R.string.restore_physical_warning, plan.unverified))
            else if (result.candidates.any { !it.verified }) row(text(R.string.restore_physical_hint))
            row(text(R.string.restore_note))
            for (entry in plan.moves.drop(page * PAGE).take(PAGE)) {
                row(Docs.getDocumentId(entry.file.docUri) +
                    "\n→ " + ArchiveRestore.prefix(org.targetId) + entry.file.displayName)
            }
            pages(page, plan.moves.size) { restorePage(org, result, scope, includeUnverified, plan, it) }
        }, action = if (plan.moves.isEmpty()) null else R.string.artist_move) {
            // Physical mode already required the user to select it explicitly; show a separate
            // confirmation before moving files whose archive history could not be verified.
            if (includeUnverified) panel(title, {
                row(text(R.string.restore_target, org.rootId, org.targetId)) { chooseTrees() }
                row(text(R.string.restore_scope, label))
                row(text(R.string.restore_physical_confirm, plan.moves.size, plan.unverified))
                row(text(R.string.restore_note))
            }, cancel = { restorePage(org, result, scope, includeUnverified, plan, page) },
                action = R.string.artist_move) {
                applyRestore(org, plan)
            } else applyRestore(org, plan)
        }
    }

    private fun applyRestore(org: ArtistOrganizer, plan: ArtistOrganizer.Plan) {
        val app = host.requireContext().applicationContext
        work { status ->
            val n = org.apply(plan) { moved, total -> status(app.getString(R.string.artist_moving, moved, total)) }
            message(text(R.string.artist_done, n, plan.moves.size - n))
        }
    }

    private fun scopePage(org: ArtistOrganizer, result: ArtistOrganizer.Restore,
                          includeUnverified: Boolean, page: Int) {
        val paths = result.scopes(includeUnverified)
        panel(title, {
            row(text(R.string.restore_all)) { restorePage(org, result, "") }
            row(text(R.string.restore_physical_all)) { restorePage(org, result, "", true) }
            row(text(if (includeUnverified) R.string.restore_choose_verified_folders else
                R.string.restore_choose_physical_folders)) {
                scopePage(org, result, !includeUnverified, 0)
            }
            row(text(if (includeUnverified) R.string.restore_physical_folder_hint else
                R.string.restore_verified_folder_hint))
            paths.drop(page * PAGE).take(PAGE).forEach { path ->
                row(path) { restorePage(org, result, path, includeUnverified) }
            }
            pages(page, paths.size) { scopePage(org, result, includeUnverified, it) }
        })
    }

    private fun editFormat(org: ArtistOrganizer, plan: ArtistOrganizer.Plan) {
        panel(R.string.artist_format, {
            row(text(R.string.artist_format_help))
            val input = EditText(context).apply {
                setSingleLine()
                hint = ArtistFolders.DEFAULT
                setText(org.format)
            }
            addView(input)
            val sample = TextView(context)
            addView(sample)
            fun refresh(): Boolean {
                val pattern = input.text.toString()
                val valid = ArtistFolders.render(pattern, Long.MAX_VALUE, "Artist") != null
                sample.text = if (valid) ArtistFolders.render(pattern, 12345, "Artist") + "/123_p0.jpg"
                    else text(R.string.artist_format_error)
                return valid
            }
            input.doAfterTextChanged { refresh() }
            refresh()
            row(text(R.string.artist_format_reset)) { input.setText(ArtistFolders.DEFAULT) }
            row(text(R.string.artist_format_apply)) {
                if (refresh()) {
                    val pattern = input.text.toString()
                    val app = context.applicationContext
                    work { status ->
                        val next = org.plan({ n -> status(app.getString(R.string.artist_progress, n)) },
                            newFormat = pattern)
                        preview(org, next)
                    }
                } else input.error = text(R.string.artist_format_error)
            }
        }, cancel = { preview(org, plan) })
    }

    private fun preview(org: ArtistOrganizer, plan: ArtistOrganizer.Plan, page: Int = 0) {
        if (plan.total >= DownloadTreeScanner.MAX_FILES) return message(text(R.string.artist_limit))
        panel(R.string.artist_sort, {
            row(text(R.string.artist_format) + "\n" + org.format) { editFormat(org, plan) }
            row(text(R.string.artist_summary, plan.total, plan.moves.size, plan.already, plan.conflicts))
            if (plan.groups.isNotEmpty()) row(text(R.string.artist_rules)) { groups(org, plan) }
            row(text(R.string.artist_note))
            plan.moves.subList(page * PAGE, minOf((page + 1) * PAGE, plan.moves.size)).forEach { move ->
                val reason = when (move.proof) {
                    ArtistResolver.Proof.RECORD -> R.string.artist_record
                    ArtistResolver.Proof.PAIR -> R.string.artist_pair
                    ArtistResolver.Proof.LEARNED -> R.string.artist_learned
                    ArtistResolver.Proof.CALIBRATED -> R.string.artist_rule
                    else -> R.string.artist_auto
                }
                row(text(R.string.artist_entry, move.file.displayName, move.folder, text(reason)))
            }
            pages(page, plan.moves.size) { preview(org, plan, it) }
        }, action = if (plan.moves.isNotEmpty()) R.string.artist_move else null) {
            val app = host.requireContext().applicationContext
            work { status ->
                val n = org.apply(plan) { moved, total -> status(app.getString(R.string.artist_moving, moved, total)) }
                message(text(R.string.artist_done, n, plan.moves.size - n))
            }
        }
    }

    private fun groups(org: ArtistOrganizer, plan: ArtistOrganizer.Plan, page: Int = 0) {
        panel(R.string.artist_rules, {
            plan.groups.subList(page * PAGE, minOf((page + 1) * PAGE, plan.groups.size)).forEach { group ->
                val mode = when (group.rule) {
                    null -> R.string.artist_auto
                    0 -> R.string.artist_skip
                    else -> R.string.artist_rule
                }
                row(text(R.string.artist_rule_summary, group.examples.first(), group.count, group.matched, text(mode))) {
                    calibrate(org, plan, group)
                }
            }
            pages(page, plan.groups.size) { groups(org, plan, it) }
        }, action = R.string.artist_return) { preview(org, plan) }
    }

    private fun calibrate(org: ArtistOrganizer, plan: ArtistOrganizer.Plan, group: ArtistOrganizer.Group) {
        val app = host.requireContext().applicationContext
        fun select(rule: Int?, confirmed: Long? = null) = work { status ->
            val next = org.plan({ n -> status(app.getString(R.string.artist_progress, n)) }, ArtistOrganizer.Calibration(group.shape, rule, confirmed))
            preview(org, next)
        }
        panel(R.string.artist_rules, {
            row(text(R.string.artist_guide))
            row(group.examples.joinToString("\n"))
            ArtistResolver.fields(group.examples.first()).values.forEachIndexed { i, number ->
                row(text(R.string.artist_pid, i + 1, number)) { select(i + 1) }
                row(text(R.string.artist_uid, i + 1, number)) {
                    panel(R.string.artist_rules, {
                        row(text(R.string.artist_uid_info, number))
                        row(text(R.string.artist_uid_known)) { select(-i - 1) }
                        row(text(R.string.artist_uid_confirm, number)) { select(-i - 1, number) }
                    }, action = R.string.artist_return) { preview(org, plan) }
                }
            }
            row(text(R.string.artist_skip)) { select(0) }
            row(text(R.string.artist_auto)) { select(null) }
        }, action = R.string.artist_return) { preview(org, plan) }
    }

    private companion object { const val PAGE = 8 }
}
