package net.protoform.ui.views

import javafx.application.Platform
import javafx.geometry.{Insets, Pos}
import javafx.scene.control._
import javafx.scene.input.{Clipboard, ClipboardContent}
import javafx.scene.layout._
import net.protoform.core.model.{AppVersion, UpdateReleaseInfo}
import net.protoform.infrastructure.update.GitHubUpdateChecker
import net.protoform.ui.util.{CustomDialogStage, SmoothScrollSupport}
import org.kordamp.ikonli.feather.Feather
import org.kordamp.ikonli.javafx.FontIcon

import java.awt.Desktop
import java.net.URI
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.control.NonFatal

object UpdateDialog {

  def show(
    info: UpdateReleaseInfo,
    onSkipVersion: String => Unit,
    onStatusMessage: String => Unit = _ => ()
  ): Unit = {
    val cancelled = new AtomicBoolean(false)
    var downloadedPath: Option[Path] = None

    // Version Summary Card
    val currentPill = new Label(s"Current: v${AppVersion.current.formatted}")
    currentPill.getStyleClass.addAll("badge-field-num", "badge-default")

    val arrowIcon = FontIcon.of(Feather.ARROW_RIGHT, 12)
    arrowIcon.getStyleClass.add("form-subtext")

    val latestPill = new Label(s"Latest: ${info.tagName}")
    latestPill.getStyleClass.addAll("status-badge", "status-badge-ok")

    val dateSpacer = new Region()
    HBox.setHgrow(dateSpacer, Priority.ALWAYS)

    val dateLbl = new Label(if (info.publishedAt.nonEmpty) s"Released ${info.publishedAt}" else "")
    dateLbl.getStyleClass.add("form-subtext")

    val summaryRow = new HBox(8, currentPill, arrowIcon, latestPill, dateSpacer, dateLbl)
    summaryRow.setAlignment(Pos.CENTER_LEFT)

    val confirmHint = new Label("Nothing is downloaded or installed automatically. Choose an action below when you're ready.")
    confirmHint.getStyleClass.add("form-subtext")
    confirmHint.setWrapText(true)

    val summaryCard = new VBox(6, summaryRow, confirmHint)
    summaryCard.getStyleClass.add("elevated-card")
    summaryCard.setPadding(new Insets(10, 12, 10, 12))

    // Changelog Section (all releases newer than current)
    val changelogHeader = new Label(
      if (info.changelog.size > 1) s"Changelog (${info.changelog.size} releases since v${AppVersion.current.formatted})"
      else s"Changelog (${info.tagName})"
    )
    changelogHeader.getStyleClass.add("form-label")

    val changelogBox = new VBox(10)
    changelogBox.setPadding(new Insets(10))
    info.changelog.foreach { entry =>
      val entryTitle = new Label(
        if (entry.publishedAt.nonEmpty) s"${entry.title}  ·  ${entry.publishedAt}"
        else entry.title
      )
      entryTitle.getStyleClass.add("form-label")
      entryTitle.setWrapText(true)

      val notesLbl = new Label(entry.notes)
      notesLbl.getStyleClass.add("form-subtext")
      notesLbl.setWrapText(true)

      val card = new VBox(4, entryTitle, notesLbl)
      card.getStyleClass.add("elevated-card")
      card.setPadding(new Insets(8, 10, 8, 10))
      changelogBox.getChildren.add(card)
    }

    val changelogScroll = new ScrollPane(changelogBox)
    changelogScroll.setFitToWidth(true)
    changelogScroll.setPrefHeight(240)
    SmoothScrollSupport.install(changelogScroll)
    VBox.setVgrow(changelogScroll, Priority.ALWAYS)

    // Download Progress Bar (shown only after user explicitly clicks Download)
    val progressBar = new ProgressBar(0.0)
    progressBar.setMaxWidth(Double.MaxValue)
    val progressLbl = new Label("")
    progressLbl.getStyleClass.add("info-strip")
    progressLbl.setWrapText(true)

    val openFolderBtn = new Button("Open Downloads Folder", FontIcon.of(Feather.FOLDER, 12))
    openFolderBtn.getStyleClass.addAll("small", "subtle", "interactive-hand")
    openFolderBtn.setVisible(false)
    openFolderBtn.setManaged(false)

    val progressRow = new HBox(8, progressLbl, new Region(), openFolderBtn)
    HBox.setHgrow(progressRow.getChildren.get(1), Priority.ALWAYS)
    progressRow.setAlignment(Pos.CENTER_LEFT)

    val progressBox = new VBox(6, progressBar, progressRow)
    progressBox.setVisible(false)
    progressBox.setManaged(false)

    val content = new VBox(10, summaryCard, changelogHeader, changelogScroll, progressBox)
    content.setPadding(new Insets(14))

    // Action Buttons (all require explicit click)
    val skipBtn = new Button("Skip This Version")
    skipBtn.getStyleClass.addAll("subtle", "interactive-hand")

    val copyCmdBtn = new Button("Copy Upgrade Cmd", FontIcon.of(Feather.TERMINAL, 12))
    copyCmdBtn.getStyleClass.addAll("subtle", "interactive-hand")
    copyCmdBtn.setTooltip(new Tooltip(GitHubUpdateChecker.upgradeCommandForOs()))

    val openReleaseBtn = new Button("Open Release Page", FontIcon.of(Feather.EXTERNAL_LINK, 12))
    openReleaseBtn.getStyleClass.addAll("subtle", "interactive-hand")

    val osLabel = GitHubUpdateChecker.osDisplayLabel()
    val downloadBtn = new Button(
      info.matchedAsset.map(_ => s"Download for $osLabel").getOrElse("Download Release"),
      FontIcon.of(Feather.DOWNLOAD, 12)
    )
    downloadBtn.getStyleClass.addAll("accent", "interactive-hand")
    downloadBtn.setVisible(info.matchedAsset.isDefined)
    downloadBtn.setManaged(info.matchedAsset.isDefined)

    val closeBtn = new Button("Close")
    closeBtn.getStyleClass.addAll("subtle", "interactive-hand")

    val footerLeft = new HBox(8, skipBtn, copyCmdBtn)
    footerLeft.setAlignment(Pos.CENTER_LEFT)
    val footerSpacer = new Region()
    HBox.setHgrow(footerSpacer, Priority.ALWAYS)
    val footerRight = new HBox(8, openReleaseBtn, downloadBtn, closeBtn)
    footerRight.setAlignment(Pos.CENTER_RIGHT)

    val footer = new HBox(8, footerLeft, footerSpacer, footerRight)
    footer.setAlignment(Pos.CENTER_LEFT)
    footer.setPadding(new Insets(10, 14, 10, 14))
    footer.getStyleClass.add("dialog-footer-bar")

    val stage = CustomDialogStage.createStage(
      title = s"Update Available — ${info.tagName}",
      subtitle = Some("Review changelog and confirm how you would like to update"),
      iconCode = Feather.DOWNLOAD_CLOUD,
      content = content,
      footer = Some(footer),
      prefWidth = 680,
      prefHeight = 520,
      minWidth = 540,
      minHeight = 400,
      resizable = true,
      onCloseRequested = Some(_ => cancelled.set(true))
    )

    skipBtn.setOnAction { _ =>
      onSkipVersion(info.tagName)
      onStatusMessage(s"Skipped update notification for ${info.tagName}.")
      stage.close()
    }

    copyCmdBtn.setOnAction { _ =>
      val cmd = GitHubUpdateChecker.upgradeCommandForOs()
      val clip = Clipboard.getSystemClipboard
      val cc = new ClipboardContent()
      cc.putString(cmd)
      clip.setContent(cc)
      progressBox.setVisible(true)
      progressBox.setManaged(true)
      progressBar.setVisible(false)
      progressBar.setManaged(false)
      progressLbl.setText(s"Copied to clipboard: $cmd")
      onStatusMessage("Copied upgrade command to clipboard.")
    }

    openReleaseBtn.setOnAction { _ =>
      openUriInBrowser(info.htmlUrl)
      onStatusMessage(s"Opened ${info.tagName} release page in browser.")
    }

    openFolderBtn.setOnAction { _ =>
      val dir = downloadedPath.flatMap(p => Option(p.getParent)).getOrElse(defaultDownloadsDir())
      openDirectoryInOs(dir)
    }

    downloadBtn.setOnAction { _ =>
      info.matchedAsset.foreach { asset =>
        val targetDir = defaultDownloadsDir()
        downloadBtn.setDisable(true)
        cancelled.set(false)
        progressBox.setVisible(true)
        progressBox.setManaged(true)
        progressBar.setVisible(true)
        progressBar.setManaged(true)
        progressBar.setProgress(ProgressIndicator.INDETERMINATE_PROGRESS)
        openFolderBtn.setVisible(false)
        openFolderBtn.setManaged(false)
        progressLbl.setText(s"Downloading ${asset.name} to ${targetDir.toString}…")

        GitHubUpdateChecker.downloadAsset(
          asset = asset,
          targetDir = targetDir,
          cancelled = cancelled,
          onProgress = (done, total) => Platform.runLater { () =>
            if (total > 0L) {
              progressBar.setProgress(Math.min(1.0, done.toDouble / total.toDouble))
              progressLbl.setText(f"Downloading ${asset.name} (${done / 1048576.0}%.1f / ${total / 1048576.0}%.1f MB)…")
            } else {
              progressLbl.setText(f"Downloading ${asset.name} (${done / 1048576.0}%.1f MB)…")
            }
          }
        ).foreach { res =>
          Platform.runLater { () =>
            res match {
              case Right(savedPath) =>
                downloadedPath = Some(savedPath)
                progressBar.setProgress(1.0)
                progressLbl.setText(s"Saved to ${savedPath.toString}")
                openFolderBtn.setVisible(true)
                openFolderBtn.setManaged(true)
                downloadBtn.setDisable(false)
                onStatusMessage(s"Downloaded ${asset.name} to Downloads.")
              case Left(err) =>
                progressBar.setVisible(false)
                progressBar.setManaged(false)
                progressLbl.setText(s"Download failed: $err — you can still use Open Release Page or Copy Upgrade Cmd.")
                downloadBtn.setDisable(false)
            }
          }
        }
      }
    }

    closeBtn.setOnAction { _ =>
      cancelled.set(true)
      stage.close()
    }

    stage.showAndWait()
  }

  private def defaultDownloadsDir(): Path = {
    val home = Paths.get(System.getProperty("user.home", "."))
    val dl = home.resolve("Downloads")
    if (Files.exists(dl) && Files.isDirectory(dl)) dl else home
  }

  private def openUriInBrowser(url: String): Unit = {
    try {
      if (Desktop.isDesktopSupported && Desktop.getDesktop.isSupported(Desktop.Action.BROWSE)) {
        Desktop.getDesktop.browse(URI.create(url))
      }
    } catch {
      case NonFatal(_) => ()
    }
  }

  private def openDirectoryInOs(dir: Path): Unit = {
    try {
      if (Desktop.isDesktopSupported && Desktop.getDesktop.isSupported(Desktop.Action.OPEN)) {
        Desktop.getDesktop.open(dir.toFile)
      }
    } catch {
      case NonFatal(_) => ()
    }
  }
}
