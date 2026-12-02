package dev.t2u.media

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RedactionTest {
    private val signed = "https://rr1---sn-test.googlevideo.com/videoplayback?expire=1&sig=SECRET&ip=1.2.3.4"

    private fun result(head: String = "", tail: String = "") = GatewayResult(1, "", tail, 1, stderrHead = head)

    @Test
    fun redactUrlsKeepsSchemeAndHostAndDropsPathAndQuery() {
        assertEquals(
            "fetch https://rr1---sn-test.googlevideo.com/... failed",
            Resolver.redactUrls("fetch $signed failed"),
        )
    }

    @Test
    fun redactUrlsHandlesPlainHttpAndSeveralUrls() {
        assertEquals(
            "http://a.example/... and https://b.example/...",
            Resolver.redactUrls("http://a.example/x?y=1 and https://b.example/p/q"),
        )
    }

    @Test
    fun redactUrlsStopsAtAPipeSeparator() {
        assertEquals("https://a.example/...|next", Resolver.redactUrls("https://a.example/path|next"))
    }

    @Test
    fun redactUrlsLeavesTextWithoutAUrlAlone() {
        assertEquals("ERROR: Video unavailable", Resolver.redactUrls("ERROR: Video unavailable"))
    }

    @Test
    fun errorTailKeepsTheLastThreeNonBlankLinesJoinedAndRedacted() {
        val stderr = "one\n\ntwo\nthree\n  \nfour $signed\n"
        assertEquals(
            "two | three | four https://rr1---sn-test.googlevideo.com/...",
            Resolver.errorTail(stderr),
        )
    }

    @Test
    fun errorTailCutsAtSixHundredCharacters() {
        val tail = Resolver.errorTail("x".repeat(2000))
        assertEquals(600, tail.length)
    }

    @Test
    fun errorTailOfEmptyTextIsEmpty() {
        assertEquals("", Resolver.errorTail("  \n "))
    }

    @Test
    fun stepLinesKeepOnlyStepAndJsLinesAndDropTheId() {
        val id = "abcdefghijk"
        val head = """
            [debug] Command-line args: ['--secret']
            [youtube] $id: Downloading webpage
            [debug] JS runtimes: quickjs-ng 0.10.1
            [debug] [youtube] [jsc] Solving JS challenges
            [youtube] Extracting URL: $signed
        """.trimIndent()
        assertEquals(
            listOf(
                "[youtube] Downloading webpage",
                "[debug] JS runtimes: quickjs-ng 0.10.1",
                "[debug] [youtube] [jsc] Solving JS challenges",
                "[youtube] Extracting URL: https://rr1---sn-test.googlevideo.com/...",
            ),
            Resolver.stepLines(result(head = head), id),
        )
    }

    @Test
    fun stepLinesCollapseWhitespaceCutAtOneHundredSixtyAndDropDuplicates() {
        val id = "abcdefghijk"
        val head = "[youtube]   spaced    out\n[youtube] spaced out\n[youtube] " + "y".repeat(400)
        val steps = Resolver.stepLines(result(head = head), id)
        assertEquals(2, steps.size)
        assertEquals("[youtube] spaced out", steps[0])
        assertEquals(160, steps[1].length)
    }

    @Test
    fun stepLinesKeepAtMostTwentyFive() {
        val head = (1..40).joinToString("\n") { "[youtube] step $it" }
        val steps = Resolver.stepLines(result(head = head), "abcdefghijk")
        assertEquals(25, steps.size)
        assertEquals("[youtube] step 25", steps.last())
    }

    @Test
    fun stepLinesReadOnlyTheHeadNotTheTail() {
        assertTrue(Resolver.stepLines(result(tail = "[youtube] only in the tail"), "abcdefghijk").isEmpty())
    }

    @Test
    fun jsRuntimeLinePrefersTheHeadAndTrimsTheLine() {
        val line = Resolver.jsRuntimeLine(result(head = "x\n   [debug] JS runtimes: a  \n", tail = "JS runtimes: b"))
        assertEquals("[debug] JS runtimes: a", line)
    }

    @Test
    fun jsRuntimeLineFallsBackToTheTailAndCutsAtThreeHundred() {
        val line = Resolver.jsRuntimeLine(result(head = "nothing", tail = "JS runtimes: " + "z".repeat(500)))
        assertEquals(300, line?.length)
        assertTrue(line!!.startsWith("JS runtimes: "))
    }

    @Test
    fun jsRuntimeLineIsNullWhenNeitherHasOne() {
        assertNull(Resolver.jsRuntimeLine(result(head = "a", tail = "b")))
        assertFalse(Resolver.jsRuntimeLine(result(head = "JS runtimes: q")) == null)
    }
}
