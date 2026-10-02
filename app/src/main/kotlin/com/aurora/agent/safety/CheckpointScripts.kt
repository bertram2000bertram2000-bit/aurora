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
        # Work files (the folder walks' lists) go to TMPDIR, or to Termux's tmp folder when TMPDIR is not set. A shell that
        # is not Termux's (Shizuku's, a bare environment) has neither, and the Termux path cannot be created there, so
        # the work files then go beside the checkpoints, a folder this script has to be able to write anyway.
        T="§{TMPDIR:-§{PREFIX:-/data/data/com.termux/files/usr}/tmp}"
        if ! { mkdir -p -- "§T" 2>/dev/null && [ -d "§T" ] && [ -w "§T" ]; }; then
          T="§CPROOT/.tmp"; mkdir -p -- "§T" 2>/dev/null
        fi
        export TMPDIR="§T"; unset T
        # Priority is not set here: the command's own wrapper (Aurora's performance governor) has already decided how
        # hard the phone may be pushed, and everything started below inherits it.
        NICE=(env)
        # Dependency, cache and build-output folders inside a saved folder are regenerable and can be huge:
        # they are neither saved nor restored nor fingerprinted, and a revert leaves them where they are.
        HX=(); for h in node_modules .gradle build __pycache__ .venv venv .cache .pytest_cache .mypy_cache .next .dart_tool .trash .aurora-trash; do
          if [ "§{#HX[@]}" = 0 ]; then HX=(-name "§h"); else HX+=(-o -name "§h"); fi
        done
        # How many finds / tars may run at once (the governor sets AURORA_JOBS: all cores when the phone is idle, fewer when it is not).
        J="§{AURORA_JOBS:-4}"; case "§J" in ''|*[!0-9]*) J=4;; esac
        [ "§J" -lt 1 ] && J=1; [ "§J" -gt 8 ] && J=8
        # Fingerprints of versions 1 and 2 (one find, newline-separated), kept so checkpoints made before 1.13 can still be checked.
        fp1() {
          if [ -e "§1" ] || [ -L "§1" ]; then
            local fmt='%P\t%y\t%s\t%Ts\t%l\n'
            [ "§{FP_VERSION:-1}" = 2 ] && fmt='%P\t%y\t%s\t%T@\t%l\t%m\n'
            find "§1" \( -type d \( "§{HX[@]}" \) ! -samefile "§1" -prune \) -o \( -type d -printf '%P\td\n' \) -o \( -printf "§fmt" \) 2>/dev/null | LC_ALL=C sort | sha256sum | cut -d' ' -f1
          else
            echo absent
          fi
        }
        # walk ROOT DIR LISTS: one pass over a folder (not a symlink), by several finds at once when it is wide enough.
        #   DIR/fp     the version-3 fingerprint (records end in NUL, so no file name can confuse it)
        #   DIR/rc     0, 1 when something could not be read, or 124 when a find ran out of time (AURORA_WALK_TIMEOUT seconds; 0 = no limit)
        #   with LISTS=1 also DIR/dirs and DIR/files (NUL-separated names for tar -C ROOT) and DIR/kb (apparent KB of the files)
        # The top levels are listed first; once there are enough folders (or five levels) every deeper folder is a job. The
        # result is the same however it is split: it is sorted afterwards.
        walk() {
          ( cd -- "§1" || exit 1; walk_in "§2" "§{3:-0}" )
        }
        walk_in() {
          local W="§1" lists="§2" T="§{AURORA_WALK_TIMEOUT:-0}"
          local FF='\t%y\t%s\t%T@\t%l\t%m\0'
          mkdir -p -- "§W"; : > "§W/x.kb"; : > "§W/x.fp"; : > "§W/x.dl"; : > "§W/x.fl"
          scan() {
            local tag="§1" depth="§2"; shift 2
            local extra=() dl=() fl=()
            [ "§depth" = 1 ] && extra=(-maxdepth 1)
            if [ "§lists" = 1 ]; then dl=(-fprint0 "§W/§tag.dl"); fl=(-fprint0 "§W/§tag.fl" -fprintf "§W/§tag.kb" '%s\n'); fi
            timeout "§T" find "§@" -mindepth 1 "§{extra[@]}" \( -type d \( "§{HX[@]}" \) -prune \) -o \
              \( -type d -fprint0 "§W/§tag.next" -fprintf "§W/§tag.fp" '%p\td\0' "§{dl[@]}" \) -o \
              \( ! -type d -fprintf "§W/§tag.fp" "%p§FF" "§{fl[@]}" \) 2>/dev/null
            echo "§?" > "§W/§tag.rc"
          }
          local leaves=() kids=() frontier=(.) level=0
          if [ "§J" -le 1 ]; then
            leaves=(.)
          else
            while :; do
              scan "L§level" 1 "§{frontier[@]}"
              mapfile -d '' -t kids < "§W/L§level.next"
              [ "§{#kids[@]}" -eq 0 ] && break
              level=§((level+1))
              if [ "§{#kids[@]}" -ge §((J*3)) ] || [ "§level" -ge 5 ]; then leaves=("§{kids[@]}"); break; fi
              frontier=("§{kids[@]}")
            done
          fi
          if [ "§{#leaves[@]}" -gt 0 ]; then
            local groups=§((J*2)); [ "§groups" -gt "§{#leaves[@]}" ] && groups="§{#leaves[@]}"
            local per=§(( (§{#leaves[@]} + 399) / 400 )); [ "§per" -gt "§groups" ] && groups="§per"
            [ "§J" -le 1 ] && groups=1
            local k i grp
            for ((k=0; k<groups; k++)); do
              grp=(); for ((i=k; i<§{#leaves[@]}; i+=groups)); do grp+=("§{leaves[i]}"); done
              while [ "§(jobs -rp | wc -l)" -ge "§J" ]; do wait -n 2>/dev/null || true; done
              scan "S§k" 0 "§{grp[@]}" &
            done
            wait
          fi
          local rc=0 f v
          for f in "§W"/*.rc; do
            [ -e "§f" ] || continue
            v="§(cat "§f")"
            if [ "§v" = 124 ]; then rc=124; elif [ "§v" != 0 ] && [ "§rc" != 124 ]; then rc=1; fi
          done
          echo "§rc" > "§W/rc"
          { printf '\td\0'; cat "§W"/*.fp | cut -z -b3-; } | LC_ALL=C sort -z | sha256sum | cut -d' ' -f1 > "§W/fp"
          if [ "§lists" = 1 ]; then
            # Folders in reverse name order: every folder comes after everything inside it, so when tar sets a folder's
            # permissions and times (its last act on it) nothing is created in it afterwards.
            { printf '.\0'; cat "§W"/*.dl; } | LC_ALL=C sort -z -r > "§W/dirs"
            cat "§W"/*.fl > "§W/files"
            cat "§W"/*.kb | awk '{s+=§1} END{printf "%d\n", (s+1023)/1024}' > "§W/kb"
          fi
        }
        # Version-3 fingerprint of a root of any kind.
        fp3() {
          local W
          if [ -d "§1" ] && [ ! -L "§1" ]; then
            # A walk that cannot even start must not look like a folder that is the same as before: this value never
            # equals a fingerprint or itself, so the caller sees "changed" (seal), "later changes" (revert) or "differs".
            W="§(mktemp -d "§TMPDIR/aurora-walk.XXXXXX" 2>/dev/null)" || { echo "unreadable-§§-§RANDOM-§SECONDS"; return 0; }
            walk "§1" "§W" 0
            cat "§W/fp" 2>/dev/null || echo "unreadable-§§-§RANDOM-§SECONDS"; rm -rf -- "§W"
          elif [ -e "§1" ] || [ -L "§1" ]; then
            find "§1" -maxdepth 0 -printf '\t%y\t%s\t%T@\t%l\t%m\0' 2>/dev/null | LC_ALL=C sort -z | sha256sum | cut -d' ' -f1
          else
            echo absent
          fi
        }
        fp() { if [ "§{FP_VERSION:-1}" -ge 3 ]; then fp3 "§1"; else fp1 "§1"; fi; }
    """

    fun snapshot(id: String, roots: List<String>, cwd: String?, command: String, limits: Limits = Limits(), mode: Mode = Mode.FULL): String {
        require(validId(id)) { "bad checkpoint id" }
        val rootList = CommandGuard.collapse(roots).joinToString(" ") { shq(it) }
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
            DX=(); TX=(); for h in node_modules .gradle build __pycache__ .venv venv .cache .pytest_cache .mypy_cache .next .dart_tool .trash .aurora-trash; do DX+=("--exclude=*/§h"); TX+=("--exclude=*/§h"); done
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
                  pkb=§(timeout 3 "§{NICE[@]}" du -sk --apparent-size "§{DX[@]}" -- "§root" 2>/dev/null | tail -n 1 | cut -f1)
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
            # A write through a file symlink changes its target. A link-only archive would promise false Undo.
            for root in $rootList; do
              if [ -L "§root" ]; then
                target=§(readlink -f -- "§root" 2>/dev/null); covered=0
                for saved in $rootList; do
                  [ "§saved" = "§root" ] && continue
                  case "§target" in "§saved"|"§saved"/*) covered=1;; esac
                done
                [ "§covered" = 1 ] || fail "ERR symbolic-link target is not covered: §root; include its resolved target in backup_paths" 95
              fi
            done
            : > "§CP/meta"; : > "§CP/before"
            FP_VERSION=3; printf '3\n' > "§CP/fp-version"
            # pack_dir N ROOT WK: saves a folder as tar files that revert unpacks into ROOT. The lists come from the walk, so
            # nothing is walked twice. A wide folder is archived by several tars at once (file opens on shared storage are
            # slow one by one and parallel when there are many). Folders go last, so their permissions and times are applied
            # after what is inside them.
            pack_dir() {
              local n="§1" root="§2" W="§3" nf k i part p rc=0 pids=()
              nf="§(tr -cd '\0' < "§W/files" | wc -c)"
              k=1
              if [ "§nf" -gt 400 ]; then k=§(( (nf + 199) / 200 )); [ "§k" -gt "§J" ] && k="§J"; fi
              rm -f "§CP"/tar§n.*err
              if [ "§k" -le 1 ]; then
                tar --format=pax -C "§root" --null --no-recursion -T "§W/files" -T "§W/dirs" -cpf "§CP/r§n.tar" 2>"§CP/tar§n.err" || rc=§?
                printf '0\n' > "§CP/dl§n"
                return "§rc"
              fi
              split -t '\0' -n "l/§k" "§W/files" "§W/part." || return 1
              # The folders' own archive is made alongside the others.
              tar --format=pax -C "§root" --null --no-recursion -T "§W/dirs" -cpf "§CP/r§n.tar" 2>"§CP/tar§n.err" &
              pids+=("§!")
              i=0
              for part in "§W"/part.*; do
                i=§((i+1))
                tar --format=pax -C "§root" --null --no-recursion -T "§part" -cpf "§CP/r§n.p§i.tar" 2>"§CP/tar§n.§i.err" &
                pids+=("§!")
              done
              for p in "§{pids[@]}"; do wait "§p" || rc=§?; done
              printf '%s\n' "§i" > "§CP/dl§n"
              return "§rc"
            }
            total=0; n=0
            for root in $rootList; do
              n=§((n+1))
              fpv=absent
              if [ -e "§root" ] || [ -L "§root" ]; then
                parent=§(dirname -- "§root"); name=§(basename -- "§root")
                isdir=0; if [ -d "§root" ] && [ ! -L "§root" ]; then isdir=1; fi
                if [ "§isdir" = 1 ]; then
                  # One pass over the folder gives its size, its fingerprint and the list of what to save.
                  WK="§CP/walk§n"
                  AURORA_WALK_TIMEOUT=30 walk "§root" "§WK" 1
                  wrc="§(cat "§WK/rc" 2>/dev/null)"
                  if [ "§wrc" != 0 ]; then fail "ERR could not measure §root within 30 seconds or read all entries; use a narrower backup path" 94; fi
                  kb="§(cat "§WK/kb" 2>/dev/null)"
                else
                  # Apparent bytes, not FUSE allocation blocks. Bound each estimate; a failed walk is not zero bytes.
                  kb=§(set -o pipefail; cd -- "§parent" || exit 1; timeout 20 "§{NICE[@]}" du -sk --apparent-size "§{DX[@]}" -- "§name" 2>"§CP/size.err" | tail -n 1 | cut -f1); rc=§?
                  if [ "§rc" != 0 ]; then fail "ERR could not measure §root within 20 seconds or read all entries; use a narrower backup path: §(head -c 200 "§CP/size.err" | tr '\n\t' '  ')" 94; fi
                fi
                case "§kb" in ''|*[!0-9]*) fail "ERR invalid size for §root" 94;; esac
                total=§((total+kb))
                if [ "§total" -gt "§MAXTOTAL" ]; then fail "TOOBIG §root (§{kb} KB; limit §{MAXTOTAL} KB in total)" 91; fi
                free=§(df -k -- "§CPROOT" 2>/dev/null | awk 'NR==2{print §4}')
                if [ -n "§free" ] && [ "§free" -lt §((total*2+204800)) ]; then fail "NOSPACE only §{free} KB free" 92; fi
                if [ "§isdir" = 1 ]; then
                  pack_dir "§n" "§root" "§WK"; rc=§?
                  fpv="§(cat "§WK/fp")"; rm -rf -- "§WK"
                else
                  tar --format=pax -C "§parent" -cpf "§CP/r§n.tar" "§{TX[@]}" -- "§name" 2>"§CP/tar§n.err"; rc=§?
                  fpv="§(fp "§root")"
                fi
                if [ "§rc" != 0 ]; then fail "ERR incomplete snapshot; tar failed for §root: §(cat "§CP"/tar§n.*err 2>/dev/null | head -c 300 | tr '\n\t' '  ')" 93; fi
                rm -f "§CP"/tar§n.*err
                printf 'present\t%s\n' "§root" >> "§CP/meta"
              else
                printf 'absent\t%s\n' "§root" >> "§CP/meta"
              fi
              printf 'fp\t%s\t%s\n' "§root" "§fpv" >> "§CP/before"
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
            FP_VERSION=1; [ -f "§CP/fp-version" ] && read -r FP_VERSION < "§CP/fp-version"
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
            FP_VERSION=1; [ -f "§CP/fp-version" ] && read -r FP_VERSION < "§CP/fp-version"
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
                if [ -f "§CP/dl§i" ]; then
                  # A folder saved by version 1.13 or later: the tars hold its contents, so unpack them into a fresh folder.
                  # Every part must be there; the one with the folders in it comes last.
                  chunks=§(head -n 1 "§CP/dl§i"); rc=0; k=1
                  while [ "§k" -le "§chunks" ]; do [ -f "§CP/r§i.p§k.tar" ] || rc=3; k=§((k+1)); done
                  [ -f "§CP/r§i.tar" ] || rc=3
                  if [ "§rc" = 0 ]; then
                    mkdir -p -- "§root"
                    { k=1; while [ "§k" -le "§chunks" ]; do cat -- "§CP/r§i.p§k.tar"; k=§((k+1)); done; cat -- "§CP/r§i.tar"; } | tar -C "§root" -xpif - --no-same-owner 2>"§CP/untar§i.err"; rc=§?
                  else
                    echo "part of the saved archive is missing" > "§CP/untar§i.err"
                  fi
                else
                  mkdir -p -- "§parent"
                  tar -C "§parent" -xpf "§CP/r§i.tar" --no-same-owner 2>"§CP/untar§i.err"; rc=§?
                fi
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
