# KernelSU Root Bridge Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let any process in the app's built-in Ubuntu run a command on the Android host as real root through `ocsu` while proot, its files and its process tracking stay as they are.

**Architecture:** `RootBridge` owns a file spool under the Ubuntu rootfs, installs a POSIX shell client `/usr/local/bin/ocsu`, and runs one watcher thread in the app process. When a request appears, the watcher starts a host-side Android `/system/bin/sh` helper through KernelSU `su`; the helper runs each request script as uid 0, writes stdout/stderr/exit code/done files, and removes the request. `BuiltinLinux` only calls `prepare()` before a proot launch and `stop()` on uninstall.

**Tech Stack:** Kotlin, POSIX shell scripts, KernelSU `su`, JUnit 4 (`:android:linux:testDebugUnitTest`).

**Spec:** `docs/superpowers/specs/2026-12-23-root-bridge-design.md`

## Global Constraints

- Only explicit `ocsu`; no `sudo` symlink or wrapper.
- Bridge lifecycle follows the app process and Ubuntu install, not server start/stop/idle.
- One root request runs at a time; later requests wait in `requests/`.
- Host command cwd is `/`; PATH `/system/bin:/system/xbin:/vendor/bin:/product/bin`; `HOME` and `TMPDIR` are `/data/local/tmp`; standard Android env vars already present are kept.
- No stdin forwarding and no output streaming in v1; output appears when the command finishes. Ctrl-C does not cancel the root command.
- Client exits 1 with a short stderr message when `unavailable` is present or the helper heartbeat is stale for more than 5 seconds.
- No new Gradle dependency and no native binary.

## Review Focus

- Argument containing spaces, single quotes, dollar signs or newlines reaches the host command unchanged.
- KernelSU denied or `su` missing: `ocsu` exits 1 with a clear error instead of hanging.
- Helper killed mid-request: waiting client exits 1 after heartbeat staleness, never hangs.
- Stop marker, app death or uninstall: helper exits and does not stay running.
- stdout/stderr separation and nonzero exit code survive the file protocol.

---

### Task 1: `RootBridge` scripts and `RootBridgeScriptTest`

**Files:**
- Create: `native/android/linux/src/main/kotlin/io/github/eslamasabry/opencode_mobile/RootBridge.kt`
- Test: `native/android/linux/src/test/kotlin/io/github/eslamasabry/opencode_mobile/RootBridgeScriptTest.kt`

**Interfaces:**
- Consumes: nothing earlier.
- Produces:
  - `internal class RootBridge(private val rootfs: File, private val privateDir: File, private val appPid: Long = Process.myPid().toLong(), private val startSu: (String, File) -> Process = ::defaultStartSu, private val hostShell: String = "/system/bin/sh", private val guestSpool: String = GUEST_SPOOL)`
  - `RootBridge.GUEST_CLIENT = "/usr/local/bin/ocsu"`, `RootBridge.GUEST_SPOOL = "/run/ocsu"`, `RootBridge.HEARTBEAT_STALE_SECONDS = 5L`, `RootBridge.IDLE_SECONDS = 600`
  - `fun clientScript(spool: String = GUEST_SPOOL): String`
  - `fun helperScript(spool: String, appPid: Long, shell: String = "/system/bin/sh"): String`
  - `fun helperCommand(helper: File, shell: String = "/system/bin/sh"): String`
  - `fun shQuote(value: String): String`
  - `prepare()`, `stop()` added in Task 2; this task only makes the script functions compile and pass shell tests.

- [ ] **Step 1: Write the failing shell-protocol tests in `RootBridgeScriptTest.kt`**

Use `@Rule val temp = TemporaryFolder()` and JUnit `assertEquals`/`assertTrue`. Tests run scripts with `/bin/sh` on the desktop JVM:

```kotlin
@Test
fun `ocsu keeps arguments, stdout, stderr and exit code`() {
    val spool = temp.newFolder("spool")
    File(spool, "results").mkdirs()
    val client = File(temp.root, "ocsu").apply { writeText(RootBridge.clientScript(spool.absolutePath)) }
    val helper = File(temp.root, "helper.sh").apply {
        writeText(RootBridge.helperScript(spool.absolutePath, ProcessHandle.current().pid(), "/bin/sh"))
    }
    val hb = ProcessBuilder("/bin/sh", helper.absolutePath).redirectErrorStream(true).start()
    try {
        // wait until helper.alive appears
        // run: /bin/sh client sh -c 'printf "%s|" "$1" "$2"; echo err >&2; exit 7' x "a b" "c'd\$HOME"
        // assert exit code 7, stdout == "a b|c'd\$HOME|", stderr contains "err"
    } finally { hb.destroyForcibly() }
}

@Test
fun `ocsu exits one when unavailable marker exists`() {
    // client script, spool with results/ and unavailable file containing "root denied\n"
    // run `/bin/sh client id`; assert exit 1 and stderr contains "root denied"
}

@Test
fun `ocsu exits one when helper heartbeat is stale`() {
    // spool with results/, helper.alive containing current epoch minus 10
    // run `/bin/sh client id`; assert exit 1 and stderr contains "root helper stopped"
}

@Test
fun `client and helper quote the spool path and helper command`() {
    assertEquals("'/data/a'\"'\"'b'", RootBridge.shQuote("/data/a'b"))
    assertTrue(RootBridge.helperCommand(File("/x/helper.sh"), "/system/bin/sh").contains("/system/bin/sh '/x/helper.sh'"))
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `cd native && ./gradlew :android:linux:testDebugUnitTest --tests "io.github.eslamasabry.opencode_mobile.RootBridgeScriptTest"`
Expected: compilation fails because `RootBridge` does not exist.

- [ ] **Step 3: Implement `RootBridge.kt` script functions**

`clientScript(spool)` returns a `#!/bin/sh` script with the spool path embedded via `shQuote`. Required behavior, in order:
1. If `$#` is 0, print `usage: ocsu <command> [args...]` to stderr and exit 2.
2. Create a temporary request file with `mktemp "$spool/requests/req.XXXXXX"`; derive `id` from its basename. On failure print `ocsu: root bridge is not available` to stderr and exit 1.
3. Write a request script starting with `#!/bin/sh` and `exec`, quoting each positional argument with single quotes (`'` becomes `'\''`), then atomically `mv` it to `$spool/requests/$id.req`. `chmod 644` before the move.
4. Poll `$spool/results/$id.done` every `0.2` seconds:
   - if `$spool/unavailable` exists, print its contents to stderr, exit 1.
   - if `$spool/helper.alive` exists, read its epoch and compare with `date +%s`; if the difference is greater than 5, print `ocsu: root helper stopped` to stderr, remove the pending `.req`, exit 1.
   - if `$spool/watch.alive` exists and is older than 5 seconds, print `ocsu: root bridge stopped` to stderr and exit 1.
5. On done: `cat` out file to stdout, `cat` err file to stderr, read the code file (default 1), remove out/err/code/done, exit with the code.

`helperScript(spool, appPid, shell)` returns a script for Android `/system/bin/sh` (tested with `/bin/sh`):
- Sets and exports `PATH=/system/bin:/system/xbin:/vendor/bin:/product/bin`, `HOME=/data/local/tmp`, `TMPDIR=/data/local/tmp` without deleting existing `ANDROID_ROOT`, `ANDROID_DATA`, `ANDROID_ART_ROOT`, `BOOTCLASSPATH`.
- `rm -f "$spool/unavailable" "$spool/stop"` at start.
- Starts a background heartbeat subshell that every `0.5` seconds writes `date +%s` to `$spool/helper.alive.tmp` then `mv`s it to `$spool/helper.alive`, while the app pid is alive (`kill -0`) and `$spool/stop` is absent.
- Main loop while app pid alive and no `$spool/stop`: for each `$spool/requests/*.req` in sorted glob order, run `"$shell" "$req"` in the foreground with stdout/stderr/code redirected to `results/$id.out.tmp`, `.err.tmp`, `.code.tmp`; write `$?` into code, `mv` the three temp files to final names, `touch results/$id.done`, `rm -f "$req"`. Sleep `0.2` when no request.
- On exit kill the heartbeat subshell and `rm -f "$spool/helper.alive"`; `trap` for `EXIT`/`TERM`/`INT`.

`helperCommand(helper, shell)` returns `shQuote(shell) + " " + shQuote(helper.path)` (caller prefixes `exec ` when building the su command), and `shQuote(value)` replaces every `'` with `'\''` and wraps in single quotes. `defaultStartSu(command, log)` stays a private top-level function in `RootBridge.kt`: starts `ProcessBuilder("su", "-c", command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log))`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `cd native && ./gradlew :android:linux:testDebugUnitTest --tests "io.github.eslamasabry.opencode_mobile.RootBridgeScriptTest"`
Expected: PASS (4 tests). If Gradle/JDK is unavailable on the phone, record that and run `sh -n` on the generated scripts; the fork CI must run the Gradle test before merge.

- [ ] **Step 5: Commit**

```bash
git add native/android/linux/src/main/kotlin/io/github/eslamasabry/opencode_mobile/RootBridge.kt native/android/linux/src/test/kotlin/io/github/eslamasabry/opencode_mobile/RootBridgeScriptTest.kt
git commit -m "feat(linux): add ocsu root bridge shell protocol"
```

---

### Task 2: `RootBridge` watcher, prepare/stop lifecycle, and watcher tests

**Files:**
- Modify: `native/android/linux/src/main/kotlin/io/github/eslamasabry/opencode_mobile/RootBridge.kt`
- Modify: `native/android/linux/src/test/kotlin/io/github/eslamasabry/opencode_mobile/RootBridgeScriptTest.kt`

**Interfaces:**
- Consumes: Task 1's `clientScript`, `helperScript`, `helperCommand`, `shQuote`, constants.
- Produces: `@Synchronized fun prepare()`, `@Synchronized fun stop()` on `RootBridge`; `RootBridgeState` not needed.

- [ ] **Step 1: Write the failing watcher tests**

Add tests to `RootBridgeScriptTest.kt`:

```kotlin
@Test
fun `prepare installs ocsu and watcher runs a fake su helper on first request`() {
    val rootfs = temp.newFolder("rootfs")
    val privateDir = temp.newFolder("private")
    val spool = File(rootfs, "run/ocsu")
    val bridge = RootBridge(
        rootfs = rootfs,
        privateDir = privateDir,
        appPid = ProcessHandle.current().pid(),
        startSu = { command, log ->
            // fake su: start /bin/sh helper directly instead of real su
            ProcessBuilder("/bin/sh", File(privateDir, "ocsu-helper.sh").absolutePath)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start()
        },
        hostShell = "/bin/sh",
        guestSpool = spool.absolutePath,
    )
    bridge.prepare()
    val client = File(rootfs, "usr/local/bin/ocsu")
    assertTrue(client.canExecute())
    assertTrue(File(spool, "requests").isDirectory)
    val result = ProcessBuilder("/bin/sh", client.absolutePath, "echo", "hello root")
        .redirectErrorStream(false).start()
    assertTrue(result.waitFor(10, TimeUnit.SECONDS))
    assertEquals(0, result.exitValue())
    assertEquals("hello root\n", result.inputStream.bufferedReader().readText())
    bridge.stop()
    assertFalse("helper alive file is removed on stop", File(spool, "helper.alive").exists())
}

@Test
fun `a denied su writes unavailable and the waiting client exits one`() {
    // RootBridge with startSu = { _, _ -> ProcessBuilder("/bin/sh", "-c", "exit 1").start() }
    // prepare; run client `id`; assert exit 1 within 10s and stderr mentions root access
}

@Test
fun `a second request waits for the first and both finish`() {
    // fake su helper; run client1 `sh -c 'sleep 0.5; echo one'` and client2 `echo two` concurrently
    // assert both exit 0 with stdout one/two; helper request order is not required
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `cd native && ./gradlew :android:linux:testDebugUnitTest --tests "io.github.eslamasabry.opencode_mobile.RootBridgeScriptTest"`
Expected: FAIL because `prepare`/`stop` do not exist.

- [ ] **Step 3: Implement watcher and lifecycle in `RootBridge.kt`**

- `prepare()` is idempotent under `@Synchronized`:
  - check `rootfs.isDirectory`; return if not ready.
  - create `spool = File(rootfs, guestSpool.trimStart('/'))`, `requests`, `results`; `requests`/`results` are world-readable/writable/executable via `File.setReadable(true,false)`, `setWritable(true,false)`, `setExecutable(true,false)`.
  - write `File(rootfs, GUEST_CLIENT.trimStart('/'))` (create parent dirs) from `clientScript(guestSpool)`, set readable/executable; atomic temp+rename so a running terminal never sees a half script.
  - write `File(privateDir, "ocsu-helper.sh")` from `helperScript(spool.absolutePath, appPid, hostShell)`, mode owner-only; write temp+rename.
  - start one daemon watcher thread (`name = "ocsu-watcher"`) if not alive.
- Watcher loop:
  - write current epoch to `spool/watch.alive.tmp` then rename to `watch.alive` every `0.5` seconds.
  - pending requests are files in `requests/` ending `.req`; if any and helper process is not alive and the current pending set was not already failed, remove `spool/unavailable`, start `Process` via `startSu("exec " + helperCommand(helperFile, hostShell), File(spool, "helper.log"))`, retain the `Process`, and clear the failed set.
  - if the helper process exits while pending requests exist and `stop` marker is absent, write `spool/unavailable` with `"ocsu: root access was not granted or stopped\n"`, remember the current pending filenames as failed so the watcher does not loop launching `su` until a new/changed request arrives; remove `watch.alive` when the loop exits.
  - share fields under a lock; `stop()` sets a stop flag, writes `spool/stop`, destroys the helper process, joins the watcher for up to 2 seconds, and leaves the marker cleared only after the thread exits.
- Keep `RootBridge` free of Android `Log` calls so JVM tests run; production errors surface through the spool files.

- [ ] **Step 4: Run tests to verify they pass**

Run: `cd native && ./gradlew :android:linux:testDebugUnitTest --tests "io.github.eslamasabry.opencode_mobile.RootBridgeScriptTest"`
Expected: PASS (7 tests). If Gradle is unavailable locally, run `sh -n` on both generated scripts; CI must run the Gradle tests before merge.

- [ ] **Step 5: Commit**

```bash
git add native/android/linux/src/main/kotlin/io/github/eslamasabry/opencode_mobile/RootBridge.kt native/android/linux/src/test/kotlin/io/github/eslamasabry/opencode_mobile/RootBridgeScriptTest.kt
git commit -m "feat(linux): start ocsu watcher and helper through KernelSU su"
```

---

### Task 3: Wire `BuiltinLinux` and verify device behavior

**Files:**
- Modify: `native/android/linux/src/main/kotlin/io/github/eslamasabry/opencode_mobile/BuiltinLinux.kt`

**Interfaces:**
- Consumes: `RootBridge.prepare()` and `RootBridge.stop()` from Task 2.
- Produces: production `BuiltinLinux` launches `/usr/local/bin/ocsu`; `uninstall()` stops the bridge.

- [ ] **Step 1: Add the field and prepare hook**

In `BuiltinLinux`, add `private val rootBridge by lazy { RootBridge(rootfs, home) }`. In `prepareGuestForProot()`, after `projectStorage.prepare()`, call `rootBridge.prepare()` wrapped in `try/catch` that logs a warning via the existing `appLog.w` (a bridge failure must never block proot from starting).

- [ ] **Step 2: Stop the bridge on uninstall**

In `uninstall()`, call `rootBridge.stop()` after existing runtime processes are stopped and before `projectStorage.removeRuntime(...)`, so the root helper cannot write into the rootfs while it is deleted. Do not call it from `stopServer`, `stopIdleRuntime`, or `stopAllServices`.

- [ ] **Step 3: Verify compile and unit tests**

Run: `cd native && ./gradlew :android:linux:testDebugUnitTest --tests "io.github.eslamasabry.opencode_mobile.RootBridgeScriptTest" :android:linux:compileDebugKotlin`
Expected: PASS and compile succeeds. If local JDK/Android SDK is unavailable, push the branch to the fork and dispatch `native-ci.yml` with `apk_only=true` (plus the Linux unit test task) and read the test report from `native/tool/ci/summary.py`.

- [ ] **Step 4: Device acceptance on the rooted KernelSU phone**

Install the fork APK, open the built-in Ubuntu terminal and run:

```sh
ocsu id
# expect: uid=0(root) gid=0(root) context=u:r:... (KernelSU prompt accepted once)

ocsu sh -c 'echo out; echo err >&2; exit 7'; echo "code=$?"
# expect stdout "out", stderr "err", "code=7"

ocsu ls /storage/emulated/0/Download/Telegram/log
# expect the log files the original task could not read

ocsu ls /data/user/0/io.github.eslamasabry.opencode_mobile/files | head
# expect the app's private files
```

Then open KernelSU, deny root for the app (or revoke), run `ocsu id` again, and confirm it exits 1 with the error text instead of hanging.

- [ ] **Step 5: Commit**

```bash
git add native/android/linux/src/main/kotlin/io/github/eslamasabry/opencode_mobile/BuiltinLinux.kt
git commit -m "feat(linux): wire ocsu root bridge into built-in Ubuntu"
```

---

## Self-review notes

- Spec lifecycle (bridge independent of server stop/idle; stop only on uninstall/app death) is covered by Task 2 `stop()` and Task 3 `uninstall()`.
- Availability, heartbeat staleness, argument quoting, stream/exit-code preservation, queueing and stop cleanup each have a test in Tasks 1-2.
- Device acceptance and KernelSU denial checks in Task 3 are manual because no rooted device or Android toolchain is available in the phone build workspace.
