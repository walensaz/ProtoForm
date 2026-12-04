package net.protoform.infrastructure.schema

import java.io.File
import java.nio.file.{Files, Path, Paths}
import scala.util.control.NonFatal

object ProtocLocator {

  final case class DetectedProtoc(executable: String, source: String)

  private val isWindows: Boolean =
    System.getProperty("os.name", "").toLowerCase.contains("win")

  private val exeNames: List[String] =
    if (isWindows) List("protoc.exe", "protoc.cmd", "protoc.bat", "protoc")
    else List("protoc")

  /**
   * Resolves a usable `protoc` binary in priority order:
   * 1. Explicit path from Settings
   * 2. System PATH
   * 3. Common OS install directories (Homebrew, /usr/local/bin, Scoop, WinGet, Chocolatey)
   * 4. Local tool directories near the selected `.proto` files (walking up to 4 ancestors)
   */
  def locate(
    configuredPath: Option[String],
    protoFiles: List[Path] = Nil,
    envPath: Option[String] = sys.env.get("PATH")
  ): Option[DetectedProtoc] = {
    val explicit = configuredPath.map(_.trim).filter(_.nonEmpty)
    if (explicit.isDefined) {
      val raw = explicit.get
      val directOpt = safePath(raw)
        .filter(isExecutableFile)
        .map(p => DetectedProtoc(p.toAbsolutePath.normalize().toString, "Settings"))
      return directOpt.orElse {
        if (!raw.contains(File.separator) && !raw.contains("/")) {
          findOnPath(raw, envPath).map(r => DetectedProtoc(r.toString, "Settings (PATH)"))
        } else None
      }
    }

    exeNames.iterator.flatMap(name => findOnPath(name, envPath)).nextOption()
      .map(r => DetectedProtoc(r.toString, "PATH"))
      .orElse(
        commonInstallCandidates().find(isExecutableFile)
          .map(r => DetectedProtoc(r.toAbsolutePath.normalize().toString, "System"))
      )
      .orElse(
        findNearProtoFiles(protoFiles)
          .map(r => DetectedProtoc(r.toAbsolutePath.normalize().toString, "Project"))
      )
  }

  private def findOnPath(commandName: String, envPath: Option[String]): Option[Path] = {
    val pathValue = envPath.getOrElse("")
    if (pathValue.isEmpty) return None
    pathValue
      .split(java.util.regex.Pattern.quote(File.pathSeparator))
      .iterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap { dir =>
        safePath(dir).map(_.resolve(commandName))
      }
      .find(isExecutableFile)
      .map(_.toAbsolutePath.normalize())
  }

  private def commonInstallCandidates(): List[Path] = {
    val home = sys.props.get("user.home").flatMap(safePath)
    if (isWindows) {
      val localAppData = sys.env.get("LOCALAPPDATA").flatMap(safePath)
      val programData = sys.env.get("ProgramData").flatMap(safePath)
      val programFiles = sys.env.get("ProgramFiles").flatMap(safePath)
      List(
        localAppData.map(_.resolve("Microsoft").resolve("WinGet").resolve("Links").resolve("protoc.exe")),
        home.map(_.resolve("scoop").resolve("shims").resolve("protoc.exe")),
        programData.map(_.resolve("chocolatey").resolve("bin").resolve("protoc.exe")),
        programFiles.map(_.resolve("protoc").resolve("bin").resolve("protoc.exe")),
        home.map(_.resolve(".local").resolve("bin").resolve("protoc.exe"))
      ).flatten
    } else {
      List(
        safePath("/opt/homebrew/bin/protoc"),
        safePath("/usr/local/bin/protoc"),
        safePath("/usr/bin/protoc"),
        home.map(_.resolve(".local").resolve("bin").resolve("protoc")),
        home.map(_.resolve("bin").resolve("protoc"))
      ).flatten
    }
  }

  private def findNearProtoFiles(protoFiles: List[Path]): Option[Path] = {
    val relativeSubdirs = List(
      List("bin"),
      List("tools"),
      List("tools", "protoc", "bin"),
      List(".protoc", "bin"),
      List(".protoc"),
      List("protoc", "bin"),
      List("protoc")
    )
    val ancestorDirs = protoFiles
      .flatMap(p => Option(p.toAbsolutePath.normalize().getParent))
      .flatMap { startDir =>
        Iterator.iterate(startDir)(_.getParent).takeWhile(_ != null).take(5).toList
      }
      .distinct

    val candidates = for {
      dir <- ancestorDirs.iterator
      sub <- relativeSubdirs.iterator
      exe <- exeNames.iterator
    } yield sub.foldLeft(dir)(_.resolve(_)).resolve(exe)

    candidates.find(isExecutableFile).map(_.toAbsolutePath.normalize())
  }

  private def isExecutableFile(p: Path): Boolean = {
    try {
      Files.exists(p) && Files.isRegularFile(p) && (isWindows || Files.isExecutable(p))
    } catch {
      case NonFatal(_) => false
    }
  }

  private def safePath(raw: String): Option[Path] = {
    try Some(Paths.get(raw))
    catch { case NonFatal(_) => None }
  }
}
