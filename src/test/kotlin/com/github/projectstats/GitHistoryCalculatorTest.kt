package com.github.projectstats

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Runs incremental history reads against a real throwaway git repository. */
class GitHistoryCalculatorTest {

    @TempDir
    lateinit var repo: File

    private val history = mutableListOf<HistoryCommit>()

    @BeforeEach
    fun initRepo() {
        git("init", "-q")
        git("checkout", "-q", "-b", "main")
        commit("a.txt", lines = 10)
        commit("b.txt", lines = 5)
        rescan()
    }

    @Test
    fun `rescan appends new commits`() {
        val before = history.toList()
        commit("c.txt", lines = 3)

        rescan()

        assertEquals(before, history.take(2))
        assertEquals(mainline(), history.map { it.sha })
        assertEquals(18, totalLines())
    }

    @Test
    fun `rescan without new commits changes nothing`() {
        val before = history.toList()

        rescan()

        assertEquals(before, history)
    }

    @Test
    fun `amended commit replaces the cached one`() {
        File(repo, "b.txt").writeText("x\n".repeat(7))
        git("add", "-A")
        git("commit", "-q", "--amend", "-m", "amended")

        rescan()

        assertEquals(mainline(), history.map { it.sha })
        assertEquals(17, totalLines())
    }

    @Test
    fun `switching to a shorter branch drops commits that are not on it`() {
        git("checkout", "-q", "-b", "old", "HEAD~1")

        rescan()

        assertEquals(mainline(), history.map { it.sha })
        assertEquals(10, totalLines())
    }

    @Test
    fun `commits cached on a feature branch are not counted again after it is merged`() {
        git("checkout", "-q", "-b", "feature")
        commit("feature.txt", lines = 20)
        rescan()
        git("checkout", "-q", "main")
        git("merge", "-q", "--no-ff", "-m", "merge", "feature")

        rescan()

        assertEquals(mainline(), history.map { it.sha })
        assertEquals(35, totalLines())
    }

    private fun rescan() =
        GitHistoryCalculator.readHistory(repo.path, history, null, AtomicBoolean(false)) {}

    private fun totalLines(): Long = history.sumOf { it.fileDeltas.values.sum() }

    private fun mainline(): List<String> = git("rev-list", "--first-parent", "--reverse", "HEAD").lines()

    private fun commit(file: String, lines: Int) {
        File(repo, file).writeText("x\n".repeat(lines))
        git("add", "-A")
        git("commit", "-q", "-m", file)
    }

    private fun git(vararg args: String): String {
        val builder = ProcessBuilder("git", *args).directory(repo).redirectErrorStream(true)
        // Keep the developer's own git config (signing, hooks, ...) out of the test.
        builder.environment().putAll(
            mapOf(
                "GIT_CONFIG_GLOBAL" to File(repo, ".git/no-global-config").path,
                "GIT_CONFIG_NOSYSTEM" to "1",
                "GIT_AUTHOR_NAME" to "test", "GIT_AUTHOR_EMAIL" to "test@example.com",
                "GIT_COMMITTER_NAME" to "test", "GIT_COMMITTER_EMAIL" to "test@example.com",
            )
        )
        val process = builder.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
        return output
    }
}
