package io.github.eslamasabry.oc.engine.integrations.catalog

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Runs the real embedded Python writer of [ProviderModelsScript] against a temporary settings tree, replacing only
 * the host identity (uid 0 and root-owned folders, as proot reports them) the same way `CustomProviderScriptTest` does.
 */
class ProviderModelsScriptTest {
    private val root: File = Files.createTempDirectory("provider-models-").toFile().canonicalFile
    private val config = File(root, "config")
    private val cards = File(root, "cards")
    private val file = File(config, "opencode.json")

    @AfterTest
    fun clean() {
        root.deleteRecursively()
    }

    private fun program(): String {
        val script = ProviderModelsScript.script()
        val start = script.indexOf("-c '") + "-c '".length
        return script.substring(start, script.indexOf("' '", start))
    }

    private fun harness(foreign: String = ""): String =
        program()
            .replaceFirst(
                "try: code = main()",
                """
FOREIGN = ${JsonPrimitive(foreign)}
import os as _os
_os.getuid = lambda: 0
_real = _os.lstat
def _lstat(path, *args, **kwargs):
    info = _real(path, *args, **kwargs)
    values = list(info)
    values[4] = 1000 if str(path) == FOREIGN else 0
    values[0] &= ~0o022
    return _os.stat_result(values)
_os.lstat = _lstat
try: code = main()""",
            )

    private fun start(input: String, foreign: String): Process =
        ProcessBuilder("/usr/bin/python3", "-I", "-c", harness(foreign), config.path, cards.path, "0")
            .directory(root)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .also { process -> process.outputStream.use { it.write(input.encodeToByteArray()) } }

    private fun runCaptured(input: String, foreign: String = ""): Pair<Int, String> {
        val process = start(input, foreign)
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "the writer did not finish" }
        return process.exitValue() to output
    }

    private fun run(input: String, foreign: String = ""): Int = runCaptured(input, foreign).first

    private fun <T> holding(lock: File, block: () -> T): T {
        val holder =
            ProcessBuilder(
                    "/usr/bin/python3",
                    "-I",
                    "-c",
                    "import fcntl, os, sys, time\n" +
                        "fd = os.open(sys.argv[1], os.O_RDWR | os.O_CREAT, 0o600)\n" +
                        "fcntl.flock(fd, fcntl.LOCK_EX)\n" +
                        "print(\"held\", flush=True)\n" +
                        "time.sleep(60)\n",
                    lock.path,
                )
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        try {
            check(holder.inputStream.bufferedReader().readLine() == "held") { "the lock was not taken" }
            return block()
        } finally {
            holder.destroyForcibly()
            holder.waitFor(10, TimeUnit.SECONDS)
        }
    }

    private fun json(): JsonObject =
        Json.parseToJsonElement(file.readText().replace(Regex("""(?m)^\s*//.*$"""), "")).jsonObject

    private fun models(id: String = "box"): JsonObject =
        json().getValue("providers").jsonObject.getValue(id).jsonObject.getValue("models").jsonObject

    @Test
    fun `set keeps comments and every unrelated byte and patches only the models member`() {
        config.mkdirs()
        file.writeText(
            """{
  // my hand comment
  "keep": 42,
  "providers": {
    "box": { "name": "Box", "settings": { "baseURL": "https://llm.example.com/v1" }, "models": { "old": {} } },
    "other": { "name": "Other" }
  }
}
"""
        )
        assertEquals(0, run(ProviderModelsScript.setInput("box", listOf("m1", "m2"))))
        val text = file.readText()
        assertTrue("// my hand comment" in text, "comments survive")
        assertTrue("\"name\": \"Box\"" in text, "other provider fields survive")
        assertTrue("\"other\": { \"name\": \"Other\" }" in text, "other providers survive")
        assertEquals(setOf("m1", "m2"), models().keys)
        assertEquals("https://llm.example.com/v1", json().getValue("providers").jsonObject.getValue("box").jsonObject.getValue("settings").jsonObject.getValue("baseURL").toString().trim('"'))
    }

    @Test
    fun `set creates a missing file and a missing provider entry`() {
        config.mkdirs()
        assertEquals(0, run(ProviderModelsScript.setInput("box", listOf("m1"))))
        assertEquals(setOf("m1"), models().keys)
        file.writeText("""{"providers":{"other":{"name":"Other"}}}""")
        assertEquals(0, run(ProviderModelsScript.setInput("new-box", listOf("m1", "m2"))))
        assertEquals(setOf("m1", "m2"), models("new-box").keys)
        assertEquals("Other", json().getValue("providers").jsonObject.getValue("other").jsonObject.getValue("name").toString().trim('"'))
    }

    @Test
    fun `set adds models to an existing entry without touching its other fields`() {
        config.mkdirs()
        file.writeText("""{"providers":{"openai":{"name":"OpenAI","package":"aisdk:@ai-sdk/openai"}}}""")
        assertEquals(0, run(ProviderModelsScript.setInput("openai", listOf("gpt-a"))))
        val entry = json().getValue("providers").jsonObject.getValue("openai").jsonObject
        assertEquals(setOf("name", "package", "models"), entry.keys)
        assertEquals(setOf("gpt-a"), entry.getValue("models").jsonObject.keys)
    }

    @Test
    fun `set rejects invalid, empty and too many model ids without touching the file`() {
        config.mkdirs()
        val before = """{"providers":{"box":{"models":{"old":{}}}}}"""
        file.writeText(before)
        assertEquals(ProviderModelsWrite.Failed.code, run(ProviderModelsScript.setInput("box", emptyList())))
        assertEquals(ProviderModelsWrite.Failed.code, run(ProviderModelsScript.setInput("box", listOf("a b"))))
        assertEquals(ProviderModelsWrite.Failed.code, run(ProviderModelsScript.setInput("box", listOf("a#b"))))
        assertEquals(ProviderModelsWrite.Failed.code, run(ProviderModelsScript.setInput("box", listOf("a", "a"))))
        assertEquals(
            ProviderModelsWrite.Failed.code,
            run(ProviderModelsScript.setInput("box", (1..(MAX_MANAGED_MODELS + 1)).map { "m$it" })),
        )
        assertEquals(ProviderModelsWrite.Failed.code, run("""{"op":"set","id":"Bad Id","models":["m"]}"""))
        assertEquals(before, file.readText())
    }

    @Test
    fun `set accepts more ids than the discovery fetch cap`() {
        config.mkdirs()
        val ids = (1..(MAX_DISCOVERY_MODELS + 4)).map { "m$it" }
        assertEquals(0, run(ProviderModelsScript.setInput("box", ids)))
        val entry = Json.parseToJsonElement(file.readText()).jsonObject["providers"]!!.jsonObject["box"]!!.jsonObject
        assertEquals(ids.toSet(), entry.getValue("models").jsonObject.keys)
    }

    @Test
    fun `read reports the entry existence and prior models and never prints other fields`() {
        config.mkdirs()
        file.writeText(
            """{"providers":{"box":{"name":"Box","settings":{"baseURL":"http://x","apiKey":"inline-secret"},"models":{"m1":{"options":{"a":1}}}}}}"""
        )
        val (code, output) = runCaptured(ProviderModelsScript.readInput("box"))
        assertEquals(0, code)
        assertFalse("inline-secret" in output, "other fields are never printed")
        val parsed = parsePriorModelsRead(output.trim())!!
        assertTrue(parsed.exists)
        assertTrue(parsed.hasModels)
        assertEquals("""{"m1":{"options":{"a":1}}}""", parsed.modelsJson)
        val (noneCode, noneOutput) = runCaptured(ProviderModelsScript.readInput("absent"))
        assertEquals(0, noneCode)
        val none = parsePriorModelsRead(noneOutput.trim())!!
        assertFalse(none.exists)
        assertFalse(none.hasModels)
    }

    @Test
    fun `restore removes the models member when the provider existed without models`() {
        config.mkdirs()
        file.writeText("""{"providers":{"box":{"name":"Box","models":{"m1":{}}}}}""")
        val input =
            ProviderModelsScript.restoreInput(
                "box",
                expect = listOf("m1"),
                existed = true,
                hadModels = false,
                modelsJson = null,
            )
        assertEquals(0, run(input))
        val entry = json().getValue("providers").jsonObject.getValue("box").jsonObject
        assertEquals(setOf("name"), entry.keys)
    }

    @Test
    fun `restore puts back the exact prior models object when there was one`() {
        config.mkdirs()
        file.writeText("""{"providers":{"box":{"name":"Box","models":{"m1":{}}}}}""")
        val prior = """{"old":{"options":{"reasoning":true}}}"""
        val input =
            ProviderModelsScript.restoreInput(
                "box",
                expect = listOf("m1"),
                existed = true,
                hadModels = true,
                modelsJson = prior,
            )
        assertEquals(0, run(input))
        assertEquals(
            """{"reasoning":true}""",
            json().getValue("providers").jsonObject.getValue("box").jsonObject
                .getValue("models").jsonObject.getValue("old").jsonObject.getValue("options").toString(),
        )
    }

    @Test
    fun `restore removes the provider only when the app created it without other fields`() {
        config.mkdirs()
        file.writeText("""{"providers":{"box":{"models":{"m1":{}}},"other":{"name":"Other"}},"keep":1}""")
        assertEquals(
            0,
            run(ProviderModelsScript.restoreInput("box", listOf("m1"), existed = false, hadModels = false, modelsJson = null)),
        )
        assertEquals(setOf("other"), json().getValue("providers").jsonObject.keys)
        assertEquals(1, json().getValue("keep").toString().toInt())

        file.writeText("""{"providers":{"box":{"models":{"m1":{}},"name":"Hand"}}}""")
        val before = file.readText()
        assertEquals(
            ProviderModelsWrite.Changed.code,
            run(ProviderModelsScript.restoreInput("box", listOf("m1"), existed = false, hadModels = false, modelsJson = null)),
        )
        assertEquals(before, file.readText())
    }

    @Test
    fun `restore refuses when the current list differs from the snapshot and when the entry is gone`() {
        config.mkdirs()
        file.writeText("""{"providers":{"box":{"name":"Box","models":{"m2":{}}}}}""")
        val before = file.readText()
        assertEquals(
            ProviderModelsWrite.Changed.code,
            run(ProviderModelsScript.restoreInput("box", listOf("m1"), existed = true, hadModels = false, modelsJson = null)),
        )
        assertEquals(before, file.readText())
        file.writeText("""{"providers":{}}""")
        assertEquals(
            ProviderModelsWrite.NoEntry.code,
            run(ProviderModelsScript.restoreInput("box", listOf("m1"), existed = true, hadModels = false, modelsJson = null)),
        )
    }

    @Test
    fun `a hand-kept jsonc beside the file refuses every write`() {
        config.mkdirs()
        file.writeText("{}")
        File(config, "opencode.jsonc").writeText("{\"providers\":{}}")
        assertEquals(ProviderModelsWrite.HandManaged.code, run(ProviderModelsScript.setInput("box", listOf("m1"))))
        assertEquals("{}", file.readText())
        assertEquals(
            ProviderModelsWrite.HandManaged.code,
            run(ProviderModelsScript.restoreInput("box", listOf("m1"), existed = false, hadModels = false, modelsJson = null)),
        )
        assertEquals("{}", file.readText())
    }

    @Test
    fun `missing folder, invalid JSON and wrong owner or symlinks are refused`() {
        assertEquals(ProviderModelsWrite.NotSetUp.code, run(ProviderModelsScript.setInput("box", listOf("m1"))))
        assertFalse(config.exists())
        config.mkdirs()
        file.writeText("not json")
        assertEquals(ProviderModelsWrite.Unreadable.code, run(ProviderModelsScript.setInput("box", listOf("m1"))))
        file.writeText("""{"providers":[]}""")
        assertEquals(ProviderModelsWrite.Unreadable.code, run(ProviderModelsScript.setInput("box", listOf("m1"))))

        file.writeText("{}")
        assertEquals(ProviderModelsWrite.Unsafe.code, run(ProviderModelsScript.setInput("box", listOf("m1")), file.path))
        assertEquals("{}", file.readText())

        val elsewhere = File(root, "elsewhere.json").apply { writeText("{}") }
        file.delete()
        Files.createSymbolicLink(file.toPath(), elsewhere.toPath())
        assertEquals(ProviderModelsWrite.Unsafe.code, run(ProviderModelsScript.setInput("box", listOf("m1"))))
        assertEquals("{}", elsewhere.readText())
    }

    @Test
    fun `a write holds both locks and refuses while another change holds either`() {
        config.mkdirs()
        file.writeText("{}")
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
        assertEquals(
            ProviderModelsWrite.Busy.code,
            holding(File(config, ".oc-provider.lock")) { run(ProviderModelsScript.setInput("box", listOf("m1"))) },
        )
        assertEquals("{}", file.readText())
        cards.mkdirs()
        assertEquals(
            ProviderModelsWrite.Busy.code,
            holding(File(cards, "lock")) { run(ProviderModelsScript.setInput("box", listOf("m1"))) },
        )
        assertEquals("{}", file.readText())
        assertEquals(0, run(ProviderModelsScript.setInput("box", listOf("m1"))))
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(file.toPath()),
        )
    }
}
