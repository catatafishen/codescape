package com.github.projectstats

import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.ProjectView
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.actionSystem.impl.ActionButtonWithText
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.*
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.components.breadcrumbs.Breadcrumbs
import com.intellij.ui.components.breadcrumbs.Crumb
import com.intellij.util.ui.ColorIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.HierarchyEvent
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/**
 * The CodeScape tool window content.
 *
 * Layout (top → bottom): one action toolbar (views, group-by / metric / filter dropdowns, columns,
 * coverage, refresh) → breadcrumbs + name filter → the active view (Overview: treemap + tree-table,
 * or History: size-over-time chart).
 */
class ProjectStatsPanel(private val project: Project, parentDisposable: Disposable) : JPanel(BorderLayout()) {

    private enum class View { OVERVIEW, HISTORY }

    // ---- user-facing state (persisted per project) ----
    private var view = View.OVERVIEW
    private var groupBy: GroupBy = GroupBy.DIRECTORY
    private var metric: Metric = Metric.LOC
    private var includeTests = true
    private var includeGenerated = false
    private var includeResources = true
    private var includeOther = true
    private var includeIgnored = true
    private var extras: Set<ExtraColumn> = ExtraColumn.DEFAULT
    private var query = ""
    private var xScale: HistoryXScale = HistoryXScale.INDEX

    // ---- widgets ----
    private val treemap = TreemapPanel()
    private val stackedBar = StackedBarPanel()
    private val statsTable = StatsTreeTable()
    private val historyChart = HistoryChartPanel()

    /** Status strip under the treemap: the datapoint under the mouse in the treemap or the share bar. */
    private val hoverStatus = JBLabel(" ").apply { iconTextGap = JBUI.scale(6) }
    private val hoverHint = JBLabel(" ").apply { foreground = UIUtil.getContextHelpForeground() }
    private val searchField = SearchTextField(false)
    private val searchDebounce = Timer(180) { applySearch() }.apply { isRepeats = false }

    private val emptyPanel = JBPanelWithEmptyText()
    private val loadingPanel = JBPanelWithEmptyText()
    private val errorPanel = JBPanelWithEmptyText()
    private val overviewHost = JPanel(CardLayout())
    private val mainViewHost = JPanel(CardLayout())

    private val crumbTargets = IdentityHashMap<Crumb, Int>()
    private val breadcrumbs = Breadcrumbs().apply {
        isOpaque = false
        onSelect { crumb, _ ->
            val target = crumbTargets[crumb] ?: return@onSelect
            if (view == View.HISTORY) historyChart.popToDepth(target) else treemap.popToDepth(target)
        }
    }
    private val breadcrumbRow = JPanel(BorderLayout()).apply {
        isOpaque = false
        isVisible = false
        add(breadcrumbs, BorderLayout.CENTER)
    }
    private val secondRow = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(2, 8, 4, 8)
        add(breadcrumbRow, BorderLayout.CENTER)
        add(searchField, BorderLayout.EAST)
    }

    private lateinit var leftToolbar: ActionToolbar
    private lateinit var rightToolbar: ActionToolbar

    // ---- scan state ----
    /** Ends when the tool window goes away: the project closes, or the plugin is updated or disabled. */
    private val scans = ScanLifetime()
    private var scanResult: ScanResult? = null
    private var scanError: String? = null
    private var rootGroups: List<StatGroup> = emptyList()
    private var currentColorFn: (StatGroup) -> Color = { Palette.MUTED }
    var isScanning: Boolean = false
        private set
    private var rescanRequested = false
    private var lastScanResult: ScanResult? = null
    private var lastGroupBy: GroupBy? = null
    private var lastMetric: Metric? = null

    // ---- history state ----
    private var historyData: HistoryData = HistoryData(emptyList())
    private val historyStopRequested = AtomicBoolean(false)

    /** Newest history batch produced by the background scan that the EDT hasn't applied yet. */
    private val pendingHistory = AtomicReference<HistoryChartPanel.PreparedHistory?>(null)
    private var historyScanning = false

    /** True when the chart may be missing commits: never scanned, or HEAD moved since the last scan started. */
    private var historyStale = true

    /** Last HEAD revision reported per git root, to tell new commits from other repository changes. */
    private val historyHeads = HashMap<String, String?>()
    private val historyStatusLabel = JBLabel(" ").apply { foreground = UIUtil.getContextHelpForeground() }
    private val historyRangeLabel = JBLabel(" ").apply { foreground = UIUtil.getContextHelpForeground() }

    private companion object {
        const val CARD_EMPTY = "empty"
        const val CARD_LOADING = "loading"
        const val CARD_ERROR = "error"
        const val CARD_DATA = "data"
        const val CARD_MAIN_OVERVIEW = "overview"
        const val CARD_MAIN_HISTORY = "history"
        const val PREF = "codescape."
    }

    init {
        loadPreferences()
        buildStatePanels()

        // Overview = treemap (with thin share bar) | tree-table.
        val treemapSide = JPanel(BorderLayout()).apply {
            add(stackedBar.also { it.border = JBUI.Borders.empty(6, 8, 6, 8) }, BorderLayout.NORTH)
            add(treemap, BorderLayout.CENTER)
            add(JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
                border = JBUI.Borders.empty(4, 8)
                add(hoverStatus, BorderLayout.CENTER)
                add(hoverHint, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        showHover(null)
        val split = OnePixelSplitter(false, 0.58f).apply {
            firstComponent = treemapSide
            secondComponent = statsTable
        }
        overviewHost.add(emptyPanel, CARD_EMPTY)
        overviewHost.add(loadingPanel, CARD_LOADING)
        overviewHost.add(errorPanel, CARD_ERROR)
        overviewHost.add(split, CARD_DATA)

        val historyHeader = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 8)
            add(historyStatusLabel, BorderLayout.WEST)
            add(historyRangeLabel, BorderLayout.EAST)
        }
        val historyPanel = JPanel(BorderLayout()).apply {
            add(historyHeader, BorderLayout.NORTH)
            add(historyChart, BorderLayout.CENTER)
        }
        mainViewHost.add(overviewHost, CARD_MAIN_OVERVIEW)
        mainViewHost.add(historyPanel, CARD_MAIN_HISTORY)

        buildToolbars()
        val topRow = JPanel(BorderLayout()).apply {
            add(leftToolbar.component, BorderLayout.CENTER)
            add(rightToolbar.component, BorderLayout.EAST)
        }
        val north = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLineBottom(JBColor.border())
            add(topRow, BorderLayout.NORTH)
            add(secondRow, BorderLayout.SOUTH)
        }
        add(north, BorderLayout.NORTH)
        add(mainViewHost, BorderLayout.CENTER)

        configureSearchField()
        wireInteractions()
        watchForNewCommits(parentDisposable)
        Disposer.register(parentDisposable) {
            searchDebounce.stop()
            scans.end()
        }
        showOverviewCard(CARD_EMPTY)
        refreshViews()
    }

    // ================================================================== construction

    private fun buildStatePanels() {
        emptyPanel.emptyText.apply {
            text = CodeScapeBundle.message("empty.title")
            appendLine(CodeScapeBundle.message("empty.subtitle"), SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
            appendLine(
                CodeScapeBundle.message("empty.action"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES,
            ) { runScan() }
        }
        loadingPanel.emptyText.apply {
            text = ""
            appendLine(
                AnimatedIcon.Default.INSTANCE,
                CodeScapeBundle.message("scan.running"),
                SimpleTextAttributes.GRAYED_ATTRIBUTES,
                null
            )
        }
    }

    private fun showError(message: String) {
        errorPanel.emptyText.apply {
            clear()
            appendLine(
                AllIcons.General.Error,
                CodeScapeBundle.message("scan.failed", message),
                SimpleTextAttributes.REGULAR_ATTRIBUTES,
                null
            )
            appendLine(CodeScapeBundle.message("scan.retry"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { runScan() }
        }
        showOverviewCard(CARD_ERROR)
    }

    private fun configureSearchField() {
        searchField.textEditor.emptyText.text = CodeScapeBundle.message("toolbar.search.empty")
        searchField.preferredSize = Dimension(JBUI.scale(200), searchField.preferredSize.height)
        searchField.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                searchDebounce.restart()
            }
        })
    }

    private fun applySearch() {
        val q = searchField.text.trim()
        if (q == query) return
        query = q
        treemap.setHighlightQuery(q)
        if (scanResult != null) pushTable()
    }

    /** Shows [hover] in the status strip under the treemap (null = nothing hovered). */
    private fun showHover(hover: ChartHover?) {
        if (hover == null) {
            hoverStatus.icon = null
            hoverStatus.foreground = UIUtil.getContextHelpForeground()
            hoverStatus.text = CodeScapeBundle.message("overview.hover.idle")
            hoverHint.text = " "
            return
        }
        val g = hover.group
        val parts = ArrayList<String>()
        parts += g.key
        parts += format(hover.metric, g.value(hover.metric))
        parts += String.format(Locale.US, "%.1f%%", hover.share * 100)
        if (hover.metric != Metric.FILE_COUNT) {
            parts += CodeScapeBundle.message("overview.hover.files", "%,d".format(g.fileCount))
        }
        g.coverageFraction()?.let {
            parts += CodeScapeBundle.message("overview.hover.coverage", String.format(Locale.US, "%.0f", it * 100))
        }
        hoverStatus.icon = ColorIcon(10, 10, hover.color, true)
        hoverStatus.foreground = UIUtil.getLabelForeground()
        hoverStatus.text = parts.joinToString("  ·  ")
        hoverHint.text = hover.hint ?: " "
    }

    private fun wireInteractions() {
        treemap.setOnHover { showHover(it) }
        stackedBar.setOnHover { showHover(it) }
        treemap.setOnDrillChanged { applyDrill(it) }
        treemap.setOnSelect { g -> statsTable.selectPath(treemap.drillPathKeys().flatten() + g.key) }
        treemap.setOnContextMenu { g, e ->
            showContextMenu(treemap.drillPathKeys().flatten() + g.key, treemap, e.x, e.y)
        }
        statsTable.setOnSelect { path ->
            val parent = treemap.drillPathKeys().flatten()
            treemap.setSelectedKey(if (path != null && path.dropLast(1) == parent) path.last() else null)
        }
        statsTable.setOnActivate { path -> if (findGroup(path)?.children?.isNotEmpty() == true) drillTreemapTo(path) }
        statsTable.setOnContextMenu { path, comp, x, y -> showContextMenu(path, comp, x, y) }
        historyChart.setOnDrillChanged {
            updateBreadcrumbs()
            selectInProjectView(historyChart.drillPathKeys().flatten())
        }
        historyChart.setOnOpenCommit { commit -> GitCommitNavigator.openCommit(project, commit.repoRoot, commit.sha) }
        historyChart.setXScale(xScale)
    }

    // ================================================================== toolbar

    private fun buildToolbars() {
        val left = DefaultActionGroup().apply {
            add(ViewToggle(View.OVERVIEW, CodeScapeBundle.message("view.overview")))
            add(ViewToggle(View.HISTORY, CodeScapeBundle.message("view.history")))
            add(Separator.create())
            add(GroupByAction())
            add(MetricAction())
            add(FilterAction())
            add(XScaleToggle())
            add(StopHistoryAction())
        }
        val right = DefaultActionGroup().apply {
            add(ColumnsGroup())
            add(CoverageAction())
            add(RefreshAction())
        }
        val manager = ActionManager.getInstance()
        leftToolbar = manager.createActionToolbar("CodeScape.Left", left, true).apply {
            targetComponent = this@ProjectStatsPanel
        }
        rightToolbar = manager.createActionToolbar("CodeScape.Right", right, true).apply {
            targetComponent = this@ProjectStatsPanel
        }
        leftToolbar.component.border = JBUI.Borders.empty()
        rightToolbar.component.border = JBUI.Borders.empty()
    }

    private fun updateToolbars() {
        leftToolbar.updateActionsAsync()
        rightToolbar.updateActionsAsync()
    }

    private fun radio(text: String, selected: () -> Boolean, set: () -> Unit): AnAction =
        object : ToggleAction(text), DumbAware {
            override fun isSelected(e: AnActionEvent) = selected()
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (state) set()
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }

    private inner class ViewToggle(private val target: View, text: String) : ToggleAction(text), DumbAware,
        CustomComponentAction {
        // Render as a text button (selected = highlighted) instead of an icon button.
        override fun createCustomComponent(presentation: Presentation, place: String): JComponent =
            ActionButtonWithText(this, presentation, place, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE)

        override fun isSelected(e: AnActionEvent) = view == target
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            if (state && view != target) {
                view = target
                refreshViews()
                updateToolbars()
            }
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private abstract inner class Dropdown : ComboBoxAction(), DumbAware {
        init {
            isSmallVariant = true
        }

        abstract fun label(): String
        open fun visible(): Boolean = view == View.OVERVIEW
        override fun update(e: AnActionEvent) {
            e.presentation.text = label()
            e.presentation.isVisible = visible()
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private inner class GroupByAction : Dropdown() {
        override fun label() = "${CodeScapeBundle.message("toolbar.group.by")}: ${groupBy.display}"
        override fun createPopupActionGroup(button: JComponent, dataContext: DataContext): DefaultActionGroup =
            DefaultActionGroup(
                GroupBy.entries.filter { it != GroupBy.HISTORY }.map { g ->
                    radio(g.display, { groupBy == g }) { groupBy = g; onControlsChanged() }
                },
            )
    }

    private inner class MetricAction : Dropdown() {
        override fun label() = "${CodeScapeBundle.message("toolbar.metric")}: ${metric.display}"
        override fun createPopupActionGroup(button: JComponent, dataContext: DataContext): DefaultActionGroup =
            DefaultActionGroup(
                availableMetrics().map { m -> radio(m.display, { metric == m }) { metric = m; onControlsChanged() } },
            )
    }

    private inner class FilterAction : Dropdown() {
        override fun label(): String {
            val n = activeFilterCount()
            return if (n == 0) CodeScapeBundle.message("toolbar.filter") else CodeScapeBundle.message(
                "toolbar.filter.active",
                n
            )
        }

        override fun createPopupActionGroup(button: JComponent, dataContext: DataContext): DefaultActionGroup =
            DefaultActionGroup(
                check(CodeScapeBundle.message("filter.tests"), { includeTests }) { includeTests = it },
                check(CodeScapeBundle.message("filter.generated"), { includeGenerated }) { includeGenerated = it },
                check(CodeScapeBundle.message("filter.resources"), { includeResources }) { includeResources = it },
                check(CodeScapeBundle.message("filter.other"), { includeOther }) { includeOther = it },
                Separator.getInstance(),
                check(CodeScapeBundle.message("filter.ignored"), { includeIgnored }) { includeIgnored = it },
            )

        private fun check(text: String, get: () -> Boolean, set: (Boolean) -> Unit): AnAction =
            object : ToggleAction(text), DumbAware {
                override fun isSelected(e: AnActionEvent) = get()
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    set(state); onControlsChanged()
                }

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }
    }

    private inner class XScaleToggle : ToggleAction(
        CodeScapeBundle.message("history.xscale.time"), null, AllIcons.Actions.ShowAsTree,
    ), DumbAware {
        override fun isSelected(e: AnActionEvent) = xScale == HistoryXScale.TIME
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            xScale = if (state) HistoryXScale.TIME else HistoryXScale.INDEX
            historyChart.setXScale(xScale)
            savePreferences()
        }

        override fun update(e: AnActionEvent) {
            super.update(e)
            e.presentation.isVisible = view == View.HISTORY
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private inner class StopHistoryAction : DumbAwareAction(
        CodeScapeBundle.message("history.stop"), null, AllIcons.Actions.Suspend,
    ) {
        override fun actionPerformed(e: AnActionEvent) = historyStopRequested.set(true)
        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = view == View.HISTORY && historyScanning
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private inner class ColumnsGroup : DefaultActionGroup(
        CodeScapeBundle.message("toolbar.columns"), true,
    ), DumbAware {
        init {
            templatePresentation.icon = AllIcons.Actions.Show
            for (extra in ExtraColumn.entries) {
                add(object : ToggleAction(CodeScapeBundle.message(extra.titleKey)), DumbAware {
                    override fun isSelected(e: AnActionEvent) = extra in extras
                    override fun setSelected(e: AnActionEvent, state: Boolean) {
                        extras = if (state) extras + extra else extras - extra
                        savePreferences()
                        if (scanResult != null) pushTable()
                    }

                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                })
            }
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = view == View.OVERVIEW
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private inner class CoverageAction : DumbAwareAction(
        CodeScapeBundle.message("toolbar.coverage"), null, AllIcons.General.Settings,
    ) {
        override fun actionPerformed(e: AnActionEvent) = showCoverageReportsDialog()
        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = view == View.OVERVIEW
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private inner class RefreshAction : DumbAwareAction(
        CodeScapeBundle.message("toolbar.refresh"), null, AllIcons.Actions.Refresh,
    ) {
        override fun actionPerformed(e: AnActionEvent) = if (view == View.HISTORY) runHistoryScan() else runScan()
        override fun update(e: AnActionEvent) {
            val busy = if (view == View.HISTORY) historyScanning else isScanning
            e.presentation.icon = if (busy) AnimatedIcon.Default.INSTANCE else AllIcons.Actions.Refresh
            e.presentation.isEnabled = !busy
            e.presentation.text =
                if (busy) CodeScapeBundle.message("toolbar.refresh.scanning") else CodeScapeBundle.message("toolbar.refresh")
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private fun activeFilterCount(): Int =
        listOf(!includeTests, includeGenerated, !includeResources, !includeOther, !includeIgnored).count { it }

    private fun availableMetrics(): List<Metric> {
        val hasCoverage = scanResult?.coverageSource != null
        return Metric.entries.filter { hasCoverage || (it != Metric.COVERED_LOC && it != Metric.UNCOVERED_LOC) }
    }

    private fun onControlsChanged() {
        savePreferences()
        refreshViews()
        updateToolbars()
    }

    // ================================================================== preferences

    private fun loadPreferences() {
        val p = PropertiesComponent.getInstance(project)
        groupBy = p.getValue(PREF + "groupBy")?.let { v -> GroupBy.entries.firstOrNull { it.name == v } }
            ?.takeIf { it != GroupBy.HISTORY } ?: GroupBy.DIRECTORY
        metric = p.getValue(PREF + "metric")?.let { v -> Metric.entries.firstOrNull { it.name == v } } ?: Metric.LOC
        includeTests = p.getBoolean(PREF + "tests", true)
        includeGenerated = p.getBoolean(PREF + "generated", false)
        includeResources = p.getBoolean(PREF + "resources", true)
        includeOther = p.getBoolean(PREF + "other", true)
        includeIgnored = p.getBoolean(PREF + "ignored", true)
        p.getValue(PREF + "columns")?.let { saved ->
            extras = saved.split(',').mapNotNull { id -> ExtraColumn.entries.firstOrNull { it.id == id } }.toSet()
        }
        xScale = p.getValue(PREF + "xscale")?.let { v -> HistoryXScale.entries.firstOrNull { it.name == v } }
            ?: HistoryXScale.INDEX
    }

    private fun savePreferences() {
        val p = PropertiesComponent.getInstance(project)
        p.setValue(PREF + "groupBy", groupBy.name)
        p.setValue(PREF + "metric", metric.name)
        p.setValue(PREF + "tests", includeTests, true)
        p.setValue(PREF + "generated", includeGenerated, false)
        p.setValue(PREF + "resources", includeResources, true)
        p.setValue(PREF + "other", includeOther, true)
        p.setValue(PREF + "ignored", includeIgnored, true)
        p.setValue(PREF + "columns", extras.joinToString(",") { it.id })
        p.setValue(PREF + "xscale", xScale.name)
    }

    // ================================================================== scanning

    fun runScan() {
        if (scans.isOver) return
        // Never run two scans at once (each one spawns git and parses every file). A request that
        // arrives mid-scan — e.g. toggling a coverage report — is remembered and replayed afterwards.
        if (isScanning) {
            rescanRequested = true
            return
        }
        isScanning = true
        scanError = null
        if (scanResult == null) showOverviewCard(CARD_LOADING)
        updateToolbars()
        object : Task.Backgroundable(project, "Computing project statistics", true) {
            private var result: ScanResult? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                indicator.text = "Scanning project files"
                result = scans.run(indicator::cancel) { ProjectScanner.scan(project, indicator) }
            }

            // onSuccess/onFinished run on the EDT and are skipped/handled correctly on project
            // disposal, unlike a bare invokeLater from run().
            override fun onSuccess() {
                if (scans.isOver) return
                scanResult = result ?: return
                refreshViews()
            }

            override fun onThrowable(error: Throwable) {
                super.onThrowable(error) // keep the default logging
                scanError = error.message ?: error.javaClass.simpleName
                if (scanResult == null) showError(scanError!!)
            }

            override fun onCancel() {
                if (scanResult == null) showOverviewCard(CARD_EMPTY)
            }

            override fun onFinished() {
                isScanning = false
                if (scans.isOver) return
                updateToolbars()
                if (rescanRequested) {
                    rescanRequested = false
                    runScan()
                }
            }
        }.queue()
    }

    // ================================================================== rendering

    private fun showCard(panel: JPanel, card: String) = (panel.layout as CardLayout).show(panel, card)
    private fun showOverviewCard(card: String) = showCard(overviewHost, card)

    private fun refreshViews() {
        val isHistory = view == View.HISTORY
        searchField.isVisible = !isHistory
        if (isHistory) {
            showCard(mainViewHost, CARD_MAIN_HISTORY)
            updateBreadcrumbs()
            refreshHistoryIfStale()
            return
        }
        showCard(mainViewHost, CARD_MAIN_OVERVIEW)
        val result = scanResult
        if (result == null) {
            rootGroups = emptyList()
            treemap.setSingleClickDrill(false)
            treemap.setData(emptyList(), Metric.LOC, currentColorFn)
            stackedBar.setData(emptyList(), Metric.LOC, currentColorFn)
            statsTable.update(emptyList(), Metric.LOC, currentColorFn, extras, query)
            statsTable.setTotals("", null)
            if (!isScanning) scanError?.let { showError(it) } ?: showOverviewCard(CARD_EMPTY)
            updateBreadcrumbs()
            lastScanResult = null
            lastGroupBy = null
            lastMetric = null
            return
        }
        if (metric !in availableMetrics()) metric = Metric.LOC

        val groups = StatsAggregator.aggregate(
            result, groupBy, includeTests, includeGenerated, includeResources, includeOther, includeIgnored,
        )
        currentColorFn = if (metric == Metric.COVERED_LOC || metric == Metric.UNCOVERED_LOC) {
            { g -> Palette.coverage(g.coverageFraction()) }
        } else {
            { g -> hashColor(g.key) }
        }
        rootGroups = groups
        val scanChanged = result !== lastScanResult
        val groupByChanged = groupBy != lastGroupBy
        val metricChanged = metric != lastMetric
        val preservePath = !scanChanged && !groupByChanged
        val animate = preservePath && metricChanged
        treemap.setSingleClickDrill(groupBy == GroupBy.DIRECTORY)
        treemap.setData(groups, metric, currentColorFn, preservePath, animate)
        showOverviewCard(CARD_DATA)
        pushTable()
        applyDrill(treemap.currentDrilledGroup(), animate)
        lastScanResult = result
        lastGroupBy = groupBy
        lastMetric = metric
    }

    private fun pushTable() {
        statsTable.update(rootGroups, metric, currentColorFn, extras, query, treemap.drillPathKeys().flatten())
    }

    private fun applyDrill(drilled: StatGroup?, animateBar: Boolean = false) {
        val result = scanResult ?: return
        val shown = drilled?.children ?: rootGroups
        stackedBar.setData(shown, metric, currentColorFn, animateBar)
        statsTable.setTotals(drilled?.key ?: "Total", drilled ?: result.asStatGroup("Total"))
        val flat = treemap.drillPathKeys().flatten()
        statsTable.selectPath(flat.takeIf { it.isNotEmpty() })
        treemap.setSelectedKey(null)
        updateBreadcrumbs()
        selectInProjectView(flat.takeIf { groupBy == GroupBy.DIRECTORY } ?: emptyList())
    }

    private fun findGroup(path: List<String>): StatGroup? {
        var level = rootGroups
        var found: StatGroup? = null
        for (key in path) {
            found = level.firstOrNull { it.key == key } ?: return null
            level = found.children
        }
        return found
    }

    /** Drills the treemap to [path], replaying each step (steps already covered by an auto-collapsed chain are skipped). */
    private fun drillTreemapTo(path: List<String>) {
        treemap.popToDepth(0)
        for ((i, key) in path.withIndex()) {
            val flat = treemap.drillPathKeys().flatten()
            if (flat.size > i && flat[i] == key) continue
            if (!treemap.drillIntoKey(key)) break
        }
    }

    private fun selectInProjectView(segments: List<String>) {
        if (segments.isEmpty()) return
        val base = project.guessProjectDir() ?: return
        var target: VirtualFile? = base
        for (segment in segments) target = target?.findChild(segment)
        val resolved = target?.takeIf { it.isValid } ?: return
        ProjectView.getInstance(project).select(null, resolved, false)
    }

    private fun showContextMenu(path: List<String>, comp: Component, x: Int, y: Int) {
        val group = findGroup(path)
        val isDir = groupBy == GroupBy.DIRECTORY
        val actions = DefaultActionGroup()
        actions.add(object :
            DumbAwareAction(CodeScapeBundle.message("menu.open"), null, AllIcons.General.ProjectStructure) {
            override fun actionPerformed(e: AnActionEvent) = selectInProjectView(path)
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = isDir
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        actions.add(object : DumbAwareAction(CodeScapeBundle.message("menu.copy.path"), null, AllIcons.Actions.Copy) {
            override fun actionPerformed(e: AnActionEvent) {
                CopyPasteManager.getInstance().setContents(StringSelection(path.joinToString("/")))
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        actions.add(Separator.create())
        actions.add(object : DumbAwareAction(CodeScapeBundle.message("menu.drill")) {
            override fun actionPerformed(e: AnActionEvent) = drillTreemapTo(path)
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = group?.children?.isNotEmpty() == true
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        actions.add(object : DumbAwareAction(CodeScapeBundle.message("menu.up")) {
            override fun actionPerformed(e: AnActionEvent) {
                treemap.popDrill()
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = treemap.drillDepth() > 0
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        ActionManager.getInstance().createActionPopupMenu("CodeScape.Context", actions).component.show(comp, x, y)
    }

    private fun updateBreadcrumbs() {
        val isDir = view == View.OVERVIEW && groupBy == GroupBy.DIRECTORY && scanResult != null
        val isHistory = view == View.HISTORY
        breadcrumbRow.isVisible = isDir || isHistory
        secondRow.isVisible = breadcrumbRow.isVisible || searchField.isVisible
        if (!breadcrumbRow.isVisible) return

        crumbTargets.clear()
        val depth = if (isHistory) historyChart.drillDepth() else treemap.drillDepth()
        val crumbs = ArrayList<Crumb>(depth + 1)
        fun crumb(text: String, target: Int) {
            val c = object : Crumb {
                override fun getText() = text
                override fun getIcon() = null
            }
            crumbTargets[c] = target
            crumbs.add(c)
        }
        crumb("<project>", 0)
        for (i in 0 until depth) {
            crumb(if (isHistory) historyChart.drillStepDisplay(i) else treemap.drillStepDisplay(i), i + 1)
        }
        breadcrumbs.setCrumbs(crumbs)
    }

    // ================================================================== history

    private fun setHistoryStatus(text: String, busy: Boolean) {
        historyStatusLabel.text = text
        historyStatusLabel.icon = if (busy) AnimatedIcon.Default.INSTANCE else null
        val commits = historyData.commits
        historyRangeLabel.text = if (commits.isEmpty()) " " else {
            val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")
            fun d(sec: Long) = java.time.Instant.ofEpochSecond(sec).atZone(java.time.ZoneId.systemDefault()).format(fmt)
            CodeScapeBundle.message("history.range", d(commits.first().epochSeconds), d(commits.last().epochSeconds))
        }
    }

    /**
     * Marks the history stale whenever HEAD moves (commit, pull, rebase, checkout — from the IDE or
     * the command line) and rescans right away if the chart is on screen, or once it next is.
     */
    private fun watchForNewCommits(parentDisposable: Disposable) {
        project.messageBus.connect(parentDisposable).subscribe(
            GitRepository.GIT_REPO_CHANGE,
            GitRepositoryChangeListener { repository ->
                val root = repository.root.path
                val head = repository.currentRevision
                ApplicationManager.getApplication().invokeLater({
                    // Other repository changes (e.g. a new branch or remote ref) don't affect the chart.
                    if (historyHeads.put(root, head) != head) {
                        historyStale = true
                        refreshHistoryIfStale()
                    }
                }, { scans.isOver })
            },
        )
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) refreshHistoryIfStale()
        }
    }

    private fun refreshHistoryIfStale() {
        if (historyStale && view == View.HISTORY && isShowing) runHistoryScan()
    }

    private fun runHistoryScan() {
        // If HEAD moves mid-scan, historyStale stays set and finishHistoryScan starts another one.
        if (historyScanning || scans.isOver) return
        historyStale = false
        historyScanning = true
        historyStopRequested.set(false)
        setHistoryStatus(CodeScapeBundle.message("history.scanning"), true)
        updateToolbars()
        object : Task.Backgroundable(project, "Scanning git history for size over time", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                // Stopping, unlike cancelling, still caches the commits that were read so far.
                scans.run({ historyStopRequested.set(true) }) {
                    GitHistoryCalculator.compute(project, indicator, historyStopRequested, ::showProgress)
                }
            }

            private fun showProgress(commits: List<HistoryCommit>) {
                if (scans.isOver) return
                // Aggregate here on the background thread — it walks the whole history, which
                // must not happen on the EDT for every streamed batch.
                val prepared = historyChart.prepare(HistoryData(commits))
                // Coalesce: if the EDT is busy, only the newest batch is applied when it catches up.
                if (pendingHistory.getAndSet(prepared) != null) return
                ApplicationManager.getApplication().invokeLater({
                    if (applyPendingHistory()) {
                        setHistoryStatus(
                            CodeScapeBundle.message("history.scanned", historyData.commits.size) + "…", true
                        )
                    }
                }, { scans.isOver })
            }

            override fun onSuccess() {
                applyPendingHistory()
                finishHistoryScan(
                    if (historyData.commits.isEmpty()) CodeScapeBundle.message("history.no.git")
                    else CodeScapeBundle.message("history.scanned", historyData.commits.size),
                )
            }

            override fun onCancel() {
                applyPendingHistory()
                finishHistoryScan(
                    CodeScapeBundle.message("history.stopped", historyData.commits.size),
                    interrupted = true,
                )
            }

            override fun onThrowable(error: Throwable) {
                super.onThrowable(error) // keep the default logging
                applyPendingHistory()
                finishHistoryScan(
                    CodeScapeBundle.message("history.failed", error.message ?: ""),
                    interrupted = true,
                )
            }
        }.queue()
    }

    /** Applies the newest streamed history batch, if one is waiting. Returns false if there was none. */
    private fun applyPendingHistory(): Boolean {
        val prepared = pendingHistory.getAndSet(null) ?: return false
        if (scans.isOver) return false
        historyData = prepared.data
        historyChart.setData(prepared)
        return true
    }

    private fun finishHistoryScan(status: String, interrupted: Boolean = historyStopRequested.get()) {
        historyScanning = false
        if (scans.isOver) return
        historyStopRequested.set(false)
        setHistoryStatus(status, false)
        updateToolbars()
        // Don't immediately restart a scan the user just stopped, or one that failed.
        if (!interrupted) refreshHistoryIfStale()
    }

    // ================================================================== coverage dialog

    fun showCoverageReportsDialog() {
        val dialog = object : DialogWrapper(project, true) {
            init {
                title = CodeScapeBundle.message("coverage.dialog.title")
                init()
            }

            override fun createCenterPanel(): JComponent = CoverageReportPanel(project, disposable) { runScan() }
            override fun getPreferredFocusedComponent(): JComponent? = null
        }
        dialog.showAndGet()
    }
}

/** Synthesize a root-level [StatGroup] from a [ScanResult] — used by the totals footer at drill-depth 0. */
private fun ScanResult.asStatGroup(label: String): StatGroup =
    StatGroup(
        label,
        totalLines,
        nonBlankLines,
        codeLines,
        complexity,
        sizeBytes,
        fileCount,
        commitCount,
        emptyList(),
        coveredLines,
        coverableLines
    )
