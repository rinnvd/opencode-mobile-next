package io.github.eslamasabry.opencode_mobile

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Cargo defaults written for phone-sized Rust builds. */
class BuiltinCargoConfigTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun writesLightDefaultsForRootAndAgentWhenNoConfigExists() {
        val rootfs = folder.newFolder("ubuntu")
        File(rootfs, "root").mkdirs()
        File(rootfs, "home/oc").mkdirs()

        val written = BuiltinCargoConfig.ensure(rootfs)

        assertEquals(
            listOf(
                File(rootfs, "root/.cargo/config.toml"),
                File(rootfs, "home/oc/.cargo/config.toml"),
            ),
            written,
        )
        for (file in written) {
            val text = file.readText()
            assertTrue(text.contains("[build]\njobs = 1\n"))
            assertTrue(text.contains("[profile.dev]\ndebug = 0\nincremental = false\n"))
            assertEquals(BuiltinCargoConfig.CONTENTS, text)
        }
    }

    @Test
    fun leavesExistingConfigsAlone() {
        val rootfs = folder.newFolder("ubuntu")
        File(rootfs, "root/.cargo").mkdirs()
        File(rootfs, "home/oc/.cargo").mkdirs()
        val rootConfig = File(rootfs, "root/.cargo/config.toml")
        val agentConfig = File(rootfs, "home/oc/.cargo/config")
        rootConfig.writeText("[source.crates-io]\nreplace-with = \"mirror\"\n")
        agentConfig.writeText("[build]\njobs = 4\n")

        assertTrue(BuiltinCargoConfig.ensure(rootfs).isEmpty())
        assertEquals("[source.crates-io]\nreplace-with = \"mirror\"\n", rootConfig.readText())
        assertEquals("[build]\njobs = 4\n", agentConfig.readText())
        assertFalse(File(rootfs, "home/oc/.cargo/config.toml").exists())
    }

    @Test
    fun secondLaunchChangesNothing() {
        val rootfs = folder.newFolder("ubuntu")
        File(rootfs, "root").mkdirs()
        File(rootfs, "home/oc").mkdirs()
        BuiltinCargoConfig.ensure(rootfs)

        assertTrue(BuiltinCargoConfig.ensure(rootfs).isEmpty())
    }

    @Test
    fun skipsMissingHomesAndSymlinkedCargoFolders() {
        val rootfs = folder.newFolder("ubuntu")
        File(rootfs, "home/oc").mkdirs()
        val elsewhere = folder.newFolder("elsewhere")
        Files.createSymbolicLink(
            File(rootfs, "home/oc/.cargo").toPath(),
            Paths.get(elsewhere.absolutePath),
        )

        assertTrue(BuiltinCargoConfig.ensure(rootfs).isEmpty())
        assertFalse(File(elsewhere, "config.toml").exists())
    }
}
