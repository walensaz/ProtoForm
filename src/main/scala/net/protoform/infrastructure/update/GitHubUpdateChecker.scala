package net.protoform.infrastructure.update

import com.google.gson.{JsonObject, JsonParser}
import net.protoform.core.model.{AppVersion, ReleaseAsset, ReleaseChangelogEntry, SemVer, UpdateReleaseInfo}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

sealed trait UpdateCheckResult
object UpdateCheckResult {
  final case class UpdateAvailable(info: UpdateReleaseInfo) extends UpdateCheckResult
  final case class UpToDate(currentVersion: String) extends UpdateCheckResult
  final case class CheckFailed(reason: String) extends UpdateCheckResult
}

object GitHubUpdateChecker {

  private lazy val httpClient: HttpClient = HttpClient.newBuilder()
    .followRedirects(HttpClient.Redirect.NORMAL)
    .connectTimeout(Duration.ofSeconds(5))
    .build()

  def checkForUpdates(
    repo: String = AppVersion.repository,
    currentVersion: SemVer = AppVersion.current,
    osName: String = System.getProperty("os.name", ""),
    osArch: String = System.getProperty("os.arch", "")
  )(implicit ec: ExecutionContext): Future[UpdateCheckResult] = Future {
    try {
      val uri = URI.create(s"https://api.github.com/repos/$repo/releases?per_page=10")
      val reqBuilder = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(6))
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", s"ProtoForm/${currentVersion.formatted}")
        .GET()

      sys.env.get("GITHUB_TOKEN").orElse(sys.env.get("GH_TOKEN"))
        .map(_.trim).filter(_.nonEmpty)
        .foreach(tok => reqBuilder.header("Authorization", s"Bearer $tok"))

      val resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString())
      if (resp.statusCode() == 404) {
        UpdateCheckResult.UpToDate(currentVersion.formatted)
      } else if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
        UpdateCheckResult.CheckFailed(s"GitHub API returned HTTP ${resp.statusCode()}")
      } else {
        parseReleasesJson(resp.body(), currentVersion, osName, osArch)
      }
    } catch {
      case NonFatal(e) =>
        UpdateCheckResult.CheckFailed(Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName))
    }
  }

  def parseReleasesJson(
    json: String,
    currentVersion: SemVer,
    osName: String = System.getProperty("os.name", ""),
    osArch: String = System.getProperty("os.arch", "")
  ): UpdateCheckResult = {
    try {
      val parsed = JsonParser.parseString(json)
      if (!parsed.isJsonArray) {
        return UpdateCheckResult.CheckFailed("Unexpected response format from GitHub Releases API.")
      }

      val stableNewer = parsed.getAsJsonArray.asScala.toList.flatMap { el =>
        if (!el.isJsonObject) None
        else {
          val obj = el.getAsJsonObject
          val isDraft = optBool(obj, "draft").getOrElse(false)
          val isPre = optBool(obj, "prerelease").getOrElse(false)
          if (isDraft || isPre) None
          else {
            val tag = optStr(obj, "tag_name").getOrElse("")
            SemVer.parse(tag).filter(_ > currentVersion).map { ver =>
              val title = optStr(obj, "name").filter(_.nonEmpty).getOrElse(tag)
              val publishedAt = optStr(obj, "published_at").map(_.take(10)).getOrElse("")
              val htmlUrl = optStr(obj, "html_url").getOrElse(s"https://github.com/${AppVersion.repository}/releases")
              val body = optStr(obj, "body").map(_.trim).getOrElse("")
              val assets = parseAssets(obj)
              (ver, tag, title, publishedAt, htmlUrl, body, assets)
            }
          }
        }
      }.sortBy(_._1)(Ordering[SemVer].reverse)

      stableNewer.headOption match {
        case None =>
          UpdateCheckResult.UpToDate(currentVersion.formatted)
        case Some((latestVer, latestTag, latestTitle, latestDate, latestUrl, _, latestAssets)) =>
          val changelog = stableNewer.map { case (ver, tag, title, date, _, body, _) =>
            val notes = if (body.nonEmpty) body else "No release notes provided."
            ReleaseChangelogEntry(tag, ver, title, date, notes)
          }
          val matched = matchBestAsset(latestAssets, osName, osArch)
          UpdateCheckResult.UpdateAvailable(
            UpdateReleaseInfo(
              tagName = latestTag,
              version = latestVer,
              title = latestTitle,
              publishedAt = latestDate,
              htmlUrl = latestUrl,
              changelog = changelog,
              matchedAsset = matched
            )
          )
      }
    } catch {
      case NonFatal(e) =>
        UpdateCheckResult.CheckFailed(Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName))
    }
  }

  /**
   * Streams the selected release asset to `targetDir/<asset.name>` (only called on explicit user confirmation).
   */
  def downloadAsset(
    asset: ReleaseAsset,
    targetDir: Path,
    cancelled: AtomicBoolean,
    onProgress: (Long, Long) => Unit
  )(implicit ec: ExecutionContext): Future[Either[String, Path]] = Future {
    try {
      Files.createDirectories(targetDir)
      val dest = targetDir.resolve(asset.name)
      val tmp = targetDir.resolve(s"${asset.name}.part")
      val req = HttpRequest.newBuilder(URI.create(asset.downloadUrl))
        .timeout(Duration.ofMinutes(5))
        .header("User-Agent", s"ProtoForm/${AppVersion.current.formatted}")
        .GET()
        .build()

      val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream())
      if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
        Left(s"Download failed with HTTP ${resp.statusCode()}.")
      } else {
        val total = resp.headers().firstValueAsLong("Content-Length").orElse(asset.sizeBytes)
        val in = resp.body()
        val out = Files.newOutputStream(
          tmp,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING,
          StandardOpenOption.WRITE
        )
        try {
          val buf = new Array[Byte](16384)
          var downloaded = 0L
          var read = in.read(buf)
          while (read != -1 && !cancelled.get()) {
            out.write(buf, 0, read)
            downloaded += read
            onProgress(downloaded, total)
            read = in.read(buf)
          }
        } finally {
          try in.close() catch { case NonFatal(_) => () }
          try out.close() catch { case NonFatal(_) => () }
        }

        if (cancelled.get()) {
          Files.deleteIfExists(tmp)
          Left("Download cancelled.")
        } else {
          Files.move(tmp, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
          Right(dest)
        }
      }
    } catch {
      case NonFatal(e) =>
        Left(Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName))
    }
  }

  def matchBestAsset(assets: List[ReleaseAsset], osName: String, osArch: String): Option[ReleaseAsset] = {
    if (assets.isEmpty) return None
    val os = osName.toLowerCase
    val arch = osArch.toLowerCase
    val isArm = arch.contains("aarch64") || arch.contains("arm64")

    def findMatching(pred: String => Boolean): Option[ReleaseAsset] =
      assets.find(a => pred(a.name.toLowerCase))

    if (os.contains("win")) {
      findMatching(n => n.contains("win") && (n.endsWith(".zip") || n.endsWith(".msi") || n.endsWith(".exe")))
        .orElse(findMatching(_.endsWith(".jar")))
    } else if (os.contains("mac") || os.contains("darwin")) {
      val archMatched =
        if (isArm) findMatching(n => (n.contains("mac") || n.contains("darwin")) && (n.contains("arm64") || n.contains("aarch64")))
        else findMatching(n => (n.contains("mac") || n.contains("darwin")) && (n.contains("x86_64") || n.contains("x64") || n.contains("amd64")))
      archMatched
        .orElse(findMatching(n => n.contains("mac") || n.contains("darwin")))
        .orElse(findMatching(_.endsWith(".jar")))
    } else {
      findMatching(n => n.contains("linux"))
        .orElse(findMatching(_.endsWith(".jar")))
    }
  }

  def upgradeCommandForOs(repo: String = AppVersion.repository, osName: String = System.getProperty("os.name", "")): String = {
    if (osName.toLowerCase.contains("win")) {
      s"irm https://raw.githubusercontent.com/$repo/main/packaging/install.ps1 | iex"
    } else {
      s"curl -fsSL https://raw.githubusercontent.com/$repo/main/packaging/install.sh | sh"
    }
  }

  def osDisplayLabel(osName: String = System.getProperty("os.name", "")): String = {
    val os = osName.toLowerCase
    if (os.contains("win")) "Windows"
    else if (os.contains("mac") || os.contains("darwin")) "macOS"
    else "Linux"
  }

  private def parseAssets(obj: JsonObject): List[ReleaseAsset] = {
    Option(obj.get("assets")).filter(_.isJsonArray).map { arr =>
      arr.getAsJsonArray.asScala.toList.flatMap { el =>
        if (!el.isJsonObject) None
        else {
          val a = el.getAsJsonObject
          for {
            name <- optStr(a, "name").filter(_.nonEmpty)
            url <- optStr(a, "browser_download_url").filter(_.nonEmpty)
          } yield ReleaseAsset(name, url, optLong(a, "size").getOrElse(0L))
        }
      }
    }.getOrElse(Nil)
  }

  private def optStr(obj: JsonObject, key: String): Option[String] =
    Option(obj.get(key)).filter(e => !e.isJsonNull && e.isJsonPrimitive).map(_.getAsString)

  private def optBool(obj: JsonObject, key: String): Option[Boolean] =
    Option(obj.get(key)).filter(e => !e.isJsonNull && e.isJsonPrimitive).map(_.getAsBoolean)

  private def optLong(obj: JsonObject, key: String): Option[Long] =
    Option(obj.get(key)).filter(e => !e.isJsonNull && e.isJsonPrimitive).map(_.getAsLong)
}
