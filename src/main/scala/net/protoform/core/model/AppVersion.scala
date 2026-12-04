package net.protoform.core.model

import java.util.Properties
import scala.util.control.NonFatal

final case class SemVer(
  major: Int,
  minor: Int,
  patch: Int,
  preRelease: Option[String] = None
) extends Ordered[SemVer] {
  override def compare(that: SemVer): Int = {
    val cMaj = Integer.compare(this.major, that.major)
    if (cMaj != 0) return cMaj
    val cMin = Integer.compare(this.minor, that.minor)
    if (cMin != 0) return cMin
    val cPat = Integer.compare(this.patch, that.patch)
    if (cPat != 0) return cPat
    (this.preRelease, that.preRelease) match {
      case (None, None)       => 0
      case (None, Some(_))    => 1  // stable > prerelease
      case (Some(_), None)    => -1
      case (Some(a), Some(b)) => a.compareTo(b)
    }
  }

  def formatted: String = preRelease match {
    case Some(pre) => s"$major.$minor.$patch-$pre"
    case None      => s"$major.$minor.$patch"
  }
}

object SemVer {
  private val Pattern = """^v?(\d+)\.(\d+)(?:\.(\d+))?(?:-([0-9A-Za-z.\-]+))?(?:\+.*)?$""".r

  def parse(raw: String): Option[SemVer] = {
    Option(raw).map(_.trim).flatMap {
      case Pattern(maj, min, pat, pre) =>
        try {
          Some(SemVer(
            major = maj.toInt,
            minor = min.toInt,
            patch = Option(pat).map(_.toInt).getOrElse(0),
            preRelease = Option(pre).filter(_.nonEmpty)
          ))
        } catch {
          case NonFatal(_) => None
        }
      case _ => None
    }
  }
}

final case class ReleaseAsset(
  name: String,
  downloadUrl: String,
  sizeBytes: Long
)

final case class ReleaseChangelogEntry(
  tagName: String,
  version: SemVer,
  title: String,
  publishedAt: String,
  notes: String
)

final case class UpdateReleaseInfo(
  tagName: String,
  version: SemVer,
  title: String,
  publishedAt: String,
  htmlUrl: String,
  changelog: List[ReleaseChangelogEntry],
  matchedAsset: Option[ReleaseAsset]
)

object AppVersion {
  private lazy val props: Properties = {
    val p = new Properties()
    try {
      Option(getClass.getClassLoader.getResourceAsStream("protoform-version.properties")).foreach { in =>
        try p.load(in)
        finally in.close()
      }
    } catch {
      case NonFatal(_) => ()
    }
    p
  }

  lazy val currentRaw: String =
    Option(props.getProperty("version")).map(_.trim).filter(_.nonEmpty).getOrElse("1.0.0")

  lazy val current: SemVer =
    SemVer.parse(currentRaw).getOrElse(SemVer(1, 0, 0))

  lazy val repository: String =
    Option(props.getProperty("repo")).map(_.trim).filter(_.nonEmpty).getOrElse("walensaz/ProtoForm")
}
