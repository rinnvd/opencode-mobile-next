package io.github.eslamasabry.opencode_mobile

import java.io.File
import java.nio.file.Files

/**
 * Keeps Rust builds light on a phone.
 *
 * Cargo defaults to one rustc per CPU core, debug symbols and incremental state. On a phone that
 * is several gigabytes of target/ and enough parallel rustc processes to slow the app down. A
 * `[build] jobs = 1` cap plus a dev profile without debug symbols or incremental state keeps a
 * build to one core and a fraction of the disk and memory.
 *
 * Written only when the person has no Cargo config yet, in both the root and agent homes; an
 * existing `config` or `config.toml` is never edited. A project's `.cargo/config.toml`,
 * `RUSTFLAGS` or `CARGO_BUILD_JOBS` can still change any setting for that command.
 */
object BuiltinCargoConfig {
    internal const val FILE_NAME = "config.toml"
    private const val LEGACY_FILE_NAME = "config"
    private const val TMP_FILE_NAME = ".config.toml.oc-tmp"

    internal val CONTENTS =
        """
        # Added by OpenCode Mobile: keep Rust builds light on a phone.
        # Delete this file to use Cargo's defaults again.
        # Example override for one build: CARGO_BUILD_JOBS=2 cargo build

        [build]
        jobs = 1

        [profile.dev]
        debug = 0
        incremental = false
        codegen-units = 1
        """
            .trimIndent() + "\n"

    /** The homes whose Cargo config is created: the person's root shell and the agent account. */
    private val HOMES = listOf("root", "home/oc")

    /**
     * Writes the default config under each home that has no config yet. Returns the files written.
     * Never follows a symlinked home or `.cargo`, and never replaces an existing config file.
     */
    fun ensure(rootfs: File): List<File> {
        if (!rootfs.isDirectory || Files.isSymbolicLink(rootfs.toPath())) return emptyList()
        val written = mutableListOf<File>()
        for (home in HOMES) {
            val homeDir = File(rootfs, home)
            if (!homeDir.isDirectory || Files.isSymbolicLink(homeDir.toPath())) continue
            val cargoDir = File(homeDir, ".cargo")
            if (Files.isSymbolicLink(cargoDir.toPath())) continue
            if (cargoDir.exists() && !cargoDir.isDirectory) continue
            if (!cargoDir.isDirectory && !cargoDir.mkdirs() && !cargoDir.isDirectory) continue
            val target = File(cargoDir, FILE_NAME)
            val legacy = File(cargoDir, LEGACY_FILE_NAME)
            if (target.exists() || legacy.exists() || isLink(target) || isLink(legacy)) continue
            if (writeAtomically(cargoDir, target)) written.add(target)
        }
        return written
    }

    private fun isLink(file: File): Boolean = Files.isSymbolicLink(file.toPath())

    private fun writeAtomically(cargoDir: File, target: File): Boolean {
        val temporary = File(cargoDir, TMP_FILE_NAME)
        if (isLink(temporary)) Files.deleteIfExists(temporary.toPath())
        return try {
            temporary.writeText(CONTENTS)
            if (temporary.renameTo(target)) true
            else {
                temporary.delete()
                false
            }
        } catch (_: Exception) {
            temporary.delete()
            false
        }
    }
}
