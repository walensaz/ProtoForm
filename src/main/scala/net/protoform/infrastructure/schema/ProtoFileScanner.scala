package net.protoform.infrastructure.schema

import java.nio.file.{FileVisitResult, Files, Path, SimpleFileVisitor}
import java.nio.file.attribute.BasicFileAttributes
import scala.collection.mutable.ListBuffer
import scala.util.control.NonFatal

/**
 * Recursively discovers `*.proto` files under one or more directories while
 * skipping common VCS and build-output directories.
 */
object ProtoFileScanner {

  private val IgnoredDirNames: Set[String] = Set(
    ".git",
    ".hg",
    ".svn",
    ".idea",
    ".vscode",
    "node_modules",
    "target",
    "build",
    "dist",
    "out",
    ".gradle"
  )

  def scanDirectory(dir: Path, maxDepth: Int = 12): List[Path] = {
    if (dir == null || !Files.exists(dir) || !Files.isDirectory(dir)) return Nil
    val root = dir.toAbsolutePath.normalize()
    val found = ListBuffer.empty[Path]
    try {
      Files.walkFileTree(
        root,
        java.util.Collections.emptySet(),
        maxDepth,
        new SimpleFileVisitor[Path]() {
          override def preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult = {
            if (d != root) {
              val name = Option(d.getFileName).map(_.toString).getOrElse("")
              if (IgnoredDirNames.contains(name) || name.startsWith(".")) {
                return FileVisitResult.SKIP_SUBTREE
              }
            }
            FileVisitResult.CONTINUE
          }

          override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult = {
            val name = Option(file.getFileName).map(_.toString.toLowerCase).getOrElse("")
            if (attrs.isRegularFile && name.endsWith(".proto")) {
              found += file.toAbsolutePath.normalize()
            }
            FileVisitResult.CONTINUE
          }

          override def visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult = {
            FileVisitResult.CONTINUE
          }
        }
      )
    } catch {
      case NonFatal(_) => ()
    }
    found.distinct.sortBy(_.toString).toList
  }

  def scanDirectories(dirs: List[Path]): List[Path] = {
    dirs.flatMap(scanDirectory(_)).distinct.sortBy(_.toString)
  }
}
