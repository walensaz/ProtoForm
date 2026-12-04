package net.protoform.infrastructure

import net.protoform.core.model.{ReleaseAsset, SemVer}
import net.protoform.infrastructure.update.{GitHubUpdateChecker, UpdateCheckResult}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class GitHubUpdateCheckerSpec extends AnyFlatSpec with Matchers {

  "SemVer.parse" should "parse standard tags with or without leading v and compare accurately" in {
    val v100 = SemVer.parse("v1.0.0").get
    val v120 = SemVer.parse("1.2.0").get
    val v120rc = SemVer.parse("v1.2.0-rc.1").get
    val v200 = SemVer.parse("v2.0").get

    v120 should be > v100
    v120 should be > v120rc
    v200 should be > v120
    SemVer.parse("not-a-version") shouldBe None
  }

  "GitHubUpdateChecker.parseReleasesJson" should "aggregate changelog across multiple newer releases and skip drafts/prereleases" in {
    val json =
      """[
        |  {
        |    "tag_name": "v1.3.0-beta.1",
        |    "name": "v1.3.0-beta.1",
        |    "draft": false,
        |    "prerelease": true,
        |    "published_at": "2026-12-03T12:00:00Z",
        |    "html_url": "https://github.com/walensaz/ProtoForm/releases/tag/v1.3.0-beta.1",
        |    "body": "Beta notes",
        |    "assets": []
        |  },
        |  {
        |    "tag_name": "v1.2.0",
        |    "name": "ProtoForm v1.2.0",
        |    "draft": false,
        |    "prerelease": false,
        |    "published_at": "2026-12-02T10:00:00Z",
        |    "html_url": "https://github.com/walensaz/ProtoForm/releases/tag/v1.2.0",
        |    "body": "- Added Ctrl+F search\n- Added Wire proto fallback",
        |    "assets": [
        |      {"name": "ProtoForm-1.2.0-windows-x64-portable.zip", "browser_download_url": "https://example.com/win.zip", "size": 45000000},
        |      {"name": "ProtoForm-1.2.0-macos-arm64.zip", "browser_download_url": "https://example.com/mac-arm64.zip", "size": 44000000}
        |    ]
        |  },
        |  {
        |    "tag_name": "v1.1.0",
        |    "name": "ProtoForm v1.1.0",
        |    "draft": false,
        |    "prerelease": false,
        |    "published_at": "2026-11-20T10:00:00Z",
        |    "html_url": "https://github.com/walensaz/ProtoForm/releases/tag/v1.1.0",
        |    "body": "- Smooth scrolling",
        |    "assets": []
        |  },
        |  {
        |    "tag_name": "v1.0.0",
        |    "name": "ProtoForm v1.0.0",
        |    "draft": false,
        |    "prerelease": false,
        |    "published_at": "2026-11-01T10:00:00Z",
        |    "html_url": "https://github.com/walensaz/ProtoForm/releases/tag/v1.0.0",
        |    "body": "Initial release",
        |    "assets": []
        |  }
        |]""".stripMargin

    val res = GitHubUpdateChecker.parseReleasesJson(json, SemVer(1, 0, 0), osName = "Mac OS X", osArch = "aarch64")
    res match {
      case UpdateCheckResult.UpdateAvailable(info) =>
        info.tagName shouldBe "v1.2.0"
        info.version shouldBe SemVer(1, 2, 0)
        info.publishedAt shouldBe "2026-12-02"
        info.changelog.map(_.tagName) shouldBe List("v1.2.0", "v1.1.0")
        info.changelog.head.notes should include("Ctrl+F")
        info.matchedAsset.map(_.name) shouldBe Some("ProtoForm-1.2.0-macos-arm64.zip")
      case other =>
        fail(s"Expected UpdateAvailable, got $other")
    }
  }

  it should "return UpToDate when no newer stable release exists" in {
    val json =
      """[{"tag_name": "v1.0.0", "draft": false, "prerelease": false, "body": "Initial", "assets": []}]"""
    GitHubUpdateChecker.parseReleasesJson(json, SemVer(1, 0, 0)) shouldBe UpdateCheckResult.UpToDate("1.0.0")
  }

  "GitHubUpdateChecker.matchBestAsset" should "select OS-specific release assets with JAR fallback" in {
    val assets = List(
      ReleaseAsset("ProtoForm-1.2.0-windows-x64-portable.zip", "https://example.com/win.zip", 100),
      ReleaseAsset("ProtoForm-1.2.0-macos-arm64.zip", "https://example.com/mac-arm.zip", 100),
      ReleaseAsset("ProtoForm-1.2.0-macos-x86_64.zip", "https://example.com/mac-x64.zip", 100),
      ReleaseAsset("protoform-1.2.0.jar", "https://example.com/app.jar", 100)
    )

    GitHubUpdateChecker.matchBestAsset(assets, "Windows 11", "amd64").map(_.name) shouldBe Some("ProtoForm-1.2.0-windows-x64-portable.zip")
    GitHubUpdateChecker.matchBestAsset(assets, "Mac OS X", "aarch64").map(_.name) shouldBe Some("ProtoForm-1.2.0-macos-arm64.zip")
    GitHubUpdateChecker.matchBestAsset(assets, "Mac OS X", "x86_64").map(_.name) shouldBe Some("ProtoForm-1.2.0-macos-x86_64.zip")
    GitHubUpdateChecker.matchBestAsset(assets, "Linux", "amd64").map(_.name) shouldBe Some("protoform-1.2.0.jar")
  }

  "GitHubUpdateChecker.upgradeCommandForOs" should "return install.ps1 on Windows and install.sh on Unix" in {
    GitHubUpdateChecker.upgradeCommandForOs("walensaz/ProtoForm", "Windows 11") should include("install.ps1")
    GitHubUpdateChecker.upgradeCommandForOs("walensaz/ProtoForm", "Mac OS X") should include("install.sh")
  }
}
