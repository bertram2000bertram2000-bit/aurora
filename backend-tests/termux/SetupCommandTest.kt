import android.content.pm.PackageManager
import com.aurora.agent.service.TermuxBridge
import com.aurora.agent.service.TermuxScripts
import java.io.File
import java.nio.file.Files

/*
 * The one-time setup command, run for real in a private HOME with a fake pkg: which packages it asks for (Node.js among them),
 * what it writes, and that running it twice changes nothing.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

fun main() {
    val root = Files.createTempDirectory("aurora-setup-").toFile()
    val home = File(root, "home").also { it.mkdirs() }
    val prefix = File(root, "usr")
    val bin = File(prefix, "bin").also { it.mkdirs() }
    val calls = File(root, "calls")
    fun tool(name: String, body: String) = File(bin, name).also { it.writeText("#!/bin/sh\n$body\n"); it.setExecutable(true) }
    for (t in listOf("mkdir", "cat", "chmod", "grep", "sleep")) Files.createSymbolicLink(File(bin, t).toPath(), File(listOf("/usr/bin/$t", "/bin/$t").first { File(it).exists() }).toPath())
    Files.createSymbolicLink(File(bin, "python").toPath(), File("/usr/bin/python3").toPath())
    Files.createSymbolicLink(File(bin, "sh").toPath(), File("/bin/sh").toPath())
    tool("pkg", "echo \"pkg \$*\" >> '${calls.path}'")
    tool("nohup", "echo \"nohup \$*\" >> '${calls.path}'")
    tool("termux-wake-unlock", "true")
    tool("termux-setup-storage", "echo storage >> '${calls.path}'")
    File(home, "storage").mkdirs()

    val ctx = TestContext(PackageManager(), permission = false)
    val setup = TermuxBridge.setupCommand(ctx)

    fun runSetup(): Pair<Int, String> {
        val pb = ProcessBuilder("bash", "-c", setup)
        pb.environment().apply { put("PATH", bin.path); put("HOME", home.path); put("PREFIX", prefix.path); put("TMPDIR", File(root, "tmp").path) }
        pb.redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        return p.waitFor() to out
    }

    val (code, out) = runSetup()
    ok("setup runs to the end", code == 0 && out.contains("Aurora bridge is running"), "$code $out")
    val first = calls.readText()
    ok("a phone without Node asks for the LTS package, with the other missing tools", first.lines().contains("pkg install -y nodejs-lts ripgrep fd jq"), first)
    ok("python is not reinstalled when it is there", first.lines().none { it.startsWith("pkg") && it.contains(" python") }, first)
    ok("the bridge is started", first.contains("nohup python"), first)
    ok("the bridge file is the shipped one", File(home, ".aurora/bridge.py").readText().trim() == TermuxBridge.SCRIPT.trim())
    ok("the Python session helper is written", File(home, ".aurora/pysession.py").readText().trim() == TermuxScripts.PYSESSION.trim())
    ok("aurora-py is on the PATH and runnable", File(bin, "aurora-py").let { it.isFile && it.canExecute() && it.readText().contains(".aurora/pysession.py") })
    ok("the token is saved and private", File(home, ".aurora/token").readText().trim() == TermuxBridge.token(ctx) && File(home, ".aurora/token").toPath().let { Files.getPosixFilePermissions(it).size == 2 })
    ok("autostart is set up once", File(home, ".bashrc").readText().lines().count { it.contains("aurora/bridge.py") } == 1)
    ok("external apps are allowed", File(home, ".termux/termux.properties").readText().contains("allow-external-apps = true"))

    // Node already installed: not asked for again. Running twice changes nothing.
    tool("node", "true")
    calls.delete()
    runSetup()
    val second = calls.readText()
    ok("with Node present the package list no longer has it", second.lines().contains("pkg install -y ripgrep fd jq"), second)
    ok("autostart is still there once", File(home, ".bashrc").readText().lines().count { it.contains("aurora/bridge.py") } == 1)
    ok("the properties line is not doubled", File(home, ".termux/termux.properties").readText().lines().count { it.startsWith("allow-external-apps") } == 1)

    // Everything present: pkg is not called at all.
    for (t in listOf("rg", "fd", "jq")) tool(t, "true")
    calls.delete()
    runSetup()
    ok("nothing missing: nothing installed", !calls.readText().contains("pkg install"), calls.readText())

    root.deleteRecursively()
    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
