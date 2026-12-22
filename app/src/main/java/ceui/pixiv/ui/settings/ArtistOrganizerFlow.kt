package ceui.pixiv.ui.settings

import android.content.Context
import android.content.Intent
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

internal class ArtistOrganizerFlow(private val host: Fragment, private val restore: Boolean = false) {
    private var active: WitDialog? = null
    private var job: Job? = null
    private val picker = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        if (uri.authority != "com.android.externalstorage.documents") {
            message(text(R.string.artist_local))
            return@registerForActivityResult
        }
        val app = host.requireContext().applicationContext
        val organizer = ArtistOrganizer(app, uri)
        work { status ->
            withContext(Dispatchers.IO) {
                app.contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            if (restore) {
                val result = organizer.restorePreview { n -> status(app.getString(R.string.artist_progress, n)) }
                if (result.total >= DownloadTreeScanner.MAX_FILES) message(text(R.string.artist_limit))
                else restorePage(organizer, result, "")
                return@work
            }
            val plan = organizer.plan({ n -> status(app.getString(R.string.artist_progress, n)) })
            preview(organizer, plan)
        }
    }

    private val title get() = if (restore) R.string.restore_title else R.string.artist_sort

    fun start() = picker.launch(null)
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
            } catch (_: Exception) {
                message(text(R.string.artist_failed))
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

    private fun restorePage(org: ArtistOrganizer, result: ArtistOrganizer.Restore, scope: String,
                            plan: ArtistOrganizer.Plan = result.select(scope), page: Int = 0) {
        panel(title, {
            row(text(R.string.restore_target, org.rootId))
            row(text(R.string.restore_scope, scope.ifEmpty { text(R.string.restore_all) })) {
                val paths = sortedSetOf<String>()
                for ((parent, _) in result.candidates) {
                    var path = parent
                    while (path.isNotEmpty() && paths.add(path)) path = path.substringBeforeLast('/', "")
                }
                scopePage(org, result, paths.toList(), 0)
            }
            row(text(R.string.restore_counts, plan.moves.size, plan.already, plan.conflicts,
                result.unsupported, result.total - plan.moves.size - plan.already - plan.conflicts - result.unsupported))
            row(text(R.string.restore_note))
            for (entry in plan.moves.drop(page * PAGE).take(PAGE)) {
                row(android.provider.DocumentsContract.getDocumentId(entry.file.docUri) +
                    "\n→ " + ceui.pixiv.download.maintenance.ArchiveRestore.prefix(org.rootId) + entry.file.displayName)
            }
            pages(page, plan.moves.size) { restorePage(org, result, scope, plan, it) }
        }, action = if (plan.moves.isEmpty()) null else R.string.artist_move) {
            val app = host.requireContext().applicationContext
            work { status ->
                val n = org.apply(plan) { moved, total -> status(app.getString(R.string.artist_moving, moved, total)) }
                message(text(R.string.artist_done, n, plan.moves.size - n))
            }
        }
    }

    private fun scopePage(org: ArtistOrganizer, result: ArtistOrganizer.Restore, paths: List<String>, page: Int) {
        panel(title, {
            row(text(R.string.restore_all)) { restorePage(org, result, "") }
            paths.drop(page * PAGE).take(PAGE).forEach { path ->
                row(path) { restorePage(org, result, path) }
            }
            pages(page, paths.size) { scopePage(org, result, paths, it) }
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
