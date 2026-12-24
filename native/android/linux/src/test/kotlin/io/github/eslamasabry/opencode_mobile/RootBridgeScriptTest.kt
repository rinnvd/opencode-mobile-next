package io.github.eslamasabry.opencode_mobile

import java.io.File
import java.io.IOException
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

    private fun bridge(
        rootfs: File,
        privateDir: File,
        spool: File,
        startSu: (String, File) -> Process,
    ) = RootBridge(
        rootfs = rootfs,
        privateDir = privateDir,
        appPid = ProcessHandle.current().pid(),
        startSu = startSu,
        hostShell = "/bin/sh",
        guestSpool = spool.absolutePath,
        hostSpool = spool,
    )

    private fun fakeSu(privateDir: File): (String, File) -> Process = { _, log ->
        ProcessBuilder("/bin/sh", File(privateDir, "ocsu-helper.sh").absolutePath)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .start()
    }

    @Test
    fun `prepare installs ocsu and watcher runs a fake su helper on first request`() {
        val rootfs = temp.newFolder("rootfs")
        val privateDir = temp.newFolder("private")
        val spool = File(rootfs, "run/ocsu")
        val bridge = bridge(rootfs, privateDir, spool, fakeSu(privateDir))
        bridge.prepare()
        try {
            val client = File(rootfs, "usr/local/bin/ocsu")
            assertTrue(client.canExecute())
            assertTrue(File(spool, "requests").isDirectory)
            val result = run("/bin/sh", client.absolutePath, "echo", "hello root")
            assertEquals(result.err, 0, result.code)
            assertEquals("hello root\n", result.out)
        } finally {
            bridge.stop()
        }
        assertTrue(!File(spool, "helper.alive").exists())
    }

    @Test
    fun `a denied su writes unavailable and the waiting client exits one`() {
        val rootfs = temp.newFolder("rootfs")
        val privateDir = temp.newFolder("private")
        val spool = File(rootfs, "run/ocsu")
        val bridge =
            bridge(rootfs, privateDir, spool) { _, _ ->
                ProcessBuilder("/bin/sh", "-c", "exit 1").start()
            }
        bridge.prepare()
        try {
            val result = run("/bin/sh", File(rootfs, "usr/local/bin/ocsu").absolutePath, "id")
            assertEquals(1, result.code)
            assertTrue(result.err, result.err.contains("root access"))
        } finally {
            bridge.stop()
        }
    }

    @Test
    fun `a missing su writes an actionable KernelSU message and the waiting client exits one`() {
        val rootfs = temp.newFolder("rootfs")
        val privateDir = temp.newFolder("private")
        val spool = File(rootfs, "run/ocsu")
        val bridge =
            bridge(rootfs, privateDir, spool) { _, _ ->
                throw IOException("no /system/bin/su")
            }
        bridge.prepare()
        try {
            val result = run("/bin/sh", File(rootfs, "usr/local/bin/ocsu").absolutePath, "id")
            assertEquals(1, result.code)
            assertTrue(result.err, result.err.contains("root access"))
            assertTrue(result.err, result.err.contains("KernelSU"))
            assertTrue(result.err, result.err.contains("Superuser"))
        } finally {
            bridge.stop()
        }
    }

    @Test
    fun `su start falls back only when a candidate throws IOException`() {
        val log = temp.newFile()
        val process =
            startSuWithFallback(
                "echo fallback-ok",
                log,
                listOf(File(temp.root, "missing-su").absolutePath, "/bin/sh"),
            )
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
            assertTrue(log.readText(), log.readText().contains("fallback-ok"))
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `su start throws when every candidate is missing`() {
        val log = temp.newFile()
        try {
            startSuWithFallback(
                "true",
                log,
                listOf(File(temp.root, "missing-a").absolutePath, File(temp.root, "missing-b").absolutePath),
            )
            fail("expected IOException")
        } catch (_: IOException) {
            // Expected: the watcher turns this into the KernelSU permission message.
        }
    }

    @Test
    fun `two requests sent close together both finish`() {
        val rootfs = temp.newFolder("rootfs")
        val privateDir = temp.newFolder("private")
        val spool = File(rootfs, "run/ocsu")
        val bridge = bridge(rootfs, privateDir, spool, fakeSu(privateDir))
        bridge.prepare()
        try {
            val client = File(rootfs, "usr/local/bin/ocsu").absolutePath
            val out1 = temp.newFile()
            val err1 = temp.newFile()
            val out2 = temp.newFile()
            val err2 = temp.newFile()
            val p1 =
                ProcessBuilder("/bin/sh", client, "sh", "-c", "sleep 0.5; echo one")
                    .redirectOutput(out1)
                    .redirectError(err1)
                    .start()
            Thread.sleep(150)
            val p2 =
                ProcessBuilder("/bin/sh", client, "echo", "two")
                    .redirectOutput(out2)
                    .redirectError(err2)
                    .start()
            assertTrue(p1.waitFor(10, TimeUnit.SECONDS))
            assertTrue(p2.waitFor(10, TimeUnit.SECONDS))
            assertEquals(err1.readText(), 0, p1.exitValue())
            assertEquals("one\n", out1.readText())
            assertEquals(err2.readText(), 0, p2.exitValue())
            assertEquals("two\n", out2.readText())
        } finally {
            bridge.stop()
        }
    }

    @Test
    fun `stop cancels a running root command and releases the waiting client`() {
        val rootfs = temp.newFolder("rootfs")
        val privateDir = temp.newFolder("private")
        val spool = File(rootfs, "run/ocsu")
        val bridge = bridge(rootfs, privateDir, spool, fakeSu(privateDir))
        bridge.prepare()
        try {
            val out = temp.newFile()
            val err = temp.newFile()
            val waiting =
                ProcessBuilder(
                    "/bin/sh",
                    File(rootfs, "usr/local/bin/ocsu").absolutePath,
                    "sleep",
                    "5",
                )
                    .redirectOutput(out)
                    .redirectError(err)
                    .start()
            awaitFile(File(spool, "helper.alive"))
            Thread.sleep(300)
            bridge.stop()
            assertTrue(waiting.waitFor(10, TimeUnit.SECONDS))
            assertEquals(1, waiting.exitValue())
            assertTrue(err.readText().isNotEmpty())
            assertTrue(!File(spool, "helper.alive").exists())
        } finally {
            bridge.stop()
        }
    }

    @Test
    fun `output streams before the command finishes`() {
        val rootfs = temp.newFolder("rootfs")
        val privateDir = temp.newFolder("private")
        val spool = File(rootfs, "run/ocsu")
        val bridge = bridge(rootfs, privateDir, spool, fakeSu(privateDir))
        bridge.prepare()
        try {
            val out = temp.newFile()
            val process =
                ProcessBuilder(
                    "/bin/sh",
                    File(rootfs, "usr/local/bin/ocsu").absolutePath,
                    "sh",
                    "-c",
                    "echo first; sleep 3; echo second",
                )
                    .redirectOutput(out)
                    .redirectError(temp.newFile())
                    .start()
            val deadline = System.currentTimeMillis() + 2000
            var seen = false
            while (System.currentTimeMillis() < deadline && !seen) {
                seen = out.readText().contains("first")
                if (!seen) Thread.sleep(50)
            }
            assertTrue("first line must arrive before the command ends", seen)
            assertTrue("still running while it streams", process.isAlive)
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
            assertEquals("first\nsecond\n", out.readText())
        } finally {
            bridge.stop()
        }
    }

    @Test
    fun `two requests run at the same time`() {
        val rootfs = temp.newFolder("rootfs")
        val privateDir = temp.newFolder("private")
        val spool = File(rootfs, "run/ocsu")
        val bridge = bridge(rootfs, privateDir, spool, fakeSu(privateDir))
        bridge.prepare()
        try {
            val client = File(rootfs, "usr/local/bin/ocsu").absolutePath
            val started1 = File(temp.root, "started1")
            val started2 = File(temp.root, "started2")
            val gate = File(temp.root, "gate")
            val out1 = temp.newFile()
            val out2 = temp.newFile()
            fun commandFor(started: File): Array<String> {
                val marker = RootBridge.shQuote(started.path)
                val gatePath = RootBridge.shQuote(gate.path)
                return arrayOf(
                    "sh",
                    "-c",
                    "touch $marker; while [ ! -f $gatePath ]; do sleep 0.05; done; echo done",
                )
            }
            val p1 =
                ProcessBuilder("/bin/sh", client, *commandFor(started1))
                    .redirectOutput(out1)
                    .redirectError(temp.newFile())
                    .start()
            val p2 =
                ProcessBuilder("/bin/sh", client, *commandFor(started2))
                    .redirectOutput(out2)
                    .redirectError(temp.newFile())
                    .start()
            val deadline = System.currentTimeMillis() + 5000
            while ((!started1.isFile || !started2.isFile) && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertTrue("both requests must start before either finishes", started1.isFile && started2.isFile)
            gate.writeText("go\n")
            assertTrue(p1.waitFor(10, TimeUnit.SECONDS))
            assertTrue(p2.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, p1.exitValue())
            assertEquals(0, p2.exitValue())
            assertEquals("done\n", out1.readText())
            assertEquals("done\n", out2.readText())
        } finally {
            bridge.stop()
        }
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
