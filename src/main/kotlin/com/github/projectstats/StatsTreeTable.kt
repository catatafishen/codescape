package com.github.projectstats

import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dualView.TreeTableView
import com.intellij.ui.treeStructure.treetable.ListTreeTableModelOnColumns
import com.intellij.ui.treeStructure.treetable.TreeColumnInfo
import com.intellij.util.ui.ColorIcon
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import java.util.*
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellRenderer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/** One displayed row: a group plus where it sits in the tree and its share among its siblings. */
class StatRow(val group: StatGroup, val share: Double, val path: List<String>)

/** Optional columns the user can toggle from the "Columns" menu. */
enum class ExtraColumn(
    val id: String,
    val titleKey: String,
    val tipKey: String,
    /** The metric this column duplicates (it's hidden while that metric is already shown as the main column). */
    val duplicates: Metric?,
) {
    FILES("files", "col.files", "col.tip.files", Metric.FILE_COUNT),
    LOC("loc", "col.loc", "col.tip.loc", Metric.LOC),
    NON_BLANK("nonblank", "col.nonblank", "col.tip.nonblank", Metric.NON_BLANK_LOC),
    CODE("code", "col.code", "col.tip.code", Metric.CODE_LOC),
    COMPLEXITY("complexity", "col.complexity", "col.tip.complexity", Metric.COMPLEXITY),
    COMMITS("commits", "col.commits", "col.tip.commits", Metric.COMMIT_COUNT),
    SIZE("size", "col.size", "col.tip.size", Metric.SIZE),
    COVERAGE("coverage", "col.coverage", "col.tip.coverage", null);

    fun valueOf(g: StatGroup): Long = when (this) {
        FILES -> g.fileCount
        LOC -> g.totalLines
        NON_BLANK -> g.nonBlankLines
        CODE -> g.codeLines
        COMPLEXITY -> g.complexity
        COMMITS -> g.commitCount
        SIZE -> g.sizeBytes
        COVERAGE -> ((g.coverageFraction() ?: -1.0) * 1000).toLong()
    }

    fun text(g: StatGroup): String = when (this) {
        SIZE -> humanBytes(g.sizeBytes)
        COVERAGE -> g.coverageFraction()?.let { String.format(Locale.US, "%.0f%%", it * 100) } ?: "–"
        else -> compactCount(valueOf(g))
    }

    companion object {
        val DEFAULT: Set<ExtraColumn> = setOf(FILES)
    }
}

/**
 * Expandable tree-table of the aggregated stats. Replaces the old flat 10-column table:
 * a Name column with color swatch, the selected metric, a share bar, and a user-chosen set of extras.
 */
class StatsTreeTable : JPanel(BorderLayout()) {

    private var metric: Metric = Metric.LOC
    private var colorFor: (StatGroup) -> Color = { hashColor(it.key) }
    private var extras: Set<ExtraColumn> = ExtraColumn.DEFAULT
    private var query: String = ""
    private var groups: List<StatGroup> = emptyList()

    private var onSelect: ((List<String>?) -> Unit)? = null
    private var onActivate: ((List<String>) -> Unit)? = null
    private var onContextMenu: ((List<String>, Component, Int, Int) -> Unit)? = null

    private val expanded = HashSet<List<String>>()
    private var suppressSelectionEvents = false

    private val scroll = JBScrollPane().apply { border = JBUI.Borders.empty() }
    private val totalsLabel = JBLabel().apply {
        border = JBUI.Borders.empty(4, 8)
        foreground = UIUtil.getContextHelpForeground()
    }
    private var view: TreeTableView? = null

    init {
        add(scroll, BorderLayout.CENTER)
        add(totalsLabel, BorderLayout.SOUTH)
    }

    fun setOnSelect(l: (List<String>?) -> Unit) {
        onSelect = l
    }

    fun setOnActivate(l: (List<String>) -> Unit) {
        onActivate = l
    }

    fun setOnContextMenu(l: (List<String>, Component, Int, Int) -> Unit) {
        onContextMenu = l
    }

    /** Rebuilds the table. [revealPath] is expanded (and its ancestors) so the treemap's drill state stays visible. */
    fun update(
        groups: List<StatGroup>,
        metric: Metric,
        colorFn: (StatGroup) -> Color,
        extras: Set<ExtraColumn>,
        query: String,
        revealPath: List<String> = emptyList(),
    ) {
        this.groups = groups
        this.metric = metric
        this.colorFor = colorFn
        this.extras = extras
        this.query = query.trim()
        for (i in 1..revealPath.size) expanded.add(revealPath.subList(0, i).toList())
        rebuild()
    }

    fun setTotals(label: String, g: StatGroup?) {
        totalsLabel.text = if (g == null) " " else buildString {
            append(CodeScapeBundle.message("table.total", label))
            append("  ·  ").append("%,d files".format(g.fileCount))
            append("  ·  ").append("%,d lines".format(g.totalLines))
            if (g.codeLines > 0) append("  ·  ").append("%,d code".format(g.codeLines))
            append("  ·  ").append(humanBytes(g.sizeBytes))
            g.coverageFraction()?.let { append(String.format(Locale.US, "  ·  %.0f%% covered", it * 100)) }
        }
    }

    /** Selects (and scrolls to) the row with [path] without firing [onSelect]. */
    fun selectPath(path: List<String>?) {
        val v = view ?: return
        suppressSelectionEvents = true
        try {
            if (path == null) {
                v.tree.clearSelection()
                return
            }
            val tp = findPath(v.tree, path) ?: return
            v.tree.selectionPath = tp
            v.tree.scrollPathToVisible(tp)
        } finally {
            suppressSelectionEvents = false
        }
    }

    // ------------------------------------------------------------------ building

    private fun rebuild() {
        val root = DefaultMutableTreeNode()
        buildNodes(root, groups, emptyList(), query)
        val columnList = buildColumns()
        val model = ListTreeTableModelOnColumns(root, columnList.toTypedArray())
        val renderers = columnList.map { (it as? StatColumn)?.renderer() }
        val tv = object : TreeTableView(model) {
            override fun getCellRenderer(row: Int, column: Int): TableCellRenderer {
                val modelCol = convertColumnIndexToModel(column)
                return renderers.getOrNull(modelCol) ?: super.getCellRenderer(row, column)
            }
        }
        tv.setRootVisible(false)
        tv.rowHeight = JBUI.scale(24)
        tv.setShowGrid(false)
        tv.intercellSpacing = java.awt.Dimension(0, 0)
        tv.emptyText.text = CodeScapeBundle.message("table.empty")
        tv.tableHeader.reorderingAllowed = false
        tv.setTreeCellRenderer(NameRenderer())
        TreeUtil.installActions(tv.tree)

        // Column widths: wide name, compact numbers.
        val cm = tv.columnModel
        for (i in 0 until cm.columnCount) {
            val col = cm.getColumn(i)
            when (i) {
                0 -> {
                    col.preferredWidth = JBUI.scale(220); col.minWidth = JBUI.scale(120)
                }

                else -> {
                    col.preferredWidth = JBUI.scale(if (columnList[i] is ShareColumn) 130 else 84)
                    col.minWidth = JBUI.scale(60)
                }
            }
        }
        installHeaderTooltips(tv, columnList)

        tv.tree.addTreeExpansionListener(object : javax.swing.event.TreeExpansionListener {
            override fun treeExpanded(e: javax.swing.event.TreeExpansionEvent) {
                keyPath(e.path)?.let { expanded.add(it) }
            }

            override fun treeCollapsed(e: javax.swing.event.TreeExpansionEvent) {
                keyPath(e.path)?.let { expanded.remove(it) }
            }
        })
        tv.tree.addTreeSelectionListener { e ->
            if (suppressSelectionEvents) return@addTreeSelectionListener
            onSelect?.invoke(e.path?.takeIf { tv.tree.isPathSelected(it) }?.let { keyPath(it) })
        }
        tv.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) {
                    selectedKeyPath(tv)?.let { onActivate?.invoke(it) }
                }
            }

            override fun mousePressed(e: MouseEvent) = maybePopup(e)
            override fun mouseReleased(e: MouseEvent) = maybePopup(e)

            private fun maybePopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = tv.rowAtPoint(e.point)
                if (row < 0) return
                tv.setRowSelectionInterval(row, row)
                selectedKeyPath(tv)?.let { onContextMenu?.invoke(it, tv, e.x, e.y) }
            }
        })

        // Restore expansion. While searching, show every match (expand everything).
        suppressSelectionEvents = true
        try {
            if (query.isNotEmpty()) TreeUtil.expandAll(tv.tree) else restoreExpansion(tv.tree)
        } finally {
            suppressSelectionEvents = false
        }
        view = tv
        scroll.setViewportView(tv)
    }

    private fun restoreExpansion(tree: JTree) {
        // Parents before children so nested paths exist when they are expanded.
        for (p in expanded.sortedBy { it.size }) findPath(tree, p)?.let { tree.expandPath(it) }
    }

    private fun buildNodes(parent: DefaultMutableTreeNode, level: List<StatGroup>, path: List<String>, q: String) {
        val total = level.sumOf { it.value(metric).toDouble() }.coerceAtLeast(1.0)
        for (g in level.sortedByDescending { it.value(metric) }) {
            val selfMatch = q.isEmpty() || g.key.contains(q, ignoreCase = true)
            val childPath = path + g.key
            val node = DefaultMutableTreeNode(StatRow(g, g.value(metric) / total, childPath))
            // A matching node keeps its whole subtree; otherwise keep only matching descendants.
            buildNodes(node, g.children, childPath, if (selfMatch) "" else q)
            if (selfMatch || node.childCount > 0) parent.add(node)
        }
    }

    private fun keyPath(tp: TreePath): List<String>? {
        val out = ArrayList<String>(tp.pathCount)
        for (i in 1 until tp.pathCount) {
            val row = (tp.getPathComponent(i) as? DefaultMutableTreeNode)?.userObject as? StatRow ?: return null
            out.add(row.group.key)
        }
        return out
    }

    private fun selectedKeyPath(tv: TreeTableView): List<String>? = tv.tree.selectionPath?.let { keyPath(it) }

    private fun findPath(tree: JTree, keys: List<String>): TreePath? {
        var node = tree.model.root as? DefaultMutableTreeNode ?: return null
        var tp = TreePath(node)
        for (key in keys) {
            var next: DefaultMutableTreeNode? = null
            for (i in 0 until node.childCount) {
                val c = node.getChildAt(i) as DefaultMutableTreeNode
                if ((c.userObject as? StatRow)?.group?.key == key) {
                    next = c; break
                }
            }
            node = next ?: return null
            tp = tp.pathByAddingChild(node)
        }
        return tp
    }

    private fun installHeaderTooltips(tv: TreeTableView, cols: List<ColumnInfo<Any?, Any?>>) {
        tv.tableHeader.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val viewCol = tv.columnAtPoint(e.point)
                if (viewCol < 0) return
                val modelCol = tv.convertColumnIndexToModel(viewCol)
                tv.tableHeader.toolTipText = cols.getOrNull(modelCol)?.tooltipText
            }
        })
    }

    private fun buildColumns(): List<ColumnInfo<Any?, Any?>> {
        val cols = ArrayList<ColumnInfo<Any?, Any?>>()
        cols += NameColumn()
        cols += MetricColumn()
        cols += ShareColumn()
        for (extra in ExtraColumn.entries) {
            if (extra !in extras || extra.duplicates == metric) continue
            cols += ExtraColumnInfo(extra)
        }
        return cols
    }

    // ------------------------------------------------------------------ columns

    private abstract inner class StatColumn(title: String, val tip: String?) : ColumnInfo<Any?, Any?>(title) {
        abstract fun renderer(): TableCellRenderer
        override fun getTooltipText(): String? = tip
        protected fun group(item: Any?): StatGroup? = rowOf(item)?.group
    }

    /**
     * The tree-table model hands columns the tree *node* (a [DefaultMutableTreeNode]), not the
     * [StatRow] stored inside it — unwrap it. Also accepts a bare [StatRow] for convenience.
     */
    private fun rowOf(item: Any?): StatRow? = when (item) {
        is StatRow -> item
        is DefaultMutableTreeNode -> item.userObject as? StatRow
        else -> null
    }

    private inner class NameColumn : TreeColumnInfo(CodeScapeBundle.message("col.name")) {
        // TreeColumnInfo is the model's tree column; it must be a TreeColumnInfo, so StatColumn can't be the base.
        override fun getComparator(): Comparator<Any?> =
            compareBy { (rowOf(it)?.group?.key ?: "").lowercase() }
    }

    private inner class MetricColumn : StatColumn(metric.display, metric.display) {
        override fun valueOf(item: Any?): Any? = group(item)?.value(metric) ?: 0L
        override fun getComparator(): Comparator<Any?> =
            compareBy { rowOf(it)?.group?.value(metric) ?: 0L }

        override fun renderer(): TableCellRenderer = NumberRenderer { v ->
            when (metric) {
                Metric.SIZE -> humanBytes((v as? Long) ?: 0L)
                else -> compactCount((v as? Long) ?: 0L)
            }
        }
    }

    private inner class ShareColumn : StatColumn(
        CodeScapeBundle.message("col.share", metric.display), CodeScapeBundle.message("col.tip.share"),
    ) {
        override fun valueOf(item: Any?): Any? = rowOf(item)
        override fun getComparator(): Comparator<Any?> = compareBy { rowOf(it)?.share ?: 0.0 }
        override fun renderer(): TableCellRenderer = ShareRenderer()
    }

    private inner class ExtraColumnInfo(val extra: ExtraColumn) :
        StatColumn(CodeScapeBundle.message(extra.titleKey), CodeScapeBundle.message(extra.tipKey)) {
        override fun valueOf(item: Any?): Any? = group(item)
        override fun getComparator(): Comparator<Any?> =
            compareBy { rowOf(it)?.group?.let { g -> extra.valueOf(g) } ?: 0L }

        override fun renderer(): TableCellRenderer = object : DefaultTableCellRenderer() {
            init {
                horizontalAlignment = SwingConstants.RIGHT
            }

            override fun getTableCellRendererComponent(
                table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
            ): Component {
                val c = super.getTableCellRendererComponent(table, "", isSelected, false, row, column)
                val g = value as? StatGroup
                text = g?.let { extra.text(it) } ?: ""
                if (!isSelected) foreground = UIUtil.getLabelForeground()
                border = JBUI.Borders.empty(0, 6)
                return c
            }
        }
    }

    // ------------------------------------------------------------------ renderers

    private class NumberRenderer(private val fmt: (Any?) -> String) : DefaultTableCellRenderer() {
        init {
            horizontalAlignment = SwingConstants.RIGHT
        }

        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            val c = super.getTableCellRendererComponent(table, "", isSelected, false, row, column)
            text = fmt(value)
            border = JBUI.Borders.empty(0, 6)
            return c
        }
    }

    /** "12.3%" with a thin proportional bar in the row's own swatch color. */
    private inner class ShareRenderer : JPanel(), TableCellRenderer {
        private var row: StatRow? = null
        private var selected = false

        init {
            isOpaque = true
        }

        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            this.row = value as? StatRow
            selected = isSelected
            background = if (isSelected) table.selectionBackground else table.background
            return this
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val r = row ?: return
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val text = String.format(Locale.US, "%.1f%%", r.share * 100)
                val fm = g2.fontMetrics
                val pad = JBUI.scale(6)
                val textW = fm.stringWidth("100.0%")
                g2.color = if (selected) UIUtil.getTableSelectionForeground(true) else UIUtil.getLabelForeground()
                g2.drawString(text, width - pad - fm.stringWidth(text), (height + fm.ascent - fm.descent) / 2)

                val barLeft = pad
                val barMax = (width - textW - pad * 3).coerceAtLeast(0)
                val barH = JBUI.scale(6)
                val y = (height - barH) / 2
                g2.color = JBColor(Color(0, 0, 0, 22), Color(255, 255, 255, 26))
                g2.fill(
                    RoundRectangle2D.Double(
                        barLeft.toDouble(),
                        y.toDouble(),
                        barMax.toDouble(),
                        barH.toDouble(),
                        barH.toDouble(),
                        barH.toDouble()
                    )
                )
                val w = (barMax * r.share).coerceAtLeast(if (r.share > 0) 2.0 else 0.0)
                g2.color = colorFor(r.group)
                g2.fill(
                    RoundRectangle2D.Double(
                        barLeft.toDouble(),
                        y.toDouble(),
                        w,
                        barH.toDouble(),
                        barH.toDouble(),
                        barH.toDouble()
                    )
                )
            } finally {
                g2.dispose()
            }
        }
    }

    /** Tree cell: color swatch (matches the treemap) + name + dimmed child count. */
    private inner class NameRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
        ) {
            val r = (value as? DefaultMutableTreeNode)?.userObject as? StatRow ?: return
            icon = ColorIcon(12, 12, colorFor(r.group), true)
            iconTextGap = JBUI.scale(6)
            append(r.group.key, SimpleTextAttributes.REGULAR_ATTRIBUTES)
            if (r.group.children.isNotEmpty()) {
                append("  ${r.group.children.size}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
    }
}
