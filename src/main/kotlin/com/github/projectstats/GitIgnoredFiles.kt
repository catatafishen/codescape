package com.github.projectstats

import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Finds the files Git ignores by asking Git itself, once per repository root.
 *
 * The IDE's `ChangeListManager` is not enough on its own: it only knows about files under the
 * project's configured VCS roots (so a content root that lives in another repository is never
 * reported as ignored), and it answers "not ignored" for everything until the IDE has finished
 * loading the VCS status after the project is opened.
 *
 * Fails gracefully when `git` is missing or errors — nothing is reported as ignored for that root.
 * Deliberately free of IntelliJ platform classes so it can be unit-tested on a plain JVM.
 */
object GitIgnoredFiles {

    private const val PROCESS_TIMEOUT_SECONDS = 60L

    /** Answers whether an absolute, `/`-separated path is ignored. Immutable, safe to share across threads. */
    class Matcher internal constructor(
        private val ignoredFiles: Set<String>,
        private val ignoredDirs: Set<String>,
    ) {
        fun isIgnored(absolutePath: String): Boolean {
            if (ignoredFiles.isEmpty() && ignoredDirs.isEmpty()) return false
            if (absolutePath in ignoredFiles) return true
            // Git reports a fully ignored directory as one entry, so check every ancestor.
            var end = absolutePath.lastIndexOf('/')
            while (end > 0) {
                if (absolutePath.substring(0, end) in ignoredDirs) return true
                end = absolutePath.lastIndexOf('/', end - 1)
            }
            return false
        }
    }

    /**
     * [repoRoots] are absolute, `/`-separated repository root paths. [checkCanceled] is called
     * between repositories and may throw to abort; [onProblem] receives a message for each
     * repository that could not be read.
     */
    fun load(
        repoRoots: List<String>,
        checkCanceled: () -> Unit = {},
        onProblem: (String) -> Unit = {},
    ): Matcher {
        val files = HashSet<String>()
        val dirs = HashSet<String>()
        for (root in repoRoots) {
            checkCanceled()
            try {
                readIgnored(root, files, dirs, onProblem)
            } catch (e: IOException) {
                onProblem("git ls-files failed for $root: ${e.message}")
            }
        }
        return Matcher(files, dirs)
    }

    private fun readIgnored(
        repoRoot: String,
        files: MutableSet<String>,
        dirs: MutableSet<String>,
        onProblem: (String) -> Unit,
    ) {
        val pb = ProcessBuilder(
            "git",
            "-C", repoRoot,
            "ls-files",
            "--others", "--ignored", "--exclude-standard",
            // One entry per fully ignored directory instead of every file inside it.
            "--directory",
            "-z",
        )
        // stderr is never read; discard it so a chatty git can't fill the pipe buffer and block.
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        val proc = pb.start()
        try {
            val output = proc.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
            if (!proc.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                onProblem("git ls-files timed out for $repoRoot after ${PROCESS_TIMEOUT_SECONDS}s")
                return
            }
            if (proc.exitValue() != 0) {
                onProblem("git ls-files exited with ${proc.exitValue()} for $repoRoot")
                return
            }
            for (entry in output.split('\u0000')) {
                if (entry.isEmpty()) continue
                if (entry.endsWith('/')) dirs += "$repoRoot/${entry.trimEnd('/')}" else files += "$repoRoot/$entry"
            }
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }
}
