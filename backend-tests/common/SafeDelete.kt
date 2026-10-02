import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Deletes [dir] and everything inside it WITHOUT ever following a symbolic link.
 *
 * Kotlin's File.deleteRecursively() descends into directory symlinks and deletes what they point at. Several
 * tests deliberately create links that point outside the temp folder (to prove the product does not follow
 * them), so cleaning up with deleteRecursively() would delete the link TARGET: as root, `outside -> /etc`
 * wiped /etc. Files.walkFileTree without FOLLOW_LINKS reports a link as a plain file and removes only the link.
 */
fun deleteTree(dir: File) {
    val start = dir.toPath()
    if (!Files.exists(start, LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            runCatching { Files.deleteIfExists(file) }
            return FileVisitResult.CONTINUE
        }
        override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
        override fun postVisitDirectory(d: Path, exc: java.io.IOException?): FileVisitResult {
            runCatching { Files.deleteIfExists(d) }
            return FileVisitResult.CONTINUE
        }
    })
}
