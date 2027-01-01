package com.github.projectstats

import com.github.projectstats.GitHistoryCalculator.BATCH_SIZE
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Computes project size-over-time by walking `git log --first-parent --numstat` per discovered
 * git root and reconstructing per-commit net line deltas (added - deleted per touched file).
 *
 * `--first-parent` follows only the mainline (skips side-branch commits merged in), so a merge
 * doesn't double-count lines that already landed via the branch being merged. Rename detection is
 * explicitly disabled (`--no-renames`, since git log enables it by default): a move is recorded
 * as a delete + an add, so the old directory shrinks and the new one grows. With detection on,
 * pure renames have a net of 0 and would leave the old directory's size stuck forever.
 *
 * Results are cached on disk (see [GitHistoryCache]) so repeat invocations only read commits the
 * cache is missing. After an amend, rebase or branch switch, the cached commits that are still on
 * the mainline are kept and only the rest is re-read.
 */
object GitHistoryCalculator {

    /** A getter, not a field, so unit tests can load this class without the IntelliJ platform on the classpath. */
    private val LOG get() = Logger.getInstance(GitHistoryCalculator::class.java)
    private const val PROCESS_TIMEOUT_SECONDS = 600L

    /** Offer an in-progress batch to [onBatch] after this many newly-parsed commits (subject to rate limiting). */
    private const val BATCH_SIZE = 100

    /** Minimum wall-clock gap between two progress batches. */
    private const val MIN_BATCH_INTERVAL_NANOS = 250_000_000L

    /** Marks the start of a commit header line in the `git log` output (never appears in file paths). */
    private const val HEADER_MARKER = '\u0001'

    /**
     * @param stopRequested polled between commits; when set, the scan stops early (its git
     *   subprocess is killed) but everything parsed so far is still cached and returned — a
     *   pause, not a discard. The next call resumes from the last fully-parsed commit.
     * @param onBatch invoked on this (background) thread at most every [BATCH_SIZE] newly-parsed
     *   commits (rate-limited by time), and once more at the end, with the full merged+sorted commit list accumulated so far
     *   across all repo roots — lets the UI render progressively during a long scan.
     */
    fun compute(
        project: Project,
        indicator: ProgressIndicator?,
        stopRequested: AtomicBoolean,
        onBatch: (List<HistoryCommit>) -> Unit,
    ): List<HistoryCommit> {
        val roots = discoverGitRoots(project)
        if (roots.isEmpty()) return emptyList()

        val perRoot = LinkedHashMap<String, MutableList<HistoryCommit>>()
        for (root in roots) perRoot[root] = GitHistoryCache.load(root)?.toMutableList() ?: mutableListOf()

        fun merged(): List<HistoryCommit> = perRoot.values.flatten().sortedBy { it.epochSeconds }

        // Each progress batch re-merges (and the consumer re-aggregates) the whole history so far,
        // so its cost grows with the number of commits. Rate-limit by wall-clock time, and back off
        // further when a batch itself is slow, to keep total progress-reporting overhead bounded
        // instead of quadratic in history length.
        var nextBatchAtNanos = 0L
        val throttledBatch = {
            val started = System.nanoTime()
            if (started >= nextBatchAtNanos) {
                onBatch(merged())
                val finished = System.nanoTime()
                nextBatchAtNanos = finished + maxOf(MIN_BATCH_INTERVAL_NANOS, (finished - started) * 4)
            }
        }

        for (root in roots) {
            if (stopRequested.get()) break
            indicator?.text2 = "Reading commit history for $root"
            val accum = perRoot.getValue(root)
            val sizeBefore = accum.size
            val lastShaBefore = accum.lastOrNull()?.sha
            try {
                readHistory(root, accum, indicator, stopRequested, throttledBatch)
            } catch (e: Throwable) {
                if (e is InterruptedException || e is ProcessCanceledException) throw e
                LOG.info("git log --numstat failed for $root: ${e.message}")
            } finally {
                // Don't re-serialize the whole history when the scan found nothing new.
                if (accum.size != sizeBefore || accum.lastOrNull()?.sha != lastShaBefore) {
                    GitHistoryCache.save(root, accum)
                }
            }
        }
        val result = merged()
        onBatch(result)
        return result
    }

    private fun discoverGitRoots(project: Project): List<String> {
        val rootManager = ProjectRootManager.getInstance(project)
        val candidates = LinkedHashSet<String>()
        project.basePath?.let { candidates += it }
        for (cr in rootManager.contentRoots) candidates += cr.path
        val roots = LinkedHashSet<String>()
        for (c in candidates) findGitRoot(c)?.let { roots += it }
        return roots.toList()
    }

    private fun findGitRoot(startPath: String): String? {
        var dir: File? = File(startPath)
        while (dir != null) {
            if (File(dir, ".git").exists()) return dir.absolutePath.replace('\\', '/')
            dir = dir.parentFile
        }
        return null
    }

    /**
     * Brings [accum] (oldest to newest) in line with the current mainline: drops cached commits that
     * are no longer on it, then appends the missing ones.
     */
    internal fun readHistory(
        repoRoot: String,
        accum: MutableList<HistoryCommit>,
        indicator: ProgressIndicator?,
        stopRequested: AtomicBoolean,
        onBatch: () -> Unit,
    ) {
        val mainline = readMainline(repoRoot) ?: return
        // Comparing against the mainline itself, not just "is the last cached commit an ancestor of
        // HEAD": a merged side branch is an ancestor too, and keeping its commits would count its
        // lines twice (once per commit, once in the merge).
        var keep = 0
        while (keep < accum.size && keep < mainline.size && accum[keep].sha == mainline[keep]) keep++
        accum.subList(keep, accum.size).clear()
        if (keep == mainline.size) return

        val head = mainline.last()
        val range = if (keep > 0) "${mainline[keep - 1]}..$head" else head
        val proc = startGitLog(repoRoot, range) ?: return
        parseInto(proc, repoRoot, accum, indicator, stopRequested, onBatch)
    }

    /** SHAs of HEAD's first-parent chain, oldest first, or null if git couldn't list them. */
    private fun readMainline(repoRoot: String): List<String>? {
        return try {
            val proc = ProcessBuilder("git", "-C", repoRoot, "rev-list", "--first-parent", "--reverse", "HEAD")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            try {
                val shas = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
                shas.takeIf { proc.waitFor(10, TimeUnit.SECONDS) && proc.exitValue() == 0 }
            } finally {
                if (proc.isAlive) proc.destroyForcibly()
            }
        } catch (e: IOException) {
            LOG.info("Could not list mainline commits for $repoRoot: ${e.message}")
            null
        }
    }

    private fun startGitLog(repoRoot: String, range: String): Process? {
        val pb = ProcessBuilder(
            "git",
            "-c", "core.quotePath=false",
            "-C", repoRoot,
            "log",
            "--first-parent",
            "--reverse",
            "--numstat",
            "--no-renames",
            "--pretty=format:$HEADER_MARKER%H %ct",
            range,
        )
        // stderr is never read; discard it so a chatty git can't fill the pipe buffer and block.
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        return try {
            pb.start()
        } catch (e: IOException) {
            LOG.info("Could not start git for $repoRoot: ${e.message}")
            null
        }
    }

    private fun parseInto(
        proc: Process,
        repoRoot: String,
        accum: MutableList<HistoryCommit>,
        indicator: ProgressIndicator?,
        stopRequested: AtomicBoolean,
        onBatch: () -> Unit,
    ) {
        try {
            var reachedEnd = false
            var stopped = false
            proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                var sha: String? = null
                var epoch = 0L
                var deltas: LinkedHashMap<String, Long>? = null
                var sinceLastBatch = 0
                var lines = 0
                val pathPool = HashMap<String, String>()

                fun flush() {
                    val s = sha ?: return
                    accum += HistoryCommit(s, epoch, deltas?.toMap() ?: emptyMap(), repoRoot)
                    sha = null
                    deltas = null
                    if (++sinceLastBatch >= BATCH_SIZE) {
                        sinceLastBatch = 0
                        onBatch()
                    }
                }

                while (true) {
                    if (stopRequested.get()) {
                        stopped = true
                        break
                    }
                    val line = reader.readLine()
                    if (line == null) {
                        reachedEnd = true
                        break
                    }
                    if (line.startsWith(HEADER_MARKER)) {
                        flush()
                        val header = line.substring(1)
                        val sp = header.indexOf(' ')
                        sha = if (sp > 0) header.substring(0, sp) else header
                        epoch = if (sp > 0) header.substring(sp + 1).trim().toLongOrNull() ?: 0L else 0L
                        deltas = LinkedHashMap()
                    } else if (line.isNotEmpty()) {
                        val tab1 = line.indexOf('\t')
                        val tab2 = if (tab1 >= 0) line.indexOf('\t', tab1 + 1) else -1
                        if (tab1 > 0 && tab2 > tab1) {
                            val added = line.substring(0, tab1).toLongOrNull()
                            val removed = line.substring(tab1 + 1, tab2).toLongOrNull()
                            // "-\t-\tpath" marks a binary file; added/removed parse to null and are skipped.
                            if (added != null && removed != null) {
                                // The same path recurs in many commits — share one String instance.
                                val rawPath = line.substring(tab2 + 1)
                                val path = pathPool.getOrPut(rawPath) { rawPath }
                                val net = added - removed
                                if (net != 0L) deltas?.merge(path, net, Long::plus)
                            }
                        }
                    }
                    if (++lines and 0x3FFF == 0) indicator?.checkCanceled()
                }
                if (reachedEnd) flush()
            }
            if (stopped) {
                proc.destroyForcibly()
            } else if (!proc.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                LOG.info("git log timed out for $repoRoot after ${PROCESS_TIMEOUT_SECONDS}s")
            }
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }
}
