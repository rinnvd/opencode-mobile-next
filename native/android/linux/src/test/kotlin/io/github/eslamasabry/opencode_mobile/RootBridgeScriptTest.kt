package io.github.eslamasabry.opencode_mobile

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootBridgeScriptTest {
    @get:Rule val temp = TemporaryFolder()

    private data class Run(val code: Int, val out: String, val err: String)

    private fun run(vararg command: String, timeoutSeconds: Long = 10): Run {
        val out = temp.newFile()
        val err = temp.newFile()
        val process =
            ProcessBuilder(*command)
                .redirectOutput(out)
                .redirectError(err)
                .start()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("timed out: ${command.joinToString(" ")}")
        }
        return Run(process.exitValue(), out.readText(), err.readText())
    }

    private fun awaitFile(file: File, timeoutSeconds: Long = 5) {
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000
        while (!file.isFile) {
            if (System.currentTimeMillis() > deadline) fail("missing ${file.path}")
            Thread.sleep(50)
        }
    }

    @Test
    fun `ocsu keeps arguments, stdout, stderr and exit code`() {
        val spool = temp.newFolder("spool")
        File(spool, "results").mkdirs()
        File(spool, "requests").mkdirs()
        File(spool, "watch.alive").writeText("${System.currentTimeMillis() / 1000}\n")
        val client = File(temp.root, "ocsu").apply {
            writeText(RootBridge.clientScript(spool.absolutePath))
        }
        val helper = File(temp.root, "helper.sh").apply {
            writeText(
                RootBridge.helperScript(
                    spool.absolutePath,
                    ProcessHandle.current().pid(),
                    "/bin/sh",
                ),
            )
        }
        val helperProcess =
            ProcessBuilder("/bin/sh", helper.absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(File(temp.root, "helper.log"))
                .start()
        try {
            awaitFile(File(spool, "helper.alive"))
            val result =
                run(
                    "/bin/sh",
                    client.absolutePath,
                    "sh",
                    "-c",
                    "printf '%s|' \"\$1\" \"\$2\" \"\$3\"; echo err >&2; exit 7",
                    "x",
                    "a b",
                    "c'd\$HOME",
                    "line1\nline2",
                )
            assertEquals(result.err, 7, result.code)
            assertEquals("a b|c'd\$HOME|line1\nline2|", result.out)
            assertTrue(result.err.contains("err"))
        } finally {
            helperProcess.destroyForcibly()
            helperProcess.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `ocsu exits one when unavailable marker exists`() {
        val spool = temp.newFolder("spool")
        File(spool, "results").mkdirs()
        File(spool, "requests").mkdirs()
        File(spool, "unavailable").writeText("root denied\n")
        val client = File(temp.root, "ocsu").apply {
            writeText(RootBridge.clientScript(spool.absolutePath))
        }
        val result = run("/bin/sh", client.absolutePath, "id")
        assertEquals(1, result.code)
        assertTrue(result.err.contains("root denied"))
    }

    @Test
    fun `ocsu exits one when helper heartbeat is stale`() {
        val spool = temp.newFolder("spool")
        File(spool, "results").mkdirs()
        File(spool, "requests").mkdirs()
        val now = System.currentTimeMillis() / 1000
        File(spool, "watch.alive").writeText("$now\n")
        File(spool, "helper.alive").writeText("${now - 10}\n")
        val client = File(temp.root, "ocsu").apply {
            writeText(RootBridge.clientScript(spool.absolutePath))
        }
        val result = run("/bin/sh", client.absolutePath, "id")
        assertEquals(1, result.code)
        assertTrue(result.err, result.err.contains("root helper stopped"))
    }

    @Test
    fun `client and helper quote the spool path and helper command`() {
        assertEquals("'/data/a'\"'\"'b'", RootBridge.shQuote("/data/a'b"))
        assertEquals(
            "'/system/bin/sh' '/x/helper.sh'",
            RootBridge.helperCommand(File("/x/helper.sh"), "/system/bin/sh"),
        )
    }
}
