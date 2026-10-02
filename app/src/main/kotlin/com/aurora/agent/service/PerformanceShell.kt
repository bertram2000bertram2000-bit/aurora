package com.aurora.agent.service

/**
 * Pacing for shell commands, decided per command by [Governor]. Existing environment settings are respected.
 *
 * Before 1.13 every command was lowered to nice +10 with two threads whatever the phone was doing. That made
 * the work the user was waiting for slower exactly when the phone was busy, and added nothing when it was idle.
 * Now a command runs at normal priority with the phone's cores when that is safe (see [GovernorPolicy]), and is
 * held back only when the phone is hot, low on battery or memory, or its screen is in use.
 */
object PerformanceShell {
    fun wrap(command: String, plan: Plan = Governor.current()): String = prelude(plan) + "\n" + command

    fun prelude(p: Plan): String {
        val renice = if (p.nice > 0) {
            // Only the hold-back tier also yields the disk: a build that is not needed right now should not queue ahead of the UI's reads.
            val io = if (p.nice >= 10) "\ncommand -v ionice >/dev/null 2>&1 && ionice -c 2 -n 7 -p \"§§\" >/dev/null 2>&1 || true" else ""
            "command -v renice >/dev/null 2>&1 && renice -n ${p.nice} -p \"§§\" >/dev/null 2>&1 || true" + io
        } else {
            ": # normal priority"
        }
        return TEMPLATE
            .replace("@@RENICE@@", renice)
            .replace("@@TIER@@", p.tier.label)
            .replace("@@NICE@@", p.nice.toString())
            .replace("@@JOBS@@", p.jobs.toString())
            .replace('§', '$')
    }

    private val TEMPLATE = """
        @@RENICE@@
        export TMPDIR="§{TMPDIR:-§{PREFIX:-/data/data/com.termux/files/usr}/tmp}"
        export AURORA_TIER="@@TIER@@" AURORA_JOBS="@@JOBS@@" AURORA_NICE="@@NICE@@"
        export OMP_NUM_THREADS="§{OMP_NUM_THREADS:-@@JOBS@@}" OPENBLAS_NUM_THREADS="§{OPENBLAS_NUM_THREADS:-@@JOBS@@}"
        export MKL_NUM_THREADS="§{MKL_NUM_THREADS:-@@JOBS@@}" NUMEXPR_NUM_THREADS="§{NUMEXPR_NUM_THREADS:-@@JOBS@@}"
        export MAKEFLAGS="§{MAKEFLAGS:--j@@JOBS@@}" CMAKE_BUILD_PARALLEL_LEVEL="§{CMAKE_BUILD_PARALLEL_LEVEL:-@@JOBS@@}"
        export CARGO_BUILD_JOBS="§{CARGO_BUILD_JOBS:-@@JOBS@@}" GOMAXPROCS="§{GOMAXPROCS:-@@JOBS@@}"
        export MAGICK_THREAD_LIMIT="§{MAGICK_THREAD_LIMIT:-@@JOBS@@}"
        if [ -z "§{RIPGREP_CONFIG_PATH:-}" ]; then
          _rg="§HOME/.aurora/rg-@@JOBS@@"
          [ -f "§_rg" ] || { mkdir -p "§HOME/.aurora" 2>/dev/null; printf -- '--threads=@@JOBS@@\n' > "§_rg" 2>/dev/null; }
          [ -f "§_rg" ] && export RIPGREP_CONFIG_PATH="§_rg"
          unset _rg
        fi
    """.trimIndent()
}
