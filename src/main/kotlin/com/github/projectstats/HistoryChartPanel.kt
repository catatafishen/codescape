package com.github.projectstats

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.ColorIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.*
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** How commits are spaced along the X axis. */
enum class HistoryXScale(val display: String) {
    INDEX("Even spacing"),
    TIME("By date"),
    ;

    override fun toString() = display
}

/**
 * Hand-painted stacked-area chart of cumulative project size over mainline commit history,
 * with drill-down into directories (mirrors [TreemapPanel]'s drill API so [ProjectStatsPanel]
 * can drive either component through the same breadcrumb row).
 *
 * Single-click on a band drills into it, collapsing through any chain of directories that have
 * only one child (same convention as [TreemapPanel]). Right-click pops one level. Clicking a
 * commit node opens the commit in the IDE's Git log tool window via [onOpenCommit].
 *
 * There are no tooltips: moving the mouse snaps a crosshair to the nearest commit and instantly
 * updates the readout strip above the chart (date, hash, total, band under the mouse) and the
 * legend, which shows every series' value at that commit instead of at HEAD.
 */
class HistoryChartPanel : JPanel(BorderLayout()) {

    private data class HistoryDrillStep(val chain: List<String>) {
        fun display(): String = chain.joinToString("/")
    }

    /**
     * A dataset whose series were already aggregated (off the EDT) for the drill path that was
     * current at the time — see [prepare].
     */
    class PreparedHistory internal constructor(
        internal val data: HistoryData,
        internal val path: List<String>,
        internal val series: HistorySeriesSet,
    )

    private var data: HistoryData = HistoryData(emptyList())
    private var series: HistorySeriesSet = HistorySeriesSet(emptyList(), LongArray(0), emptyList())
    private val drillStack = ArrayDeque<HistoryDrillStep>()

    /** Immutable copy of the current drill path, readable from background threads by [prepare]. */
    @Volatile
    private var drillPathSnapshot: List<String> = emptyList()
    private var onDrillChanged: ((List<String>) -> Unit)? = null
    private var onOpenCommit: ((HistoryCommit) -> Unit)? = null
    private var xScale: HistoryXScale = HistoryXScale.INDEX

    private val canvas = ChartCanvas()
    private var zoom = 1.0
    private val canvasScroll = JBScrollPane(canvas).apply {
        border = BorderFactory.createEmptyBorder()
        verticalScrollBarPolicy = JBScrollPane.VERTICAL_SCROLLBAR_NEVER
        // The canvas pins its Y-axis gutter to the visible left edge, so scrolling must repaint
        // rather than blit the old pixels sideways.
        viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
    }
    private val legend = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(4)
    }
    private val legendScroll = JBScrollPane(legend).apply {
        border = BorderFactory.createEmptyBorder()
        preferredSize = Dimension(JBUI.scale(230), 0)
        horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
    }

    // Hover state, shared by the canvas (crosshair, band dimming), the readout strip and the legend.
    /** Index of the commit nearest the mouse, or -1 when the mouse is outside the chart. */
    private var hoverIdx = -1

    /** Name of the band under the mouse, if any. */
    private var hoverBandName: String? = null

    /** True when the mouse is on a commit node marker (a click opens the commit). */
    private var hoverOnNode = false
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    // Readout strip above the chart: commit + total + band under the mouse, updated on every move.
    private val readoutCommit = JBLabel(" ")
    private val readoutTotal = JBLabel(" ")
    private val readoutBand = JBLabel(" ").apply { iconTextGap = JBUI.scale(6) }
    private val readoutHint = JBLabel(" ").apply { foreground = UIUtil.getContextHelpForeground() }

    private class LegendEntry(val child: ChildSeries, val row: JComponent, val value: JBLabel)

    /** Legend rows by series name, so hovering the chart can show per-series values at the hovered commit. */
    private val legendEntries = HashMap<String, LegendEntry>()
    private var legendHoverRow: JComponent? = null

    init {
        val readoutLeft = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(14), 0)).apply {
            isOpaque = false
            add(readoutCommit)
            add(readoutTotal)
            add(readoutBand)
        }
        val readout = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(2, 0, 4, 8)
            add(readoutLeft, BorderLayout.CENTER)
            add(readoutHint, BorderLayout.EAST)
        }
        add(readout, BorderLayout.NORTH)
        add(canvasScroll, BorderLayout.CENTER)
        add(legendScroll, BorderLayout.EAST)
        updateReadout()
    }

    private fun setHover(idx: Int, band: String?, onNode: Boolean) {
        if (idx == hoverIdx && band == hoverBandName && onNode == hoverOnNode) return
        hoverIdx = idx
        hoverBandName = band
        hoverOnNode = onNode
        updateReadout()
        canvas.repaint()
    }

    /** Syncs the readout strip and the legend values with the current hover state. */
    private fun updateReadout() {
        val i = hoverIdx
        val commit = series.commits.getOrNull(i)
        val hoverRow = if (commit != null) legendEntries[hoverBandName]?.row else null
        if (hoverRow !== legendHoverRow) {
            legendHoverRow?.isOpaque = false
            legendHoverRow?.repaint()
            hoverRow?.isOpaque = true
            hoverRow?.repaint()
            legendHoverRow = hoverRow
        }
        if (commit == null) {
            readoutCommit.foreground = UIUtil.getContextHelpForeground()
            readoutCommit.text =
                if (series.commits.isEmpty()) " " else CodeScapeBundle.message("history.readout.idle")
            readoutTotal.text = " "
            readoutBand.icon = null
            readoutBand.text = " "
            readoutHint.text = " "
            for (e in legendEntries.values) e.value.text = compactCount(e.child.values.lastOrNull() ?: 0L)
            return
        }
        val date = Instant.ofEpochSecond(commit.epochSeconds).atZone(ZoneId.systemDefault()).format(dateFmt)
        val total = canvas.totalAt(i)
        readoutCommit.foreground = UIUtil.getLabelForeground()
        readoutCommit.text = "$date  ${commit.sha.take(7)}"
        readoutTotal.text = CodeScapeBundle.message("history.readout.total", "%,d".format(total))
        val band = legendEntries[hoverBandName]?.child
        if (band != null) {
            val v = band.values.getOrElse(i) { 0L }
            val share = if (total > 0) String.format(Locale.US, "  ·  %.1f%%", 100.0 * v / total) else ""
            readoutBand.icon = ColorIcon(10, 10, hashColor(band.name), true)
            readoutBand.text = "${band.name}  ${"%,d".format(v)}$share"
        } else {
            readoutBand.icon = null
            readoutBand.text = " "
        }
        readoutHint.text = when {
            hoverOnNode -> CodeScapeBundle.message("history.tooltip.open")
            band?.hasChildren == true -> CodeScapeBundle.message("history.readout.drill")
            else -> " "
        }
        for (e in legendEntries.values) e.value.text = compactCount(e.child.values.getOrElse(i) { 0L })
    }

    /**
     * Aggregates [newData] for the current drill path. Walks the entire history, so call it from a
     * background thread (safe from any thread) and hand the result to [setData] on the EDT.
     */
    fun prepare(newData: HistoryData): PreparedHistory {
        val path = drillPathSnapshot
        return PreparedHistory(newData, path, HistoryAggregator.seriesFor(newData, path))
    }

    /** Replace the full dataset (called on every streamed batch); preserves the current drill path. */
    fun setData(prepared: PreparedHistory) {
        data = prepared.data
        // The user may have drilled elsewhere while the batch was being prepared.
        if (prepared.path == drillPathSnapshot) applySeries(prepared.series) else recompute()
    }

    fun setOnDrillChanged(listener: (List<String>) -> Unit) {
        onDrillChanged = listener
    }

    /** Invoked when the user clicks a commit node marker. */
    fun setOnOpenCommit(listener: (HistoryCommit) -> Unit) {
        onOpenCommit = listener
    }

    fun setXScale(scale: HistoryXScale) {
        if (xScale == scale) return
        xScale = scale
        canvas.repaint()
    }

    private fun flatPath(): List<String> = drillPathSnapshot

    fun drillDepth(): Int = drillStack.size

    fun drillStepDisplay(index: Int): String = drillStack.elementAt(index).display()

    /** Mirrors [TreemapPanel.drillPathKeys] shape so callers can treat both components uniformly. */
    fun drillPathKeys(): List<List<String>> = drillStack.map { it.chain }

    fun popToDepth(keep: Int) {
        if (keep < 0 || keep >= drillStack.size) return
        while (drillStack.size > keep) drillStack.removeLast()
        drillStackChanged()
    }

    fun popDrill(): Boolean {
        if (drillStack.isEmpty()) return false
        drillStack.removeLast()
        drillStackChanged()
        return true
    }

    /** Drills into [name], collapsing through any chain of single-child directories (mirrors [TreemapPanel]). */
    private fun drillInto(name: String) {
        val chain = ArrayList<String>()
        chain.add(name)
        var currentPath = flatPath() + name
        var currentSeries = HistoryAggregator.seriesFor(data, currentPath)
        while (currentSeries.children.size == 1 && currentSeries.children[0].hasChildren) {
            val childName = currentSeries.children[0].name
            chain.add(childName)
            currentPath = currentPath + childName
            currentSeries = HistoryAggregator.seriesFor(data, currentPath)
        }
        drillStack.addLast(HistoryDrillStep(chain))
        drillPathSnapshot = drillStack.flatMap { it.chain }
        // currentSeries is already the aggregation for the final path — no need to compute it again.
        applySeries(currentSeries)
        onDrillChanged?.invoke(flatPath())
    }

    private fun drillStackChanged() {
        drillPathSnapshot = drillStack.flatMap { it.chain }
        recompute()
        onDrillChanged?.invoke(flatPath())
    }

    private fun recompute() {
        applySeries(HistoryAggregator.seriesFor(data, flatPath()))
    }

    private fun applySeries(newSeries: HistorySeriesSet) {
        series = newSeries
        rebuildLegend()
        canvas.invalidateGeometry()
    }

    /** Series the user unticked in the legend; they're removed from the stack entirely. */
    private val hidden = HashSet<String>()
    private var showEmptySeries = false

    /** Series under the mouse in the legend; everything else is dimmed in the chart. */
    private var highlightName: String? = null

    private fun setHighlight(name: String?) {
        if (highlightName == name) return
        highlightName = name
        canvas.repaint()
    }

    private fun rebuildLegend() {
        legend.removeAll()
        legendEntries.clear()
        legendHoverRow = null
        fun lastValue(c: ChildSeries) = c.values.lastOrNull() ?: 0L
        val sorted = series.children.sortedByDescending { lastValue(it) }
        // Series with nothing in them at HEAD (deleted dirs) are noise — fold them away by default.
        val (live, empty) = sorted.partition { lastValue(it) > 0 || it.name in hidden }
        live.forEach { legend.add(legendRow(it)) }
        if (empty.isNotEmpty()) {
            if (showEmptySeries) empty.forEach { legend.add(legendRow(it)) }
            val toggle = JBLabel(
                if (showEmptySeries) CodeScapeBundle.message("history.legend.hidezero")
                else "${CodeScapeBundle.message("history.legend.showall")} (${empty.size})",
            ).apply {
                foreground = JBUI.CurrentTheme.Link.Foreground.ENABLED
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                border = JBUI.Borders.empty(6, 4, 2, 4)
                alignmentX = Component.LEFT_ALIGNMENT
                addMouseListener(object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        showEmptySeries = !showEmptySeries
                        rebuildLegend()
                    }
                })
            }
            legend.add(toggle)
        }
        // Rows were rebuilt with HEAD values; re-apply the hovered commit's values if there is one.
        updateReadout()
        legend.revalidate()
        legend.repaint()
    }

    private fun legendRow(child: ChildSeries): JComponent {
        val isHidden = child.name in hidden
        val check = JBCheckBox().apply {
            isSelected = !isHidden
            isOpaque = false
            toolTipText = CodeScapeBundle.message("history.legend.hint")
            addActionListener {
                if (isSelected) hidden.remove(child.name) else hidden.add(child.name)
                canvas.invalidateGeometry()
                rebuildLegend()
            }
        }
        val name = JBLabel(child.name, ColorIcon(10, 10, hashColor(child.name), true), JBLabel.LEFT).apply {
            iconTextGap = JBUI.scale(6)
            if (isHidden) foreground = UIUtil.getContextHelpForeground()
            toolTipText = if (child.hasChildren) "${child.name} — click to drill in" else child.name
            if (child.hasChildren) cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        val value = JBLabel(compactCount(child.values.lastOrNull() ?: 0L)).apply {
            foreground = UIUtil.getContextHelpForeground()
        }
        return JPanel(BorderLayout(JBUI.scale(2), 0)).apply {
            isOpaque = false
            // Only painted while this series' band is under the mouse in the chart (see updateReadout).
            background = JBUI.CurrentTheme.List.Hover.background(true)
            legendEntries[child.name] = LegendEntry(child, this, value)
            border = JBUI.Borders.empty(1, 0)
            alignmentX = Component.LEFT_ALIGNMENT
            add(check, BorderLayout.WEST)
            add(name, BorderLayout.CENTER)
            add(value, BorderLayout.EAST)
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
            val hover = object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) = setHighlight(child.name)
                override fun mouseExited(e: MouseEvent) = setHighlight(null)
                override fun mouseClicked(e: MouseEvent) {
                    if (child.hasChildren && e.source !== check) drillInto(child.name)
                }
            }
            addMouseListener(hover)
            name.addMouseListener(hover)
            value.addMouseListener(hover)
        }
    }

    /** Zooms the X axis by [factor], keeping the content under [mouseX] (canvas coords) stationary. */
    private fun zoomBy(factor: Double, mouseX: Int) {
        val viewport = canvasScroll.viewport
        val oldW = canvas.width.coerceAtLeast(1)
        val newZoom = (zoom * factor).coerceIn(1.0, 200.0)
        if (newZoom == zoom) return
        zoom = newZoom
        val newW = (viewport.width * zoom).toInt().coerceAtLeast(viewport.width)
        val offsetInView = mouseX - viewport.viewPosition.x
        val newMouseX = (mouseX.toDouble() / oldW * newW).toInt()
        canvas.preferredSize = Dimension(newW, viewport.height)
        canvas.setSize(newW, viewport.height)
        canvas.revalidate()
        viewport.viewPosition =
            Point((newMouseX - offsetInView).coerceIn(0, (newW - viewport.width).coerceAtLeast(0)), 0)
        canvas.repaint()
    }

    /** Scrolls the (zoomed) chart so its visible area starts at canvas X [x], clamped to the valid range. */
    private fun panTo(x: Int) {
        val viewport = canvasScroll.viewport
        val maxX = (canvas.width - viewport.width).coerceAtLeast(0)
        viewport.viewPosition = Point(x.coerceIn(0, maxX), 0)
    }

    private inner class ChartCanvas : JPanel(), Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = 20
        override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) = max(20, r.width - 40)
        override fun getScrollableTracksViewportWidth() = zoom <= 1.0
        override fun getScrollableTracksViewportHeight() = true

        // Chart geometry. Building it walks every commit for every band, so it is cached and only
        // rebuilt when the series, the canvas size or the X scale changes — not on every repaint
        // (tooltips, scrolling and cursor changes all trigger repaints).
        private var geometryDirty = true
        private var geomWidth = -1
        private var geomHeight = -1
        private var geomScale: HistoryXScale? = null
        private var geomMinVal = 0L
        private var geomRange = 1L
        private var bands: List<Triple<Path2D.Double, ChildSeries, Int>> = emptyList()
        private var totalPath: Path2D.Double? = null

        /** Commit node positions on the total line. [nodeX] is non-decreasing (commits are time-sorted). */
        private var nodeX: DoubleArray = DoubleArray(0)
        private var nodeY: DoubleArray = DoubleArray(0)
        private val marginLeft = JBUI.scale(52)
        private val marginRight = JBUI.scale(16)
        private val marginTop = JBUI.scale(12)
        private val marginBottom = JBUI.scale(24)
        private val nodeHitRadius = 6.0
        private val nodeMarkerRadius = 2.0

        /** Per-commit stack height of the series that are currently visible (== series.total unless some are hidden). */
        private var geomTotals: LongArray = LongArray(0)

        /** Stack height of the visible series at commit [i] (what the total line shows). */
        fun totalAt(i: Int): Long {
            ensureGeometry()
            return geomTotals.getOrNull(i) ?: series.total.getOrElse(i) { 0L }
        }

        /** Drag-to-pan state: screen X / view X at mouse press, and whether the press turned into a drag. */
        private var dragStartScreenX: Int? = null
        private var dragStartViewX = 0
        private var dragged = false

        /** True when [x] is over the pinned Y-axis gutter, which covers chart content once scrolled. */
        private fun inGutter(x: Int): Boolean = x < visibleRect.x + marginLeft

        init {
            background = JBColor.background()
            addMouseWheelListener { e ->
                // Horizontal wheel / trackpad swipes arrive as wheel events with Shift held.
                if (e.isShiftDown) {
                    panTo(canvasScroll.viewport.viewPosition.x + (e.preciseWheelRotation * JBUI.scale(40)).roundToInt())
                } else {
                    zoomBy(Math.pow(1.25, -e.preciseWheelRotation), e.x)
                }
            }
            val panHandler = object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    dragged = false
                    dragStartScreenX = if (SwingUtilities.isLeftMouseButton(e) && zoom > 1.0) e.xOnScreen else null
                    dragStartViewX = canvasScroll.viewport.viewPosition.x
                }

                override fun mouseDragged(e: MouseEvent) {
                    // Screen coordinates: the canvas itself moves under the mouse while panning.
                    val startX = dragStartScreenX ?: return
                    val dx = e.xOnScreen - startX
                    if (!dragged && Math.abs(dx) < JBUI.scale(3)) return
                    dragged = true
                    cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                    panTo(dragStartViewX - dx)
                }

                override fun mouseReleased(e: MouseEvent) {
                    dragStartScreenX = null
                    if (dragged) cursor = Cursor.getDefaultCursor()
                }
            }
            addMouseListener(panHandler)
            addMouseMotionListener(panHandler)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (dragged) return
                    if (e.button == MouseEvent.BUTTON1 && e.clickCount == 1) {
                        val nodeIdx = hitNode(e.x, e.y)
                        if (nodeIdx != null) {
                            onOpenCommit?.invoke(series.commits[nodeIdx])
                            return
                        }
                        hitBand(e.x, e.y)?.let { if (it.hasChildren) drillInto(it.name) }
                    } else if (e.button == MouseEvent.BUTTON3) {
                        popDrill()
                    }
                }
            })
            addMouseListener(object : MouseAdapter() {
                override fun mouseExited(e: MouseEvent) = setHover(-1, null, false)
            })
            addMouseMotionListener(object : MouseMotionAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    val onNode = hitNode(e.x, e.y) != null
                    setHover(nearestIndex(e.x), hitBand(e.x, e.y)?.name, onNode)
                    val newCursor = if (onNode) {
                        Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    } else {
                        Cursor.getDefaultCursor()
                    }
                    // Only touch the cursor when it actually changes, to avoid native cursor churn.
                    if (cursor !== newCursor) cursor = newCursor
                }
            })
        }

        /** Marks the cached geometry stale (the series changed) and schedules a repaint. */
        fun invalidateGeometry() {
            geometryDirty = true
            repaint()
        }

        /**
         * Band under the point. Runs on every mouse move, so instead of testing each band's full
         * outline it interpolates the stack between the two commits around [x] — O(bands), not
         * O(bands × commits) — which is exactly the straight segment the band shapes draw there.
         */
        private fun hitBand(x: Int, y: Int): ChildSeries? {
            if (inGutter(x)) return null
            ensureGeometry()
            val n = nodeX.size
            val right = lowerBound(x.toDouble())
            if (right >= n) return null
            val left: Int
            val f: Double
            if (nodeX[right] == x.toDouble()) {
                left = right
                f = 0.0
            } else {
                if (right == 0) return null
                left = right - 1
                f = (x - nodeX[left]) / (nodeX[right] - nodeX[left])
            }
            var baseL = 0L
            var baseR = 0L
            var hit: ChildSeries? = null
            for ((_, child, _) in bands) {
                val topL = baseL + child.values[left]
                val topR = baseR + child.values[right]
                val yBase = yAt(baseL) + (yAt(baseR) - yAt(baseL)) * f
                val yTop = yAt(topL) + (yAt(topR) - yAt(topL)) * f
                if (y >= min(yBase, yTop) && y <= max(yBase, yTop) && yBase != yTop) hit = child
                baseL = topL
                baseR = topR
            }
            return hit
        }

        /** First index whose node X is >= [x] (== size if none). Relies on [nodeX] being sorted. */
        private fun lowerBound(x: Double): Int {
            var lo = 0
            var hi = nodeX.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (nodeX[mid] < x) lo = mid + 1 else hi = mid
            }
            return lo
        }

        /** Index of the commit node under (or within [nodeHitRadius] of) the given point, if any. */
        private fun markersVisible(): Boolean =
            nodeX.size >= 2 && (nodeX.last() - nodeX.first()) / (nodeX.size - 1) >= 6.0

        private fun hitNode(x: Int, y: Int): Int? {
            if (inGutter(x)) return null
            ensureGeometry()
            if (!markersVisible()) return null
            var best: Int? = null
            var bestDist = nodeHitRadius
            var i = lowerBound(x - nodeHitRadius)
            while (i < nodeX.size && nodeX[i] <= x + nodeHitRadius) {
                val dist = Math.hypot(nodeX[i] - x, nodeY[i] - y)
                if (dist <= bestDist) {
                    bestDist = dist
                    best = i
                }
                i++
            }
            return best
        }

        private fun nearestIndex(mouseX: Int): Int {
            ensureGeometry()
            val n = nodeX.size
            if (n == 0) return -1
            val right = lowerBound(mouseX.toDouble())
            if (right == 0) return 0
            if (right == n) return n - 1
            val left = right - 1
            return if (mouseX - nodeX[left] <= nodeX[right] - mouseX) left else right
        }

        private fun plotBottom(): Int = height - marginBottom

        private fun plotHeight(): Int = (plotBottom() - marginTop).coerceAtLeast(1)

        private fun yAt(v: Long): Double =
            plotBottom() - plotHeight() * ((v - geomMinVal).toDouble() / geomRange)

        /** Rebuilds band shapes, the total line and node positions if anything they depend on changed. */
        private fun ensureGeometry() {
            if (!geometryDirty && geomWidth == width && geomHeight == height && geomScale == xScale) return
            geometryDirty = false
            geomWidth = width
            geomHeight = height
            geomScale = xScale

            val s = series
            val n = s.commits.size
            if (n == 0) {
                bands = emptyList()
                totalPath = null
                nodeX = DoubleArray(0)
                nodeY = DoubleArray(0)
                return
            }

            val plotLeft = marginLeft
            val plotW = (width - marginRight - plotLeft).coerceAtLeast(1)

            val vis = s.children.filter { it.name !in hidden }
            val totals = if (hidden.isEmpty()) s.total else LongArray(n) { i -> vis.sumOf { it.values[i] } }
            geomTotals = totals

            val maxVal = max(1L, totals.maxOrNull() ?: 0L)
            geomMinVal = min(0L, totals.minOrNull() ?: 0L)
            geomRange = (maxVal - geomMinVal).coerceAtLeast(1L)

            val minT = s.commits.first().epochSeconds
            val maxT = s.commits.last().epochSeconds
            val tRange = (maxT - minT).coerceAtLeast(1L)

            val xs = DoubleArray(n) { i ->
                when (xScale) {
                    HistoryXScale.INDEX -> plotLeft + plotW * (if (n <= 1) 0.0 else i.toDouble() / (n - 1))
                    HistoryXScale.TIME -> plotLeft + plotW * (s.commits[i].epochSeconds - minT).toDouble() / tRange
                }
            }

            // Stacked bands, bottom-up.
            val runningBase = LongArray(n)
            val placed = ArrayList<Triple<Path2D.Double, ChildSeries, Int>>(vis.size)
            for ((idx, child) in vis.withIndex()) {
                val path = Path2D.Double(Path2D.WIND_NON_ZERO, 2 * n + 1)
                for (i in 0 until n) {
                    val y = yAt(runningBase[i] + child.values[i])
                    if (i == 0) path.moveTo(xs[i], y) else path.lineTo(xs[i], y)
                }
                for (i in n - 1 downTo 0) {
                    path.lineTo(xs[i], yAt(runningBase[i]))
                }
                path.closePath()
                placed += Triple(path, child, idx)
                for (i in 0 until n) runningBase[i] += child.values[i]
            }
            bands = placed

            // Total line along the stack top (== sum of all children by construction).
            val total = Path2D.Double(Path2D.WIND_NON_ZERO, n)
            val ys = DoubleArray(n)
            for (i in 0 until n) {
                val y = yAt(totals[i])
                ys[i] = y
                if (i == 0) total.moveTo(xs[i], y) else total.lineTo(xs[i], y)
            }
            totalPath = total
            nodeX = xs
            nodeY = ys
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val g2 = g as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

            ensureGeometry()
            val n = series.commits.size
            g2.font = JBUI.Fonts.smallFont()
            if (n == 0) {
                g2.color = JBColor.GRAY
                val msg = CodeScapeBundle.message("history.empty")
                g2.drawString(msg, (width - g2.fontMetrics.stringWidth(msg)) / 2, height / 2)
                return
            }

            val plotLeft = marginLeft
            val plotRight = width - marginRight
            val fm = g2.fontMetrics

            // Gridlines on "nice" round values (0, 50K, 100K …); their labels are painted last, in
            // a gutter pinned to the left edge of the visible area.
            val step = niceStep(geomRange)
            val firstTick = Math.ceil(geomMinVal.toDouble() / step).toLong() * step
            var v = firstTick
            g2.color = JBColor(Color(0, 0, 0, 28), Color(255, 255, 255, 30))
            while (v <= geomMinVal + geomRange) {
                val y = yAt(v)
                g2.draw(Line2D.Double(plotLeft.toDouble(), y, plotRight.toDouble(), y))
                v += step
            }

            // X-axis date labels, thinned out to what fits.
            paintDateAxis(g2, plotLeft, plotRight)

            // The legend highlight dims the rest strongly; hovering a band in the chart only slightly,
            // so the neighbouring bands stay readable while the mouse moves across them.
            val focusName = highlightName ?: hoverBandName
            val dimAlpha = if (highlightName != null) 0.3f else 0.6f
            for ((path, child, _) in bands) {
                val prev = g2.composite
                if (focusName != null && child.name != focusName) {
                    g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, dimAlpha)
                }
                g2.color = hashColor(child.name)
                g2.fill(path)
                g2.composite = prev
            }

            // Thin total line along the stack top.
            val fg = JBColor.foreground()
            g2.color = Color(fg.red, fg.green, fg.blue, 190)
            g2.stroke = BasicStroke(1.3f)
            totalPath?.let { g2.draw(it) }
            g2.stroke = BasicStroke(1f)

            paintNodeMarkers(g2)
            paintCrosshair(g2)

            // Y-axis gutter, pinned to the visible left edge so the labels survive zoom + scroll.
            // It stops at the plot bottom so the date labels underneath keep scrolling freely.
            val gutterX = visibleRect.x
            g2.color = background
            g2.fillRect(gutterX, 0, marginLeft, plotBottom() + 1)
            g2.color = JBColor.GRAY
            v = firstTick
            while (v <= geomMinVal + geomRange) {
                val label = compactCount(v)
                g2.drawString(
                    label,
                    gutterX + marginLeft - JBUI.scale(6) - fm.stringWidth(label),
                    (yAt(v) + fm.ascent / 2.0 - 1).toInt()
                )
                v += step
            }
        }

        private fun dateAt(i: Int): String =
            Instant.ofEpochSecond(series.commits[i].epochSeconds).atZone(ZoneId.systemDefault()).format(dateFmt)

        private fun paintDateAxis(g2: Graphics2D, plotLeft: Int, plotRight: Int) {
            val n = series.commits.size
            if (n < 2) return
            val fm = g2.fontMetrics
            val labelW = fm.stringWidth("0000-00-00") + JBUI.scale(24)
            val ticks = ((plotRight - plotLeft) / labelW).coerceIn(1, 12)
            val minT = series.commits.first().epochSeconds
            val maxT = series.commits.last().epochSeconds
            g2.color = JBColor.GRAY
            for (k in 0..ticks) {
                val f = k.toDouble() / ticks
                val x = plotLeft + (plotRight - plotLeft) * f
                val text = if (xScale == HistoryXScale.TIME) {
                    Instant.ofEpochSecond(minT + ((maxT - minT) * f).toLong()).atZone(ZoneId.systemDefault())
                        .format(dateFmt)
                } else {
                    dateAt(Math.round(f * (n - 1)).toInt())
                }
                val tw = fm.stringWidth(text)
                val tx = (x - tw / 2).coerceIn(plotLeft.toDouble() - tw / 2, (plotRight - tw).toDouble() + tw / 2)
                g2.drawString(text, tx.toInt().coerceAtLeast(0), height - JBUI.scale(6))
            }
        }

        /** Vertical guide on the commit nearest the mouse, with a dot on every band boundary and the total. */
        private fun paintCrosshair(g2: Graphics2D) {
            val i = hoverIdx
            if (i < 0 || i >= nodeX.size) return
            g2.color = JBColor(Color(0, 0, 0, 70), Color(255, 255, 255, 80))
            g2.draw(Line2D.Double(nodeX[i], marginTop.toDouble(), nodeX[i], plotBottom().toDouble()))
            // Small dots where the guide crosses the top of each (non-empty) band.
            val br = 2.0
            var running = 0L
            val dot = Ellipse2D.Double()
            for ((_, child, _) in bands) {
                val v = child.values.getOrElse(i) { 0L }
                running += v
                if (v == 0L) continue
                val y = yAt(running)
                dot.setFrame(nodeX[i] - br - 1, y - br - 1, (br + 1) * 2, (br + 1) * 2)
                g2.color = JBColor.background()
                g2.fill(dot)
                dot.setFrame(nodeX[i] - br, y - br, br * 2, br * 2)
                g2.color = hashColor(child.name).darker()
                g2.fill(dot)
            }
            val r = nodeMarkerRadius + 1.5
            g2.color = JBColor.background()
            g2.fill(Ellipse2D.Double(nodeX[i] - r - 1, nodeY[i] - r - 1, (r + 1) * 2, (r + 1) * 2))
            g2.color = JBColor.foreground()
            g2.fill(Ellipse2D.Double(nodeX[i] - r, nodeY[i] - r, r * 2, r * 2))
        }

        /**
         * Commit node markers on the total line. Only markers inside the clip are painted, and
         * markers that land on the same pixel as the previous one are skipped — with long
         * histories there are far more commits than horizontal pixels.
         */
        private fun paintNodeMarkers(g2: Graphics2D) {
            val xs = nodeX
            val ys = nodeY
            // Markers are only useful once commits are spread out; otherwise they merge into a thick blob.
            if (!markersVisible()) return
            val clip = g2.clipBounds
            val start = if (clip != null) lowerBound(clip.x - nodeMarkerRadius - 1) else 0
            val endX = if (clip != null) clip.x + clip.width + nodeMarkerRadius + 1 else Double.MAX_VALUE
            g2.color = JBColor.foreground()
            val marker = Ellipse2D.Double()
            val size = nodeMarkerRadius * 2
            var lastPx = Int.MIN_VALUE
            var lastPy = Int.MIN_VALUE
            var i = start
            while (i < xs.size && xs[i] <= endX) {
                val px = xs[i].roundToInt()
                val py = ys[i].roundToInt()
                if (px != lastPx || py != lastPy) {
                    marker.setFrame(xs[i] - nodeMarkerRadius, ys[i] - nodeMarkerRadius, size, size)
                    g2.fill(marker)
                    lastPx = px
                    lastPy = py
                }
                i++
            }
        }
    }
}
