package io.github.eslamasabry.opencode_mobile

import java.io.File
import java.io.IOException

/**
 * Gives programs in the built-in Ubuntu real root on the Android host through `ocsu`.
 *
 * The app keeps proot as its own uid. A POSIX shell client inside Ubuntu drops a request in a
 * spool under the rootfs; a watcher in the app process starts a host-side helper through KernelSU
 * `su` when a request appears. The helper runs every request as uid 0 in its own child and writes
 * its streaming stdout/stderr, exit code and done marker back to the spool.
 */
internal class RootBridge(
    private val rootfs: File,
    private val privateDir: File,
    private val appPid: Long,
    private val startSu: (String, File) -> Process = ::defaultStartSu,
    private val hostShell: String = "/system/bin/sh",
    private val guestSpool: String = GUEST_SPOOL,
    private val hostSpool: File = File(rootfs, guestSpool.trimStart('/')),
) {
    private val spool = hostSpool
    private val requestsDir = File(spool, "requests")
    private val resultsDir = File(spool, "results")
    private val clientFile = File(rootfs, GUEST_CLIENT.trimStart('/'))
    private val helperFile = File(privateDir, "ocsu-helper.sh")
    private val watchAlive = File(spool, "watch.alive")
    private val helperAlive = File(spool, "helper.alive")
    private val unavailable = File(spool, "unavailable")
    private val stopMarker = File(spool, "stop")
    private val helperLog = File(spool, "helper.log")

    @Volatile private var watcher: Thread? = null
    @Volatile private var helper: Process? = null
    @Volatile private var running = false
    private var launchedFor = emptySet<String>()
    private var failed = emptySet<String>()

    @Synchronized
    fun prepare() {
        if (!rootfs.isDirectory) return
        makeWorldDirectory(spool)
        makeWorldDirectory(requestsDir)
        makeWorldDirectory(resultsDir)
        writeScript(clientFile, clientScript(guestSpool), executable = true)
        privateDir.mkdirs()
        writeScript(
            helperFile,
            helperScript(spool.absolutePath, appPid, hostShell),
            executable = true,
        )
        if (running) return
        stopMarker.delete()
        unavailable.delete()
        helperAlive.delete()
        writeTimestamp(watchAlive)
        running = true
        val thread =
            Thread({ watch() }, "ocsu-watcher").apply {
                isDaemon = true
            }
        watcher = thread
        try {
            thread.start()
        } catch (error: Throwable) {
            running = false
            watcher = null
            watchAlive.delete()
            throw error
        }
    }

    fun stop() {
        val process: Process?
        val thread: Thread?
        synchronized(this) {
            if (!running) return
            running = false
            try {
                stopMarker.writeText("stop\n")
            } catch (_: Exception) {
            }
            process = helper
            helper = null
            thread = watcher
            watcher = null
            launchedFor = emptySet()
            failed = emptySet()
        }
        if (process != null && process.isAlive) {
            try {
                process.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
            if (process.isAlive) {
                process.destroy()
                try {
                    process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                }
                if (process.isAlive) process.destroyForcibly()
            }
        }
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(2000)
            } catch (_: InterruptedException) {
            }
        }
        watchAlive.delete()
        helperAlive.delete()
        stopMarker.delete()
    }

    private fun makeWorldDirectory(directory: File) {
        directory.mkdirs()
        directory.setReadable(true, false)
        directory.setWritable(true, false)
        directory.setExecutable(true, false)
    }

    private fun writeScript(file: File, content: String, executable: Boolean) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, ".${file.name}.tmp")
        temporary.writeText(content)
        temporary.setReadable(true, false)
        if (executable) {
            temporary.setExecutable(true, false)
        } else {
            temporary.setExecutable(false, false)
        }
        if (!temporary.renameTo(file)) {
            file.delete()
            if (!temporary.renameTo(file)) {
                temporary.delete()
                error("cannot install ${file.path}")
            }
        }
    }

    private fun writeTimestamp(file: File) {
        val temporary = File(file.parentFile, "${file.name}.tmp")
        try {
            temporary.writeText("${System.currentTimeMillis() / 1000}\n")
            if (!temporary.renameTo(file)) {
                file.delete()
                if (!temporary.renameTo(file)) temporary.delete()
            }
        } catch (_: Exception) {
            temporary.delete()
        }
    }

    private fun writeUnavailable() {
        if (unavailable.isFile) return
        val temporary = File(spool, "unavailable.tmp")
        try {
            temporary.writeText(UNAVAILABLE_MESSAGE)
            temporary.setReadable(true, false)
            if (!temporary.renameTo(unavailable)) {
                temporary.delete()
            }
        } catch (_: Exception) {
            temporary.delete()
        }
    }

    private fun pendingRequests(): List<String> {
        val names =
            requestsDir.list()?.filter { it.endsWith(".req") && File(requestsDir, it).isFile }
                ?: return emptyList()
        return names.sorted()
    }

    private fun watch() {
        var lastBeat = 0L
        try {
            while (true) {
                val now = System.currentTimeMillis()
                if (now - lastBeat >= 400) {
                    writeTimestamp(watchAlive)
                    lastBeat = now
                }
                val pending = pendingRequests()
                synchronized(this) {
                    if (!running) return
                    var active = helper
                    if (active != null && !active.isAlive) {
                        helper = null
                        helperAlive.delete()
                        failed = failed + (launchedFor intersect pending)
                        active = null
                    }
                    if (pending.isEmpty()) {
                        failed = emptySet()
                        launchedFor = emptySet()
                    } else if (active == null) {
                        val retry = pending.filter { it !in failed }
                        if (retry.isNotEmpty()) {
                            unavailable.delete()
                            helperAlive.delete()
                            try {
                                val process =
                                    startSu(
                                        "exec " + helperCommand(helperFile, hostShell),
                                        helperLog,
                                    )
                                helper = process
                                launchedFor = pending.toSet()
                                failed = emptySet()
                            } catch (error: Exception) {
                                failed = failed + pending
                                launchedFor = emptySet()
                                try {
                                    helperLog.appendText(
                                        "ocsu: could not start su: ${error.message ?: error::class.simpleName}\n"
                                    )
                                } catch (_: Exception) {
                                }
                                writeUnavailable()
                            }
                        } else {
                            writeUnavailable()
                        }
                    }
                }
                Thread.sleep(200)
            }
        } catch (_: InterruptedException) {
        } finally {
            watchAlive.delete()
        }
    }

    companion object {
        const val GUEST_CLIENT = "/usr/local/bin/ocsu"
        const val GUEST_SPOOL = "/run/ocsu"
        const val HEARTBEAT_STALE_SECONDS = 5L
        const val IDLE_SECONDS = 600

        /**
         * KernelSU's sucompat binds the exact absolute /system/bin/su, so try it first. The other
         * paths are only used when starting that one throws IOException (never to probe access:
         * KernelSU hides the binary while the app is not allowed).
         */
        val SU_CANDIDATES: List<String> = listOf("/system/bin/su", "/system/xbin/su", "su")

        const val UNAVAILABLE_MESSAGE =
            "ocsu: root access was not granted or stopped. Open KernelSU (or Magisk) Superuser, enable this app, then run ocsu again.\n"

        fun shQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

        fun helperCommand(helper: File, shell: String = "/system/bin/sh"): String =
            shQuote(shell) + " " + shQuote(helper.path)

        fun clientScript(spool: String = GUEST_SPOOL): String {
            val d = "$"
            return """
#!/bin/sh
spool=${shQuote(spool)}
requests="${d}spool/requests"
results="${d}spool/results"

if [ "${d}#" -eq 0 ]; then
  echo "usage: ocsu <command> [args...]" >&2
  exit 2
fi

has_watch=0
if [ -f "${d}spool/watch.alive" ]; then
  now=${d}(date +%s)
  watch=${d}(cat "${d}spool/watch.alive" 2>/dev/null)
  case "${d}watch" in ''|*[!0-9]*) watch=0 ;; esac
  if [ ${d}((now - watch)) -le $HEARTBEAT_STALE_SECONDS ]; then
    has_watch=1
  fi
fi

if [ "${d}has_watch" -eq 0 ]; then
  if [ -f "${d}spool/unavailable" ]; then
    cat "${d}spool/unavailable" >&2
  elif [ -f "${d}spool/watch.alive" ]; then
    echo "ocsu: root bridge stopped" >&2
  else
    echo "ocsu: root bridge is not available" >&2
  fi
  exit 1
fi

rm -f "${d}spool/unavailable"
tmp=${d}(mktemp "${d}requests/req.XXXXXX" 2>/dev/null) || {
  echo "ocsu: root bridge is not available" >&2
  exit 1
}
id=${d}{tmp##*/}
req="${d}requests/${d}id.req"
out="${d}results/${d}id.out"

quote_arg() {
  _rest=${d}1
  printf "'"
  while :; do
    case "${d}_rest" in
      *"'"*)
        _head=${d}{_rest%%\'*}
        _rest=${d}{_rest#*\'}
        printf "%s'\\\\''" "${d}_head"
        ;;
      *)
        printf "%s'" "${d}_rest"
        break
        ;;
    esac
  done
}

{
  printf '%s\n' '#!/bin/sh'
  printf 'exec'
  for _arg in "${d}@"; do
    printf ' '
    quote_arg "${d}_arg"
  done
  printf '\n'
} > "${d}tmp" || {
  rm -f "${d}tmp"
  echo "ocsu: root bridge is not available" >&2
  exit 1
}
chmod 644 "${d}tmp" 2>/dev/null || true
mv -f "${d}tmp" "${d}req" 2>/dev/null || {
  rm -f "${d}tmp"
  echo "ocsu: root bridge is not available" >&2
  exit 1
}

stale=0
# Output streams while the command runs: the helper writes stdout and stderr straight to their
# result files, and the client prints only the bytes it has not printed yet.
out_pos=0
err_pos=0
next_pos=0
follow() {
  _file=${d}1
  _pos=${d}2
  _kind=${d}3
  next_pos=${d}_pos
  [ -f "${d}_file" ] || return 0
  _size=${d}(wc -c < "${d}_file" 2>/dev/null)
  case "${d}_size" in ''|*[!0-9]*) return 0 ;; esac
  [ "${d}_size" -le "${d}_pos" ] && return 0
  _bytes=${d}((_size - _pos))
  # head -c keeps the read at the byte count just measured, so bytes appended during the copy are
  # left for the next poll instead of being printed twice.
  if [ "${d}_kind" = err ]; then
    tail -c +${d}((_pos + 1)) "${d}_file" | head -c "${d}_bytes" >&2
  else
    tail -c +${d}((_pos + 1)) "${d}_file" | head -c "${d}_bytes"
  fi
  next_pos=${d}_size
}

while :; do
  if [ -f "${d}results/${d}id.done" ]; then
    follow "${d}out" "${d}out_pos" out
    out_pos=${d}next_pos
    follow "${d}results/${d}id.err" "${d}err_pos" err
    err_pos=${d}next_pos
    code=${d}(cat "${d}results/${d}id.code" 2>/dev/null)
    case "${d}code" in ''|*[!0-9]*) code=1 ;; esac
    rm -f "${d}out" "${d}results/${d}id.err" "${d}results/${d}id.code" "${d}results/${d}id.done"
    exit "${d}code"
  fi
  if [ -f "${d}spool/unavailable" ]; then
    cat "${d}spool/unavailable" >&2
    rm -f "${d}req" "${d}requests/${d}id.run" "${d}out" "${d}results/${d}id.err" "${d}results/${d}id.code" "${d}results/${d}id.done"
    exit 1
  fi
  follow "${d}out" "${d}out_pos" out
  out_pos=${d}next_pos
  follow "${d}results/${d}id.err" "${d}err_pos" err
  err_pos=${d}next_pos
  now=${d}(date +%s)
  watch=${d}(cat "${d}spool/watch.alive" 2>/dev/null)
  case "${d}watch" in ''|*[!0-9]*) watch=0 ;; esac
  if [ ! -f "${d}spool/watch.alive" ] || [ ${d}((now - watch)) -gt $HEARTBEAT_STALE_SECONDS ]; then
    echo "ocsu: root bridge stopped" >&2
    rm -f "${d}req" "${d}requests/${d}id.run" "${d}out" "${d}results/${d}id.err" "${d}results/${d}id.code" "${d}results/${d}id.done"
    exit 1
  fi
  if [ -f "${d}spool/helper.alive" ]; then
    beat=${d}(cat "${d}spool/helper.alive" 2>/dev/null)
    case "${d}beat" in ''|*[!0-9]*) beat=0 ;; esac
    if [ ${d}((now - beat)) -gt $HEARTBEAT_STALE_SECONDS ]; then
      stale=${d}((stale + 1))
      if [ "${d}stale" -ge 3 ]; then
        echo "ocsu: root helper stopped" >&2
        rm -f "${d}req" "${d}requests/${d}id.run" "${d}out" "${d}results/${d}id.err" "${d}results/${d}id.code" "${d}results/${d}id.done"
        exit 1
      fi
    else
      stale=0
    fi
  else
    stale=0
  fi
  sleep 0.2
done
""".trimIndent() + "\n"
        }

        fun helperScript(
            spool: String,
            appPid: Long,
            shell: String = "/system/bin/sh",
        ): String {
            val d = "$"
            val idleTicks = (IDLE_SECONDS * 5).toString()
            return ("""
#!/system/bin/sh
# The root helper: runs every request in the spool as uid 0 and streams its result back.
# Started by the app's watcher through KernelSU `su`. Every request runs in its own child, so one
# slow ocsu never blocks another; the heartbeat and the stop marker belong to this helper.
spool=__SPOOL__
app_pid=__APP_PID__
shell=__SHELL__
PATH=/system/bin:/system/xbin:/vendor/bin:/product/bin:${d}PATH
HOME=/data/local/tmp
TMPDIR=/data/local/tmp
export PATH HOME TMPDIR
umask 022

rm -f "${d}spool/unavailable" "${d}spool/stop"
hb_pid=
finish() {
  [ -n "${d}hb_pid" ] && kill "${d}hb_pid" 2>/dev/null
  rm -f "${d}spool/helper.alive"
}
trap finish 0
trap 'exit 0' TERM INT HUP

write_beat() {
  _now=${d}(date +%s)
  _tmp="${d}spool/helper.alive.tmp.${d}${d}"
  printf '%s\n' "${d}_now" > "${d}_tmp" 2>/dev/null && mv -f "${d}_tmp" "${d}spool/helper.alive" 2>/dev/null
}

# Runs one claimed request. The command writes straight to out/err so the client can stream it;
# the code and done marker are written only after the command has exited.
run_request() {
  _work=${d}1
  _name=${d}{_work##*/}
  _id=${d}{_name%.run}
  _out="${d}spool/results/${d}_id.out"
  _err="${d}spool/results/${d}_id.err"
  _code="${d}spool/results/${d}_id.code"
  if kill -0 "${d}app_pid" 2>/dev/null && [ ! -f "${d}spool/stop" ]; then
    "${d}shell" "${d}_work" > "${d}_out" 2> "${d}_err" &
    _child=${d}!
    while kill -0 "${d}_child" 2>/dev/null; do
      if ! kill -0 "${d}app_pid" 2>/dev/null || [ -f "${d}spool/stop" ]; then
        kill "${d}_child" 2>/dev/null
        sleep 0.1
        kill -9 "${d}_child" 2>/dev/null
        rm -f "${d}_work" "${d}_out" "${d}_err" "${d}_code" "${d}spool/results/${d}_id.done"
        return 0
      fi
      sleep 0.1
    done
    wait "${d}_child"
    _status=${d}?
    printf '%s\n' "${d}_status" > "${d}_code"
    touch "${d}spool/results/${d}_id.done"
  else
    rm -f "${d}_work" "${d}_out" "${d}_err" "${d}_code" "${d}spool/results/${d}_id.done"
  fi
  rm -f "${d}_work"
}

write_beat
(
  while kill -0 "${d}app_pid" 2>/dev/null && [ ! -f "${d}spool/stop" ]; do
    write_beat
    sleep 0.5
  done
) &
hb_pid=${d}!
write_beat

idle=0
while kill -0 "${d}app_pid" 2>/dev/null && [ ! -f "${d}spool/stop" ]; do
  found=0
  for req in "${d}spool"/requests/*.req; do
    [ -f "${d}req" ] || continue
    name=${d}{req##*/}
    id=${d}{name%.req}
    work="${d}spool/requests/${d}id.run"
    # Claiming by rename keeps the next scan from launching the same request twice.
    mv -f "${d}req" "${d}work" 2>/dev/null || continue
    found=1
    idle=0
    run_request "${d}work" &
  done
  if [ "${d}found" -eq 0 ]; then
    active=0
    for work in "${d}spool"/requests/*.run; do
      [ -f "${d}work" ] || continue
      active=1
      break
    done
    if [ "${d}active" -eq 1 ]; then
      idle=0
    else
      idle=${d}((idle + 1))
      if [ "${d}idle" -ge __IDLE_TICKS__ ]; then
        break
      fi
    fi
    sleep 0.2
  else
    sleep 0.1
  fi
done
kill "${d}hb_pid" 2>/dev/null
wait 2>/dev/null
exit 0
""".trimIndent() + "\n")
                .replace("__SPOOL__", shQuote(spool))
                .replace("__APP_PID__", shQuote(appPid.toString()))
                .replace("__SHELL__", shQuote(shell))
                .replace("__IDLE_TICKS__", idleTicks)
        }
    }
}

private fun defaultStartSu(command: String, log: File): Process =
    startSuWithFallback(command, log)

/**
 * Starts `su -c command`, trying [candidates] in order and moving on only on IOException. A su
 * that starts but is denied exits on its own and is handled by the watcher's failed-request path.
 */
internal fun startSuWithFallback(
    command: String,
    log: File,
    candidates: List<String> = RootBridge.SU_CANDIDATES,
): Process {
    var failure: IOException? = null
    for (candidate in candidates) {
        try {
            return ProcessBuilder(candidate, "-c", command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                .start()
        } catch (error: IOException) {
            failure = error
        }
    }
    throw failure ?: IOException("no su candidate configured")
}
