package com.github.projectstats

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

class GitIgnoredFilesTest {

    @TempDir
    lateinit var tmp: File

    private fun write(relative: String, text: String = "x\n") {
        val f = File(tmp, relative)
        f.parentFile.mkdirs()
        f.writeText(text)
    }

    private fun path(relative: String) = tmp.absolutePath.replace('\\', '/') + "/" + relative

    private fun gitInit(): Boolean = try {
        val p = ProcessBuilder("git", "init", "-q", tmp.absolutePath)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (_: Exception) {
        false
    }

    @Test
    fun `files matched by gitignore are reported, including everything under an ignored directory`() {
        assumeTrue(gitInit(), "git is not available")
        write(".gitignore", ".agent-work/\n*.log\n")
        write("src/Main.kt")
        write("src/build.log")
        write(".agent-work/notes.md")
        write(".agent-work/deep/nested/dump.txt")

        val matcher = GitIgnoredFiles.load(listOf(tmp.absolutePath.replace('\\', '/')))

        assertTrue(matcher.isIgnored(path(".agent-work/notes.md")))
        assertTrue(matcher.isIgnored(path(".agent-work/deep/nested/dump.txt")))
        assertTrue(matcher.isIgnored(path("src/build.log")))
        assertFalse(matcher.isIgnored(path("src/Main.kt")))
        assertFalse(matcher.isIgnored(path(".gitignore")))
        // A sibling whose name merely starts with an ignored directory's name is not ignored.
        assertFalse(matcher.isIgnored(path(".agent-work-other/notes.md")))
    }

    @Test
    fun `a directory that is not a git repository reports nothing`() {
        write("a.log")
        val problems = ArrayList<String>()
        val matcher = GitIgnoredFiles.load(listOf(tmp.absolutePath.replace('\\', '/')), onProblem = { problems += it })
        assertFalse(matcher.isIgnored(path("a.log")))
        assertEquals(1, problems.size)
    }
}
