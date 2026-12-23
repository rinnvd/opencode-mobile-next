# KernelSU root bridge (`ocsu`) design

Date: 2026-12-23
Status: draft for approval
Scope: fork of `Eslamasabry/opencode-mobile-next`

## Intent and why

On a rooted phone (KernelSU), the person running an agent inside the built-in Ubuntu wants real
root on the Android host without leaving the terminal. Today the built-in Linux runs through
proot as the app's own Android uid. Even though the guest shows `root`, it cannot read `/data`,
cannot read shared-storage folders outside the proot binds, and cannot mount anything. The
immediate symptom was the agent being unable to read `Download/Telegram/log/` without copying it.

The fork adds an opt-in root helper: the agent runs `ocsu <command>` inside Ubuntu and that
command executes outside proot as uid 0 through KernelSU's `su`. The main Ubuntu session, server,
agents and proot command lines keep running exactly as before.

## Goals

- Any process inside the built-in Ubuntu can run a command on the Android host as real root
  with `ocsu`, getting stdout, stderr and the real exit code.
- Works on a rooted phone with KernelSU; the KernelSU grant dialog is the authorization.
- Does not change rootfs file ownership, process identity checks, confinement, orphan reaper,
  work leases or server lifecycle.
- Pure shell protocol and client where possible. No new native binary, no new Gradle dependency.

## Non-goals

- Running proot, the OpenCode server, agents or the local terminal as real uid 0.
- A new settings screen or toggle in v1.
- Interactive root shell / PTY over `ocsu` (v1 is non-interactive: no stdin, output appears when
  the command finishes), and concurrent requests (v1 runs one root request at a time; later
  requests wait in `requests/`).
- Running host-only binaries from inside Ubuntu; `ocsu` commands use `/system/bin/sh` and Android
  `/system/bin` tools. Ubuntu programs are reached through the existing proot session.
- Exposing root to other apps. Only the app's own Ubuntu can reach the spool.

## Anti-goals

- Breaking app updates or app-side file management by making rootfs files root-owned.
- Letting a root helper keep running after the app process dies or after Ubuntu is uninstalled.
- Silently granting root when KernelSU denies it.

## Constraints

- App has no JDK/Android SDK on the phone build host used for this work; the APK is built by the
  fork's GitHub Actions (`native-ci.yml`, `apk_only=true`) and tested by the person on the rooted
  phone.
- `BuiltinLinux` starts proot as the app uid and verifies child uids (e.g. setup installer checks
  `processUid == AndroidProcess.myUid()`), so the root helper must not enter the tracked proot
  process tree.
- KernelSU's `su` prompt is per app uid; once granted, the app can run root. There is no per-command
  prompt from KernelSU.
- Android app private data (`context.filesDir`) is not readable by other apps, so the spool under
  the Ubuntu rootfs is the trust boundary.

## Approaches considered

1. **Root bridge `ocsu` (chosen).** Keep proot as app uid. Add a root shell helper started by the
   app through KernelSU `su` on first request, and a shell client `ocsu` inside Ubuntu that drops
   request scripts in a spool directory and reads result files. Root commands run on the Android
   host as uid 0.
2. **Whole proot as real root.** Launch `libproot.so ...` through `su -c` for server, agents and
   terminal. Closest to "Ubuntu is root", but files created inside the Ubuntu rootfs become owned
   by real root, breaking app-side reads/writes/updates; root children are invisible to the app's
   process tracking and uid checks under hidepid; confinement, orphan reaper, work leases and
   security gates all assume app-uid children. Large, risky rewrite for the same user outcome.
3. **Auto-bind all shared storage only.** Bind all of `/storage` and `/sdcard` even in confined
   mode. Solves the Telegram log case with a small change, but gives no root: no `/data`, no mount,
   no privileged host commands.

Approach 1 was picked: it gives real root where it is needed and leaves the app's existing process
model intact.

## Design

### Pieces

- `RootBridge` (new Kotlin class in `native/android/linux/.../opencode_mobile/`), owned by
  `BuiltinLinux`.
- Client script written into the Ubuntu rootfs at `/usr/local/bin/ocsu` (mode 0755). No
  `/usr/local/bin/sudo` symlink in v1: it would silently reroute existing `sudo apt-get ...` inside
  Ubuntu to host `/system/bin` tools. Agents call `ocsu` explicitly.
- Root helper script written under the app's private `filesDir`, executed on the host by
  `/system/bin/sh` under KernelSU `su`.
- Spool directory under the Ubuntu rootfs: `run/ocsu/` with `requests/` and `results/`, created by
  the app with world-writable modes so guest uid 1000 can submit and read while the root helper can
  execute on the host.

### Flow

1. `BuiltinLinux.prepareGuestForProot()` calls `RootBridge.prepare(rootfs)`. This installs/updates
   the client script, creates the spool directories, and starts one watcher thread (idempotent).
2. Inside Ubuntu: `ocsu cmd arg...` creates a unique id, writes a temporary request script that
   executes the quoted command via `exec /bin/sh`-style semantics (single request file per call),
   atomically renames it to `run/ocsu/requests/<id>.sh`, then polls `run/ocsu/results/<id>.done`.
3. The app watcher notices a pending request and, if no helper is alive, starts
   `su -c '/system/bin/sh <helper path>'` via `ProcessBuilder`. The KernelSU dialog appears on the
   first use for this app.
4. The root helper (running as uid 0 outside proot) scans `requests/` in order, runs one request at
   a time with `/system/bin/sh`, captures stdout/stderr into temp files and the exit code into a
   code file, atomically renames results, writes `<id>.done`, and removes the request. While a
   request runs, the helper keeps updating `run/ocsu/helper.alive` with the current epoch every
   half second, so the client can tell a slow command from a dead helper.
5. The client cats stdout, copies stderr to fd 2, and exits with the captured exit code. While
   waiting it checks `unavailable` and `helper.alive`: a missing, denied or dead helper (stale
   heartbeat for more than 5 seconds) makes it print a short error and exit 1 instead of hanging
   forever. Killing the client with Ctrl-C does not cancel the root command in v1; it finishes and
   its result files are cleaned by the helper.
6. The helper exits when the app pid is gone, when a `stop` marker is written by the app, or after an
   idle timeout with no pending request. The watcher stays alive for the app process and starts `su`
   again on the next request. Stopping the server or idle-stopping the runtime does **not** stop the
   watcher or helper, because a local terminal can still call `ocsu`; only app process death,
   `BuiltinLinux.uninstall()`, or an explicit bridge stop does. Commands run with cwd `/` on the
   Android host and `PATH=/system/bin:/system/xbin:/vendor/bin:/product/bin`; relative paths are
   host paths from `/`, absolute host paths are recommended. `HOME`/`TMPDIR` point at
   `/data/local/tmp`, and standard Android variables already present are kept.

### Authorization and failure

- KernelSU's prompt is the only permission gate in v1. If the app is not granted root or `su`
  is missing, the watcher writes `run/ocsu/unavailable` and `ocsu` prints a short error and exits 1.
- The watcher retries `su` on a later request after a failed start.
- Root output files are created mode 0644 (helper umask 022) so the app-uid guest can read them;
  the app owns the directories and can clean them.
- No stdout/stderr streaming in v1; output is shown when the command completes. No stdin forwarding.

### Touch points

- New `RootBridge.kt` and a unit test for quoting/request script/helper contract.
- `BuiltinLinux.kt`: construct `RootBridge`, call `prepare(rootfs)` from `prepareGuestForProot()`,
  and stop the watcher/helper on `uninstall()` and app process death (not on server stop/idle).
- No changes to `prootCommand`, `SharedStorageBinds`, process confinement, server, or UI.

## Security notes

- `ocsu` intentionally gives every process in the app's Ubuntu full root on the phone. This is the
  requested behaviour; KernelSU's grant dialog must be accepted once by the person. Anyone who can
  run commands in that Ubuntu (including an agent) can then use `ocsu`.
- The spool lives in app-private storage; other apps cannot write it. Root helper scripts never
  pass command text as an argument to `su`; the command is read from a request file in the spool.
- This fork must not be represented as sandboxed against the agent after root is granted.

## Decisions made here

- No settings toggle in v1; KernelSU's prompt is the opt-in.
- Client is a POSIX shell script, not a Rust/Node binary, so it works as soon as the rootfs exists.
- Protocol is file-based (request script, stdout/stderr/code/done files), not a socket, because the
  host root helper runs Android `/system/bin/sh` without extra binaries.
- No `sudo` wrapper in v1; only explicit `ocsu`.
- Bridge lifecycle follows the app process and Ubuntu install, not the server lifecycle.
- One root request runs at a time; heartbeat lets waiting clients fail cleanly if the helper dies.
- Host cwd is `/`; Android `/system/bin` PATH and standard Android env vars are kept.

## Left to the builder

- Exact helper idle timeout length and cleanup of stale spool entries.
- Whether the watcher lives in `BuiltinLinux` lifecycle or a process-wide singleton, keeping it
  compatible with existing app-process lifecycle and unit-test seams.
- How to keep the helper's host-side script path and app pid safe when `filesDir` contains unusual
  characters (fixed Android paths in practice; quote defensively).
- Test hook design for the spool protocol without a rooted device.
