package com.aurora.agent.service

import java.util.Base64

/**
 * The shell scripts behind background commands that keep running when Aurora is closed.
 *
 * A normal command runs as a child of the request Aurora sends to Termux, so it ends when that
 * request ends. A background command is different: one short request starts it detached in its own
 * folder (~/.aurora/jobs/<name>/), and Aurora then only watches that folder. Closing or restarting
 * Aurora cannot touch the command; when Aurora is back it finds the folder again and reads the result.
 *
 * Files in a job folder:
 *   cmd.sh      the command, exactly as the AI wrote it
 *   meta.json   what Aurora needs to finish the job later (checkpoint id, time limit, label)
 *   run.sh      the small runner that applies the time limit and records the result
 *   pid, cpid   the runner and the command's process ids
 *   out, err    standard output and standard error, written as the command runs
 *   exit        the exit code, written last (its presence means "finished")
 *   stopped     present when the user or the AI stopped the job
 *
 * This file only builds scripts and reads their answers, so it can be tested on a computer.
 */
object TermuxJobs {
    const val HOME = "/data/data/com.termux/files/home"

    /** How many bytes of each stream a finished job hands back. */
    const val OUTPUT_LIMIT = 400_000

    enum class Status { STARTED, FAILED, RUNNING, DONE, GONE, MISSING, STOPPED }

    /** A folder name that is the same for the same call after a restart, and safe inside a script. */
    fun name(chatId: String, callId: String): String {
        val chat = chatId.filter { it.isLetterOrDigit() && it.code < 128 }.take(12)
        val call = callId.map { if ((it.isLetterOrDigit() && it.code < 128) || it == '-' || it == '_') it else '_' }
            .joinToString("").takeLast(48)
        val n = if (chat.isEmpty()) call else "$chat-$call"
        return n.ifEmpty { "job" }
    }

    fun validName(name: String): Boolean = name.isNotEmpty() && name.length <= 80 && name.all {
        (it.isLetterOrDigit() && it.code < 128) || it == '-' || it == '_'
    }

    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun b64(s: String): String = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun fill(template: String, vararg pairs: Pair<String, String>): String {
        var out = template
        for ((k, v) in pairs) out = out.replace("@@$k@@", v)
        return out
    }

    private fun checked(name: String): String {
        require(validName(name)) { "Bad job name: $name" }
        return name
    }

    /**
     * A detached job keeps running after this call, perhaps while the user picks the phone up, and its priority
     * can't change once it has started. So it never starts above a mild nice value, even when the phone is idle
     * (burst): the job is not what the user is waiting at the screen for.
     */
    private fun detachedPlan(): Plan = Governor.current().let { if (it.nice < DETACHED_NICE) it.copy(nice = DETACHED_NICE) else it }

    private const val DETACHED_NICE = 5

    /**
     * Starts [command] detached in [cwd] with a limit of [timeoutSec] seconds. Prints
     * "AURORA_JOB started" once the runner is up, or "AURORA_JOB failed".
     */
    fun launch(name: String, command: String, cwd: String, timeoutSec: Int, metaJson: String): String = fill(
        LAUNCH,
        "NAME" to checked(name),
        "CMD" to b64(PerformanceShell.wrap(command, detachedPlan())),
        "META" to b64(metaJson),
        "RUNNER" to RUNNER,
        "LIMIT" to timeoutSec.coerceAtLeast(1).toString(),
        "CWD" to quote(cwd.ifBlank { HOME }),
    )

    /** Waits up to [seconds] for the job to stop running, then prints "AURORA_JOB <status>". */
    fun check(name: String, seconds: Int): String = fill(
        CHECK,
        "NAME" to checked(name),
        "SECS" to seconds.coerceIn(0, 600).toString(),
        "LIVENESS" to LIVENESS,
    )

    /**
     * Prints the job's output: its standard output on stdout, its standard error on stderr, and it
     * exits with the job's own exit code (255 if none was recorded).
     */
    fun read(name: String): String = fill(READ, "NAME" to checked(name), "LIMIT" to OUTPUT_LIMIT.toString())

    /** Asks the job to stop, then forces it after a few seconds. Prints "AURORA_JOB stopped". */
    fun stop(name: String): String = fill(STOP, "NAME" to checked(name), "LIVENESS" to LIVENESS)

    /** The meta.json written at launch, or nothing. */
    fun meta(name: String): String = "cat \"\$HOME/.aurora/jobs/${checked(name)}/meta.json\" 2>/dev/null"

    /** Whether the job was stopped on purpose, then removes its folder. */
    fun cleanup(name: String): String = "rm -rf \"\$HOME/.aurora/jobs/${checked(name)}\"; echo AURORA_JOB cleaned"

    /** True when the folder exists and holds a stop marker. */
    fun wasStopped(name: String): String =
        "[ -f \"\$HOME/.aurora/jobs/${checked(name)}/stopped\" ] && echo AURORA_JOB stopped || echo AURORA_JOB running"

    fun parseStatus(stdout: String): Status? {
        val word = Regex("AURORA_JOB (\\w+)").findAll(stdout).lastOrNull()?.groupValues?.get(1) ?: return null
        return when (word) {
            "started" -> Status.STARTED
            "failed" -> Status.FAILED
            "running" -> Status.RUNNING
            "done" -> Status.DONE
            "gone" -> Status.GONE
            "missing" -> Status.MISSING
            "stopped" -> Status.STOPPED
            else -> null
        }
    }

    private val RUNNER = """
J="${'$'}1"; LIM="${'$'}2"; CWD="${'$'}3"
echo ${'$'}${'$'} > "${'$'}J/pid.tmp" && mv "${'$'}J/pid.tmp" "${'$'}J/pid"
if ! cd "${'$'}CWD" 2>/dev/null; then
  : > "${'$'}J/out"
  echo "Folder ${'$'}CWD isn't reachable from Termux. Run termux-setup-storage in Termux and allow storage access." > "${'$'}J/err"
  echo 1 > "${'$'}J/exit.tmp"; mv "${'$'}J/exit.tmp" "${'$'}J/exit"; exit 1
fi
timeout -k 5 "${'$'}LIM" bash -lc "${'$'}(cat "${'$'}J/cmd.sh")" > "${'$'}J/out" 2> "${'$'}J/err" < /dev/null &
T=${'$'}!
echo "${'$'}T" > "${'$'}J/cpid"
trap ': > "${'$'}J/stopped"; kill -TERM "${'$'}T" 2>/dev/null' TERM INT HUP
wait "${'$'}T"; rc=${'$'}?
while kill -0 "${'$'}T" 2>/dev/null; do wait "${'$'}T"; rc=${'$'}?; done
echo "${'$'}rc" > "${'$'}J/exit.tmp" && mv "${'$'}J/exit.tmp" "${'$'}J/exit"
""".trim()

    private val LAUNCH = """
J="${'$'}HOME/.aurora/jobs/@@NAME@@"
mkdir -p "${'$'}HOME/.aurora/jobs" || { echo "AURORA_JOB failed"; exit 0; }
find "${'$'}HOME/.aurora/jobs" -mindepth 1 -maxdepth 1 -type d -mtime +7 -exec rm -rf {} + 2>/dev/null
rm -rf "${'$'}J"; mkdir -p "${'$'}J" || { echo "AURORA_JOB failed"; exit 0; }
printf '%s' '@@CMD@@' | base64 -d > "${'$'}J/cmd.sh"
printf '%s' '@@META@@' | base64 -d > "${'$'}J/meta.json"
cat > "${'$'}J/run.sh" <<'AURORA_RUNNER'
@@RUNNER@@
AURORA_RUNNER
S=""; command -v setsid >/dev/null 2>&1 && S=setsid
nohup ${'$'}S bash "${'$'}J/run.sh" "${'$'}J" @@LIMIT@@ @@CWD@@ >/dev/null 2>&1 </dev/null &
for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do [ -s "${'$'}J/pid" ] && break; sleep 0.2; done
if [ -s "${'$'}J/pid" ]; then echo "AURORA_JOB started"; else echo "AURORA_JOB failed"; fi
""".trim()

    /**
     * The shared helpers. They use only bash built-ins (read, kill -0, case), so asking "is it still
     * running?" starts no process at all. The older version started about five per second while it
     * waited (a sub-shell, cat, grep), which woke the CPU for nothing on a long wait.
     */
    private val LIVENESS = """
zombie() {
  local k v _
  while IFS=${'$'}' \t' read -r k v _; do
    if [ "${'$'}k" = "State:" ]; then case "${'$'}v" in Z*) return 0;; esac; return 1; fi
  done 2>/dev/null < "/proc/${'$'}1/status"
  return 1
}
alive() { [ -n "${'$'}1" ] && kill -0 "${'$'}1" 2>/dev/null && ! zombie "${'$'}1"; }
""".trim()

    private val CHECK = """
J="${'$'}HOME/.aurora/jobs/@@NAME@@"
@@LIVENESS@@
ST=missing
st() {
  if [ -f "${'$'}J/exit" ]; then ST=done; return; fi
  local p=""
  [ -s "${'$'}J/pid" ] && read -r p 2>/dev/null < "${'$'}J/pid"
  if [ -n "${'$'}p" ] && alive "${'$'}p"; then ST=running; return; fi
  if [ -d "${'$'}J" ]; then ST=gone; else ST=missing; fi
}
i=0
while [ "${'$'}i" -lt @@SECS@@ ]; do
  st; [ "${'$'}ST" != running ] && break
  sleep 1; i=${'$'}((i+1))
done
st
echo "AURORA_JOB ${'$'}ST"
""".trim()

    private val READ = """
J="${'$'}HOME/.aurora/jobs/@@NAME@@"
head -c @@LIMIT@@ "${'$'}J/out" 2>/dev/null
if [ "${'$'}(wc -c < "${'$'}J/out" 2>/dev/null || echo 0)" -gt @@LIMIT@@ ]; then printf '\n... (output cut at @@LIMIT@@ bytes; redirect to a file for the rest)\n'; fi
{ head -c @@LIMIT@@ "${'$'}J/err" 2>/dev/null; } >&2
rc="${'$'}(cat "${'$'}J/exit" 2>/dev/null)"; [ -n "${'$'}rc" ] || rc=255
exit "${'$'}rc"
""".trim()

    private val STOP = """
J="${'$'}HOME/.aurora/jobs/@@NAME@@"
@@LIVENESS@@
p=""; [ -s "${'$'}J/pid" ] && read -r p 2>/dev/null < "${'$'}J/pid"
if alive "${'$'}p"; then
  : > "${'$'}J/stopped"
  kill -TERM "${'$'}p" 2>/dev/null
  i=0; while [ "${'$'}i" -lt 16 ] && [ ! -f "${'$'}J/exit" ]; do sleep 0.5; i=${'$'}((i+1)); done
  if [ ! -f "${'$'}J/exit" ]; then
    c=""; [ -s "${'$'}J/cpid" ] && read -r c 2>/dev/null < "${'$'}J/cpid"
    [ -n "${'$'}c" ] && kill -KILL -- "-${'$'}c" 2>/dev/null
    kill -KILL "${'$'}p" 2>/dev/null
    echo 137 > "${'$'}J/exit"
  fi
fi
echo "AURORA_JOB stopped"
""".trim()
}
