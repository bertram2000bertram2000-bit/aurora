import com.aurora.agent.service.DeviceState
import com.aurora.agent.service.Governor
import com.aurora.agent.service.PerfMode
import com.aurora.agent.tools.*
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

fun main() {
    // The speculation bound below is calibrated for four search workers. Pin the plan: the default
    // governor follows the machine's real core count, which would widen the lookahead on bigger machines.
    Governor.install({ DeviceState(cores = 4, screenOn = false) }, { PerfMode.MAX })
    val opened = AtomicInteger()
    val files = (0 until 20_000).map { i ->
        FoundFile("f$i.txt", 4, 1, "quality-$i") {
            opened.incrementAndGet()
            if (i == 0) Thread.sleep(100)
            ByteArrayInputStream("hit\n".toByteArray())
        }
    }
    val a = ParallelSearch.run(files, "hit", null, 100, 1, "")
    check(a.lineHits.single().startsWith("f0.txt:")) { "First file lost the match budget" }
    check(opened.get() <= 8) { "Unbounded speculation: ${opened.get()} files opened" }
    check(a.scanned == 1 && a.stoppedEarly)
    val b = ParallelSearch.run(files.take(10), "hit", null, 100, 10, "")
    check(b.lineHits.map { it.substringBefore(':') } == (0..9).map { "f$it.txt" })
    var firstRead = true
    val retry = FoundFile("retry.txt", 4, 1, "retry-read") {
        if (firstRead) { firstRead = false; throw java.io.IOException("temporary read failure") }
        ByteArrayInputStream("hit".toByteArray())
    }
    ParallelSearch.run(listOf(retry), "hit", null, 100, 10, "")
    check(ParallelSearch.run(listOf(retry), "hit", null, 100, 10, "").lineHits.size == 1) { "Read failure poisoned cache" }
    val growing = FoundFile("growing.txt", 1, 1, "growing") { ByteArrayInputStream(ByteArray(10000) { 65 }) }
    check(ParallelSearch.run(listOf(growing), "A", null, 100, 10, "").lineHits.isEmpty())
    val root = java.nio.file.Files.createTempDirectory("aurora-search-quality-").toFile()
    // The link target is a throw-away folder with a sentinel, never a real system path: cleanup must not follow links.
    val outside = java.nio.file.Files.createTempDirectory("aurora-search-outside-").toFile()
    try {
        File(root, "a.txt").writeText("hit")
        File(outside, "secret.txt").writeText("hit")
        java.nio.file.Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
        java.nio.file.Files.createSymbolicLink(File(root, "outside").toPath(), outside.toPath())
        check(DirectFiles.walk(root, 100).map { it.path } == listOf("a.txt")) { "Followed a symlink" }
        deleteTree(root)
        check(!root.exists()) { "Test folder was not removed" }
        check(File(outside, "secret.txt").readText() == "hit") { "Cleanup followed a symlink and deleted its target" }
    } finally { deleteTree(root); deleteTree(outside) }
    SearchCache.clear()
    println("ALL PASSED (ordered matches, bounded lookahead, symlink containment)")
}
