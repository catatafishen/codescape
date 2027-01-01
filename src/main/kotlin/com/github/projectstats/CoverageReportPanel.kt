package com.github.projectstats

import com.github.projectstats.coverage.CoverageLoader
import com.github.projectstats.coverage.CoverageReportSettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.util.Disposer
import com.intellij.ui.CheckBoxList
import com.intellij.ui.ToolbarDecorator
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.io.File
import javax.swing.JPanel

/**
 * Standard IDE list-with-toolbar for choosing which coverage reports feed the stats.
 * Auto-discovered reports can be toggled; manually added ones can also be removed.
 */
class CoverageReportPanel(
    private val project: Project,
    parentDisposable: Disposable,
    private val onChanged: () -> Unit,
) : JPanel(BorderLayout()) {

    private data class Item(val path: String, val auto: Boolean)

    private val settings = CoverageReportSettings.getInstance(project)
    private val list = CheckBoxList<Item>()

    /** Auto-discovered report paths; null until the background discovery has finished. */
    private var autoDetectedReports: List<String>? = null

    init {
        preferredSize = JBUI.size(540, 280)
        list.setCheckBoxListListener { index, value ->
            val item = list.getItemAt(index) ?: return@setCheckBoxListListener
            toggle(item, value)
        }
        val decorated = ToolbarDecorator.createDecorator(list)
            .setAddAction { addReportFile() }
            .setAddActionName(CodeScapeBundle.message("coverage.add"))
            .setRemoveAction { removeSelected() }
            .setRemoveActionUpdater { selectedItem()?.auto == false }
            .disableUpDownActions()
            .createPanel()
        add(decorated, BorderLayout.CENTER)

        refreshReportList()
        discoverReportsInBackground(parentDisposable)
    }

    /**
     * Auto-discovery walks the whole project tree, so it runs once on a pooled thread instead of
     * on the EDT every time the list is rebuilt. Manual reports show straight away and the
     * auto-detected ones fill in when the walk finishes. Closing the dialog cancels the walk.
     */
    private fun discoverReportsInBackground(parentDisposable: Disposable) {
        val projectBase = project.guessProjectDir() ?: return
        val indicator = EmptyProgressIndicator()
        Disposer.register(parentDisposable) { indicator.cancel() }
        ApplicationManager.getApplication().executeOnPooledThread {
            val found = try {
                CoverageLoader.discoverReports(projectBase, indicator).autoDetected
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            // The panel lives in a modal dialog, so the update must be allowed in any modality.
            ApplicationManager.getApplication().invokeLater({
                autoDetectedReports = found
                refreshReportList()
            }, ModalityState.any(), { indicator.isCanceled })
        }
    }

    private fun refreshReportList() {
        val manualPaths = settings.manualReports.mapTo(HashSet()) { it.path }
        val auto = autoDetectedReports.orEmpty().filter { it !in manualPaths }.map { Item(it, true) }
        val manual = settings.manualReports.map { Item(it.path, false) }
        val items = auto + manual

        list.emptyText.text = CodeScapeBundle.message(
            if (autoDetectedReports == null) "coverage.searching" else "coverage.none",
        )
        list.setItems(items) { label(it) }
        for (item in items) {
            val enabled = if (item.auto) item.path !in settings.excludedPaths
            else settings.manualReports.firstOrNull { it.path == item.path }?.enabled == true
            list.setItemSelected(item, enabled)
        }
    }

    private fun label(item: Item): String {
        val f = File(item.path)
        val dir = f.parent?.let { " — $it" }.orEmpty()
        val origin = if (item.auto) "" else "  (${CodeScapeBundle.message("coverage.list.manual").lowercase()})"
        return f.name + dir + origin
    }

    private fun selectedItem(): Item? = list.selectedIndex.takeIf { it >= 0 }?.let { list.getItemAt(it) }

    private fun toggle(item: Item, enabled: Boolean) {
        if (item.auto) {
            if (enabled) settings.excludedPaths.remove(item.path) else settings.excludedPaths.add(item.path)
        } else {
            settings.manualReports.firstOrNull { it.path == item.path }?.enabled = enabled
        }
        onChanged()
    }

    private fun removeSelected() {
        val item = selectedItem() ?: return
        if (item.auto) return
        settings.manualReports.removeAll { it.path == item.path }
        refreshReportList()
        onChanged()
    }

    private fun addReportFile() {
        val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
            .withFileFilter { it.name.endsWith(".xml") || it.name.endsWith(".info") }
            .withTitle(CodeScapeBundle.message("coverage.add.title"))
            .withDescription(CodeScapeBundle.message("coverage.add.desc"))

        val projectBase = project.guessProjectDir() ?: return
        val selected = FileChooser.chooseFile(descriptor, project, projectBase) ?: return

        val projectPath = projectBase.path
        val selectedPath = selected.path
        // Store project-relative paths where possible.
        val reportPath = if (selectedPath.startsWith(projectPath)) {
            selectedPath.substring(projectPath.length).removePrefix("/")
        } else {
            selectedPath
        }

        if (settings.manualReports.none { it.path == reportPath }) {
            settings.manualReports.add(CoverageReportSettings.ReportEntry(reportPath, true))
        }
        refreshReportList()
        onChanged()
    }
}
