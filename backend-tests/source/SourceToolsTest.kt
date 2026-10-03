import android.content.StubContext
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.tools.SourceTools
import java.io.File
import java.nio.file.Files

/*
 * The source half against a real git checkout through the same shell bridge: confinement
 * (no .., no absolute paths, .git off-limits), read/write/edit round trips, diff, revert, the
 * aurora-ai branch naming, and the failure path when there is nowhere to push. The gh tail of
 * source_build is checked as script shape; a live GitHub run is a phone step.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun call(name: String, args: String = "{}") = ModelEvent.ToolCall("id-$name", name, args)

fun main() = kotlinx.coroutines.runBlocking {
    val base = Files.createTempDirectory("aurora-source-").toFile()
    try {
        val home = File(base, "home").apply { mkdirs() }
        val repo = File(home, "aurora").apply { mkdirs() }
        val runner = LocalRunner(home)

        suspend fun sh(command: String) = runner.run(StubContext(), command, repo.path, 60)

        sh("git init -q")
        sh("git checkout -q -b main")
        sh("git config user.email test@aurora")
        sh("git config user.name tester")
        File(repo, "app.txt").writeText("line one\nneedle here\n")
        sh("git add -A && git commit -qm init")

        val tools = SourceTools(StubContext(), runner)

        // Status.
        val status = tools.execute(call(SourceTools.STATUS))
        ok("status reports the checkout", !status.isError && status.output.contains("checkout: present") && status.output.contains("main"), status.output)
        ok("status reports a clean tree", status.output.contains("dirty: 0"), status.output)

        // Read, with confinement.
        val read = tools.execute(call(SourceTools.READ, """{"path":"app.txt"}"""))
        ok("read returns the file", !read.isError && read.output.contains("needle here"), read.output)
        ok("read refuses ..", tools.execute(call(SourceTools.READ, """{"path":"../outside.txt"}""")).isError)
        ok("read refuses an absolute path", tools.execute(call(SourceTools.READ, """{"path":"/etc/passwd"}""")).isError)
        ok("read refuses .git", tools.execute(call(SourceTools.READ, """{"path":".git/config"}""")).isError)
        File(repo, "big.txt").writeText("y".repeat(300_000))
        val big = tools.execute(call(SourceTools.READ, """{"path":"big.txt"}"""))
        ok("a large read is truncated and marked", !big.isError && big.output.contains("truncated"), big.output.takeLast(80))

        // Search: source only, never .git.
        File(repo, ".git/description").writeText("aurora-needle-hidden\n")
        val search = tools.execute(call(SourceTools.SEARCH, """{"query":"needle"}"""))
        ok("search finds the source match", !search.isError && search.output.contains("app.txt"), search.output)
        val hidden = tools.execute(call(SourceTools.SEARCH, """{"query":"aurora-needle-hidden"}"""))
        ok("search never looks into .git", !hidden.isError && hidden.output.contains("No matches"), hidden.output)

        // Write.
        val write = tools.execute(call(SourceTools.WRITE, """{"path":"notes/new.txt","content":"hello source"}"""))
        ok("write creates a nested file", !write.isError && write.output.contains("Wrote"), write.output)
        ok("and it reads back", tools.execute(call(SourceTools.READ, """{"path":"notes/new.txt"}""")).output.contains("hello source"))
        ok("an oversize write is refused", tools.execute(call(SourceTools.WRITE, """{"path":"big2.txt","content":"${"z".repeat(300_000)}"}""")).isError)
        ok("writing .git is refused", tools.execute(call(SourceTools.WRITE, """{"path":".git/hook","content":"x"}""")).isError)

        // Edit.
        val edit = tools.execute(call(SourceTools.EDIT, """{"path":"app.txt","old_string":"needle here","new_string":"replaced"}"""))
        ok("edit replaces the text", !edit.isError && tools.execute(call(SourceTools.READ, """{"path":"app.txt"}""")).output.contains("replaced"), edit.output)
        ok("an edit with no match is refused", tools.execute(call(SourceTools.EDIT, """{"path":"app.txt","old_string":"absent","new_string":"x"}""")).isError)
        ok("a new file for the ambiguity check", !tools.execute(call(SourceTools.WRITE, """{"path":"twice.txt","content":"cd cd"}""")).isError)
        val ambiguous = tools.execute(call(SourceTools.EDIT, """{"path":"twice.txt","old_string":"cd","new_string":"B"}"""))
        ok("an ambiguous edit is refused with the count", ambiguous.isError && ambiguous.output.contains("2 times"), ambiguous.output)
        ok("replace_all resolves it", !tools.execute(call(SourceTools.EDIT, """{"path":"twice.txt","old_string":"cd","new_string":"B","replace_all":true}""")).isError)
        ok("and the replacement landed everywhere", tools.execute(call(SourceTools.READ, """{"path":"twice.txt"}""")).output.contains("B B"))

        // Diff and revert.
        val diff = tools.execute(call(SourceTools.DIFF))
        ok("the diff shows the branch and the change", !diff.isError && diff.output.contains("branch: main") && diff.output.contains("app.txt"), diff.output)
        val revert = tools.execute(call(SourceTools.REVERT))
        ok("revert succeeds", !revert.isError, revert.output)
        ok("revert restored the tracked file", tools.execute(call(SourceTools.READ, """{"path":"app.txt"}""")).output.contains("needle here"))
        ok("revert removed the untracked files", tools.execute(call(SourceTools.READ, """{"path":"notes/new.txt"}""")).isError)
        ok("the diff is clean after revert", tools.execute(call(SourceTools.DIFF)).output.contains("No working-tree changes"), tools.execute(call(SourceTools.DIFF)).output)

        // Build: failure path without a remote, branch naming, and the clean-tree guard.
        ok("make a change to build", !tools.execute(call(SourceTools.WRITE, """{"path":"app.txt","content":"line one\nneedle here\nbuilt\n"}""")).isError)
        val build = tools.execute(call(SourceTools.BUILD, """{"message":"source tools test"}"""))
        ok("a build with no remote fails with the push error", build.isError && build.output.contains("git push failed"), build.output)
        val branches = sh("git branch --format='%(refname:short)'").stdout
        ok("the branch is named aurora-ai-<epoch>", Regex("aurora-ai-\\d{9,}").containsMatchIn(branches), branches)
        val again = tools.execute(call(SourceTools.BUILD))
        ok("a build with a clean tree refuses politely", again.isError && again.output.contains("Nothing to build"), again.output)

        // The GitHub tail as script shape (a live run happens on the phone).
        val script = tools.buildCommand("aurora-ai-7", "message")
        ok("the build script creates its own branch", script.contains("git checkout -q -b 'aurora-ai-7'"))
        ok("the build script commits and pushes", script.contains("git commit -qm 'message'") && script.contains("git push -q -u origin 'aurora-ai-7'"))
        ok("the build script dispatches the workflow", script.contains("gh workflow run build-apk.yml --ref 'aurora-ai-7'"))
        ok("the build script watches the run", script.contains("gh run watch"))
        ok("a failed build saves its errors to Downloads", script.contains("aurora-build-errors.txt"))
        ok("a successful build downloads the APK", script.contains("gh run download") && script.contains("aurora-apk"))
        ok("the build never force-pushes or deletes", !script.contains("--force") && !script.contains("push -f"))
    } finally {
        deleteTree(base)
    }

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures source checks failed")
}
