package com.aurora.agent.safety

import java.util.Random

/*
 * The bash that makes a command revertible. It runs in Termux, because Termux (not Aurora) owns the
 * files a command changes.
 *
 *  snapshot  before the command: saves every root (a file or folder) as a tar archive, or notes that it
 *            did not exist, plus a fingerprint of what is there.
 *  seal      after the command: fingerprints the roots again. If nothing changed the checkpoint is
 *            dropped; otherwise the new fingerprint is kept so a later revert can tell whether someone
 *            changed things again since.
 *  watch     for a command the AI says only reads, on a folder too big to copy quickly: nothing is saved. A marker
 *            file is made instead, and [seal] lists everything that changed after it (new, modified, deleted or
 *            renamed things all move a file's or its folder's modification or change time). That finds a wrong
 *            "only reads" after the fact; it cannot undo it.
 *  revert    puts every root back exactly as it was. What it replaces is moved aside, never deleted, so a
 *            revert can itself be taken back. It refuses to overwrite changes made after the command
 *            unless forced.
 *
 * Scripts print result lines that start with "AURORA:"; [parse] reads them.
 * In the script text, § stands for a dollar sign (so Kotlin does not treat bash variables as templates).
 */
object CheckpointScripts {

    class Limits(
        /** Largest single root and largest total to snapshot, in KB. A bigger one is refused, not skipped. */
        val maxTotalKb: Long = 1_572_864,
        /** How many checkpoints to keep. */
        val keep: Int = 40,
        /** Largest size of all checkpoints together, in KB; the oldest go first. */
        val storeKb: Long = 4_194_304,
        /** A command that claims to only read gets a real snapshot up to this size (KB); a bigger folder is only watched. */
        val smallKb: Long = 8_192,
    )

    /**
     * FULL: always save the roots (a command that may write). AUTO: save them if they are small, otherwise watch them
     * (a command that claims to only read). WATCH: watch without measuring first (the folder was already found big).
     */
    enum class Mode { FULL, AUTO, WATCH }

    private val ID = Regex("cp-[0-9]{14}-[0-9a-f]{6}")

    fun newId(): String = "cp-" + System.currentTimeMillis().toString().padStart(14, '0') + "-" +
        Random().nextInt(0xFFFFFF).toString(16).padStart(6, '0')

    fun validId(id: String) = ID.matches(id)

    private fun shq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun fix(script: String) = script.trimIndent().replace('§', '$')

    private const val COMMON = """
        set -u
        CPROOT="§{AURORA_CP_ROOT:-§HOME/.aurora/checkpoints}"
        # Walking a big folder is background work: lowest priority, so the screen and the command itself are not slowed.
        NICE=(env); command -v nice >/dev/null 2>&1 && NICE=(nice -n 10)
        # Dependency, cache and build-output folders inside a saved folder are regenerable and can be huge:
        # they are neither saved nor restored nor fingerprinted, and a revert leaves them where they are.
        HX=(); for h in node_modules .gradle build __pycache__ .venv venv .cache .pytest_cache .mypy_cache .next .dart_tool; do
          if [ "§{#HX[@]}" = 0 ]; then HX=(-name "§h"); else HX+=(-o -name "§h"); fi
        done
        fp() {
          if [ -e "§1" ] || [ -L "§1" ]; then
            find "§1" \( -type d \( "§{HX[@]}" \) ! -samefile "§1" -prune \) -o \( -type d -printf '%P\td\n' \) -o \( -printf '%P\t%y\t%s\t%Ts\t%l\n' \) 2>/dev/null | LC_ALL=C sort | sha256sum | cut -d' ' -f1
          else
            echo absent
          fi
        }
    """

    fun snapshot(id: String, roots: List<String>, cwd: String?, command: String, limits: Limits = Limits(), mode: Mode = Mode.FULL): String {
        require(validId(id)) { "bad checkpoint id" }
        val rootList = roots.joinToString(" ") { shq(it) }
        val info = command.lineSequence().firstOrNull().orEmpty().replace('\t', ' ').take(300)
        return fix(
            COMMON + """
            ID=${shq(id)}
            CP="§CPROOT/§ID"
            MAXTOTAL=${limits.maxTotalKb}
            KEEP=${limits.keep}
            STOREKB=${limits.storeKb}
            SMALLKB=${limits.smallKb}
            MODE=${mode.name}
            fail() { echo "AURORA:§1"; rm -rf -- "§CP"; exit "§2"; }
            [ -n "§CPROOT" ] || fail "ERR no checkpoint folder" 90
            mkdir -p -- "§CPROOT" "§CP" || fail "ERR cannot create the checkpoint folder" 90
            DX=(); TX=(); for h in node_modules .gradle build __pycache__ .venv venv .cache .pytest_cache .mypy_cache .next .dart_tool; do DX+=("--exclude=§h"); TX+=("--exclude=*/§h"); done
            cnt=0
            for root in $rootList; do
              cnt=§((cnt+1))
              case "§root" in /*) ;; *) fail "ERR not an absolute path: §root" 90;; esac
              case "§root" in *§'\t'*|*§'\n'*) fail "ERR unusual file name: §root" 90;; esac
            done
            # A command that only claims to read does not get its whole folder copied: a small one is saved (so a wrong
            # claim can be undone), a big one is watched (so a wrong claim is noticed). The size check is cut off after 3 s.
            watch=0
            if [ "§MODE" = WATCH ]; then watch=1
            elif [ "§MODE" = AUTO ]; then
              psum=0
              for root in $rootList; do
                if [ -e "§root" ] || [ -L "§root" ]; then
                  pkb=§(timeout 3 "§{NICE[@]}" du -sk "§{DX[@]}" -- "§root" 2>/dev/null | tail -n 1 | cut -f1)
                  if [ -z "§pkb" ]; then watch=1; break; fi
                  psum=§((psum+pkb))
                  if [ "§psum" -gt "§SMALLKB" ]; then watch=1; break; fi
                fi
              done
            fi
            if [ "§watch" = 1 ]; then
              : > "§CP/watch"
              for root in $rootList; do
                if [ -e "§root" ] || [ -L "§root" ]; then printf 'present\t%s\n' "§root" >> "§CP/watch"; else printf 'absent\t%s\n' "§root" >> "§CP/watch"; fi
              done
              : > "§CP/mark"
              echo "AURORA:WATCH §cnt"
              exit 0
            fi
            : > "§CP/meta"; : > "§CP/before"
            total=0; n=0
            for root in $rootList; do
              n=§((n+1))
              if [ -e "§root" ] || [ -L "§root" ]; then
                kb=§(du -sk "§{DX[@]}" -- "§root" 2>/dev/null | tail -n 1 | cut -f1); kb=§{kb:-0}
                total=§((total+kb))
                if [ "§total" -gt "§MAXTOTAL" ]; then fail "TOOBIG §root (§{kb} KB; limit §{MAXTOTAL} KB in total)" 91; fi
                free=§(df -k -- "§CPROOT" 2>/dev/null | awk 'NR==2{print §4}')
                if [ -n "§free" ] && [ "§free" -lt §((total*2+204800)) ]; then fail "NOSPACE only §{free} KB free" 92; fi
                parent=§(dirname -- "§root"); name=§(basename -- "§root")
                tar -C "§parent" -cpf "§CP/r§n.tar" "§{TX[@]}" -- "§name" 2>"§CP/tar§n.err"; rc=§?
                if [ "§rc" -gt 1 ]; then fail "ERR tar failed for §root: §(head -c 300 "§CP/tar§n.err" | tr '\n\t' '  ')" 93; fi
                rm -f "§CP/tar§n.err"
                printf 'present\t%s\n' "§root" >> "§CP/meta"
              else
                printf 'absent\t%s\n' "§root" >> "§CP/meta"
              fi
              printf 'fp\t%s\t%s\n' "§root" "§(fp "§root")" >> "§CP/before"
            done
            printf 'time\t%s\ncwd\t%s\ncmd\t%s\n' "§(date +%s)" ${shq(cwd.orEmpty())} ${shq(info)} > "§CP/info"
            # Keep the store bounded: oldest checkpoints go first (and what their reverts moved aside).
            drop() { [ -f "§CPROOT/§1/replaced" ] && while IFS= read -r r; do rm -rf -- "§r"; done < "§CPROOT/§1/replaced"; rm -rf -- "§CPROOT/§1"; }
            for old in §(ls -1 "§CPROOT" 2>/dev/null | grep '^cp-' | sort | head -n -§KEEP); do [ "§old" = "§ID" ] || drop "§old"; done
            while [ §(du -sk "§CPROOT" 2>/dev/null | cut -f1) -gt "§STOREKB" ]; do
              old=§(ls -1 "§CPROOT" | grep '^cp-' | sort | head -n 1)
              [ -n "§old" ] && [ "§old" != "§ID" ] || break
              drop "§old"
            done
            echo "AURORA:OK §n §total"
            """,
        )
    }

    /**
     * After the command. A saved checkpoint: unchanged roots drop it, otherwise the final fingerprint is recorded.
     * A watched one (see [Mode]): lists what changed since the marker, then goes away, since there is nothing to restore.
     */
    fun seal(id: String): String {
        require(validId(id)) { "bad checkpoint id" }
        return fix(
            COMMON + """
            ID=${shq(id)}
            CP="§CPROOT/§ID"
            TAB="§(printf '\t')"
            if [ -f "§CP/watch" ]; then
              [ -f "§CP/mark" ] || { echo "AURORA:MISSING"; exit 80; }
              found=0; unverified=0
              while IFS="§TAB" read -r state root; do
                if [ "§state" = absent ]; then
                  if [ -e "§root" ] || [ -L "§root" ]; then printf 'AURORA:TOUCHED %s\n' "§root"; found=§((found+1)); fi
                  continue
                fi
                if [ ! -e "§root" ] && [ ! -L "§root" ]; then printf 'AURORA:TOUCHED %s\n' "§root"; found=§((found+1)); continue; fi
                # New, changed, deleted and renamed things all change the modification or change time of a file or its folder.
                # git's own refreshing of its index does not count.
                timeout 20 "§{NICE[@]}" find "§root" \( -path "§CPROOT" -o -path '*/.git/index' -o -path '*/.git/index.lock' -o \( -type d \( "§{HX[@]}" \) ! -samefile "§root" \) \) -prune -o \( -newer "§CP/mark" -o -cnewer "§CP/mark" \) -print > "§CP/touched" 2>/dev/null
                [ "§?" = 124 ] && unverified=1
                while IFS= read -r p; do
                  # A folder that changed only because a cache or build folder (or git's index) appeared in it is not a finding.
                  if [ -d "§p" ] && [ ! -L "§p" ] && [ -n "§(find "§p" -mindepth 1 -maxdepth 1 \( "§{HX[@]}" -o -name index -o -name index.lock \) \( -newer "§CP/mark" -o -cnewer "§CP/mark" \) -print -quit 2>/dev/null)" ]; then continue; fi
                  found=§((found+1))
                  [ "§found" -le 20 ] && printf 'AURORA:TOUCHED %s\n' "§p"
                done < "§CP/touched"
              done < "§CP/watch"
              rm -rf -- "§CP"
              [ "§found" -gt 0 ] && echo "AURORA:VIOLATION §found"
              [ "§unverified" = 1 ] && echo "AURORA:UNVERIFIED"
              [ "§found" = 0 ] && [ "§unverified" = 0 ] && echo "AURORA:UNCHANGED"
              exit 0
            fi
            [ -f "§CP/before" ] || { echo "AURORA:MISSING"; exit 80; }
            : > "§CP/after"
            same=1; changed=""
            while IFS="§TAB" read -r tag root hash; do
              [ "§tag" = fp ] || continue
              now=§(fp "§root")
              printf 'fp\t%s\t%s\n' "§root" "§now" >> "§CP/after"
              if [ "§now" != "§hash" ]; then same=0; changed="§changed§root;"; fi
            done < "§CP/before"
            if [ "§same" = 1 ]; then rm -rf -- "§CP"; echo "AURORA:UNCHANGED"; else echo "AURORA:CHANGED §changed"; fi
            """,
        )
    }

    fun revert(id: String, force: Boolean): String {
        require(validId(id)) { "bad checkpoint id" }
        return fix(
            COMMON + """
            ID=${shq(id)}
            FORCE=${if (force) 1 else 0}
            CP="§CPROOT/§ID"
            TAB="§(printf '\t')"
            [ -f "§CP/meta" ] || { echo "AURORA:MISSING"; exit 80; }
            if [ -f "§CP/reverted" ]; then echo "AURORA:ALREADY"; exit 0; fi
            if [ "§FORCE" != 1 ] && [ -f "§CP/after" ]; then
              bad=0
              while IFS="§TAB" read -r tag root hash; do
                [ "§tag" = fp ] || continue
                if [ "§(fp "§root")" != "§hash" ]; then echo "AURORA:LATER §root"; bad=1; fi
              done < "§CP/after"
              [ "§bad" = 0 ] || exit 81
            fi
            i=0; fail=0
            while IFS="§TAB" read -r state root; do
              i=§((i+1))
              case "§root" in /*) ;; *) echo "AURORA:ERR not an absolute path: §root"; fail=1; continue;; esac
              case "§root" in /|"§HOME"|/storage|/storage/emulated|/storage/emulated/0|/sdcard|/data|/data/data) echo "AURORA:ERR refusing to replace §root"; fail=1; continue;; esac
              parent=§(dirname -- "§root"); name=§(basename -- "§root")
              aside=""
              if [ -e "§root" ] || [ -L "§root" ]; then
                if [ "§(stat -c %d "§CP" 2>/dev/null)" = "§(stat -c %d "§parent" 2>/dev/null)" ]; then
                  aside="§CP/replaced-§i"
                else
                  aside="§parent/.aurora-replaced-§ID-§i"
                fi
                rm -rf -- "§aside"
                mv -- "§root" "§aside" || { echo "AURORA:ERR could not move §root aside"; fail=1; continue; }
                printf '%s\n' "§aside" >> "§CP/replaced"
              fi
              if [ "§state" = present ]; then
                mkdir -p -- "§parent"
                tar -C "§parent" -xpf "§CP/r§i.tar" --no-same-owner 2>"§CP/untar§i.err"; rc=§?
                if [ "§rc" -gt 1 ]; then
                  rm -rf -- "§root"; [ -n "§aside" ] && mv -- "§aside" "§root"
                  echo "AURORA:ERR could not restore §root: §(head -c 300 "§CP/untar§i.err" | tr '\n\t' '  ')"; fail=1; continue
                fi
                rm -f "§CP/untar§i.err"
              fi
              # Dependency/cache/build folders were not saved: carry the current ones over into the restored folder.
              if [ "§state" = present ] && [ -n "§aside" ] && [ -d "§aside" ] && [ ! -L "§aside" ] && [ -d "§root" ]; then
                find "§aside" -mindepth 1 -type d \( "§{HX[@]}" \) -prune -print > "§CP/heavy§i" 2>/dev/null
                while IFS= read -r d; do
                  rel="§{d#§aside/}"
                  [ -e "§root/§rel" ] || [ -L "§root/§rel" ] && continue
                  [ -d "§root/§(dirname -- "§rel")" ] || continue
                  mv -- "§d" "§root/§rel" 2>/dev/null
                done < "§CP/heavy§i"
                rm -f "§CP/heavy§i"
              fi
              [ -z "§aside" ] || echo "AURORA:KEPT §aside"
              echo "AURORA:RESTORED §root"
            done < "§CP/meta"
            if [ "§fail" != 0 ]; then echo "AURORA:PARTIAL"; exit 1; fi
            diff=0
            while IFS="§TAB" read -r tag root hash; do
              [ "§tag" = fp ] || continue
              if [ "§(fp "§root")" != "§hash" ]; then echo "AURORA:DIFF §root"; diff=1; fi
            done < "§CP/before"
            : > "§CP/reverted"
            if [ "§diff" = 0 ]; then echo "AURORA:OK exact"; else echo "AURORA:OK approximate"; fi
            """,
        )
    }

    fun list(limit: Int = 30): String = fix(
        COMMON + """
        ls -1 "§CPROOT" 2>/dev/null | grep '^cp-' | sort -r | head -n $limit | while IFS= read -r id; do
          d="§CPROOT/§id"
          [ -f "§d/meta" ] || continue
          t=§(awk -F'\t' '§1=="time"{print §2}' "§d/info" 2>/dev/null)
          c=§(awk -F'\t' '§1=="cmd"{print §2}' "§d/info" 2>/dev/null)
          roots=§(grep -c . "§d/meta" 2>/dev/null)
          st=active; [ -f "§d/reverted" ] && st=reverted
          printf 'AURORA:CP\t%s\t%s\t%s\t%s\t%s\n' "§id" "§{t:-0}" "§{roots:-0}" "§st" "§c"
        done
        echo "AURORA:END"
        """,
    )

    fun readHead(path: String, maxBytes: Int = 100_000) = "head -c $maxBytes -- ${shq(path)} 2>/dev/null"

    private const val HEAD_MARK = "@@AURORA-HEAD@@"

    /** The first bytes of several files in ONE Termux call (each call costs a round trip). */
    fun readHeads(paths: List<String>, maxBytes: Int = 100_000): String =
        "i=0; for f in ${paths.joinToString(" ") { shq(it) }}; do printf '\\n$HEAD_MARK %s\\n' \"\$i\"; head -c $maxBytes -- \"\$f\" 2>/dev/null; i=\$((i+1)); done"

    /** The text of each file asked for with [readHeads], in the same order (empty when unreadable). */
    fun parseHeads(stdout: String, count: Int): List<String> {
        val out = MutableList(count) { "" }
        val parts = stdout.split("\n$HEAD_MARK ")
        for (part in parts.drop(1)) {
            val idx = part.substringBefore('\n').trim().toIntOrNull() ?: continue
            if (idx in 0 until count) out[idx] = part.substringAfter('\n', "")
        }
        return out
    }

    // ------------------------------------------------------------------ reading the replies

    class Reply(val lines: List<String>) {
        private fun starting(tag: String) = lines.filter { it.startsWith("AURORA:$tag") }
        val ok: Boolean get() = lines.any { it.startsWith("AURORA:OK") }
        val exact: Boolean get() = lines.any { it == "AURORA:OK exact" }
        val unchanged: Boolean get() = lines.any { it == "AURORA:UNCHANGED" }
        val changedRoots: List<String> get() = starting("CHANGED").flatMap { it.removePrefix("AURORA:CHANGED").trim().split(';') }.filter { it.isNotBlank() }
        val already: Boolean get() = lines.any { it == "AURORA:ALREADY" }
        val missing: Boolean get() = lines.any { it == "AURORA:MISSING" }
        val later: List<String> get() = starting("LATER").map { it.removePrefix("AURORA:LATER").trim() }
        val restored: List<String> get() = starting("RESTORED").map { it.removePrefix("AURORA:RESTORED").trim() }
        val kept: List<String> get() = starting("KEPT").map { it.removePrefix("AURORA:KEPT").trim() }
        val diffs: List<String> get() = starting("DIFF").map { it.removePrefix("AURORA:DIFF").trim() }
        val tooBig: String? get() = starting("TOOBIG").firstOrNull()?.removePrefix("AURORA:TOOBIG")?.trim()
        val error: String? get() = starting("ERR").firstOrNull()?.removePrefix("AURORA:ERR")?.trim()
            ?: starting("NOSPACE").firstOrNull()?.let { "not enough free space (" + it.removePrefix("AURORA:NOSPACE").trim() + ")" }
        val snapshotRoots: Int? get() = lines.firstOrNull { it.startsWith("AURORA:OK ") && it.removePrefix("AURORA:OK ").first().isDigit() }
            ?.removePrefix("AURORA:OK ")?.substringBefore(' ')?.toIntOrNull()
        val partial: Boolean get() = lines.any { it == "AURORA:PARTIAL" }
        /** The roots are being watched, not saved (see [Mode]). */
        val watching: Boolean get() = lines.any { it.startsWith("AURORA:WATCH ") }
        /** After a watched command: what changed (at most 20 of them), and how many in all. */
        val touched: List<String> get() = starting("TOUCHED").map { it.removePrefix("AURORA:TOUCHED").trim() }.filter { it.isNotEmpty() }
        val violation: Boolean get() = lines.any { it.startsWith("AURORA:VIOLATION") }
        val touchedCount: Int get() = starting("VIOLATION").firstOrNull()?.removePrefix("AURORA:VIOLATION")?.trim()?.toIntOrNull() ?: touched.size
        /** The check after a watched command ran out of time, so it cannot say that nothing changed. */
        val unverified: Boolean get() = lines.any { it == "AURORA:UNVERIFIED" }
    }

    fun parse(stdout: String): Reply = Reply(stdout.lineSequence().map { it.trimEnd() }.filter { it.startsWith("AURORA:") }.toList())

    data class Entry(val id: String, val time: Long, val roots: Int, val state: String, val command: String)

    fun parseList(stdout: String): List<Entry> = stdout.lineSequence().filter { it.startsWith("AURORA:CP\t") }.mapNotNull { line ->
        val f = line.split('\t')
        if (f.size < 6) null else Entry(f[1], f[2].toLongOrNull() ?: 0L, f[3].toIntOrNull() ?: 0, f[4], f.drop(5).joinToString("\t"))
    }.toList()
}
