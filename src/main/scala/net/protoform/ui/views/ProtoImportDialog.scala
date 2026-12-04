package net.protoform.ui.views

import javafx.geometry.{Insets, Pos}
import javafx.scene.control._
import javafx.scene.input.{KeyCode, KeyEvent, TransferMode}
import javafx.scene.layout._
import javafx.stage.{DirectoryChooser, FileChooser}
import net.protoform.infrastructure.schema.{ProtoFileScanner, ProtocProtoSchemaAdapter}
import net.protoform.ui.util.CustomDialogStage
import org.kordamp.ikonli.feather.Feather
import org.kordamp.ikonli.javafx.FontIcon

import java.io.File
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

final case class ProtoImportRequest(
  protoFiles: List[Path],
  includeDirs: List[Path],
  lastUsedDir: Option[Path] = None
)

object ProtoImportDialog {

  def show(
    initialProtoFiles: List[String],
    initialIncludeDirs: List[String],
    initialDirectory: Option[String],
    protocExecutable: Option[String]
  ): Option[ProtoImportRequest] = {
    var result: Option[ProtoImportRequest] = None

    var currentDir: Option[File] = resolveInitialDir(initialDirectory, initialProtoFiles, initialIncludeDirs)

    val filesList = new ListView[String]()
    filesList.setPrefHeight(145)
    filesList.getSelectionModel.setSelectionMode(SelectionMode.MULTIPLE)
    filesList.setPlaceholder(new Label("No .proto files selected yet. Add files, add a folder, or drop them here."))
    val existingInitFiles = initialProtoFiles.distinct.filter(isExistingRegularFile)
    filesList.getItems.addAll(existingInitFiles: _*)

    val addFilesBtn = new Button("Add .proto File(s)…", FontIcon.of(Feather.FILE_PLUS, 12))
    addFilesBtn.getStyleClass.addAll("small", "subtle", "interactive-hand")

    val addFolderBtn = new Button("Add Folder…", FontIcon.of(Feather.FOLDER_PLUS, 12))
    addFolderBtn.getStyleClass.addAll("small", "subtle", "interactive-hand")
    addFolderBtn.setTooltip(new Tooltip("Recursively scan a folder for *.proto files and add it as an include root"))

    val removeFileBtn = new Button("Remove", FontIcon.of(Feather.TRASH_2, 12))
    removeFileBtn.getStyleClass.addAll("small", "danger", "interactive-hand")
    removeFileBtn.setDisable(true)

    val clearFilesBtn = new Button("Clear")
    clearFilesBtn.getStyleClass.addAll("small", "subtle", "interactive-hand")
    clearFilesBtn.setDisable(filesList.getItems.isEmpty)

    val filesHeader = new HBox(
      6,
      new Label("Entry .proto Files") { getStyleClass.add("form-label") },
      new Region(),
      addFilesBtn,
      addFolderBtn,
      removeFileBtn,
      clearFilesBtn
    )
    HBox.setHgrow(filesHeader.getChildren.get(1), Priority.ALWAYS)
    filesHeader.setAlignment(Pos.CENTER_LEFT)

    val includeList = new ListView[String]()
    includeList.setPrefHeight(115)
    includeList.getSelectionModel.setSelectionMode(SelectionMode.MULTIPLE)
    val existingInitIncludes = initialIncludeDirs.distinct.filter(isExistingDirectory)
    includeList.getItems.addAll(existingInitIncludes: _*)
    includeList.setPlaceholder(new Label("Import root folders (-I). You can also load all *.proto files directly from these roots."))

    val addIncludeBtn = new Button("Add Root Folder…", FontIcon.of(Feather.FOLDER_PLUS, 12))
    addIncludeBtn.getStyleClass.addAll("small", "subtle", "interactive-hand")

    val removeIncludeBtn = new Button("Remove", FontIcon.of(Feather.TRASH_2, 12))
    removeIncludeBtn.getStyleClass.addAll("small", "danger", "interactive-hand")
    removeIncludeBtn.setDisable(true)

    val clearIncludesBtn = new Button("Clear")
    clearIncludesBtn.getStyleClass.addAll("small", "subtle", "interactive-hand")
    clearIncludesBtn.setDisable(includeList.getItems.isEmpty)

    val includesHeader = new HBox(
      6,
      new Label("Import Root Directories (-I)") { getStyleClass.add("form-label") },
      new Region(),
      addIncludeBtn,
      removeIncludeBtn,
      clearIncludesBtn
    )
    HBox.setHgrow(includesHeader.getChildren.get(1), Priority.ALWAYS)
    includesHeader.setAlignment(Pos.CENTER_LEFT)

    val protocHint = new Label("")
    protocHint.getStyleClass.add("info-strip")
    protocHint.setWrapText(true)

    val selectionHint = new Label("")
    selectionHint.getStyleClass.add("form-subtext")
    selectionHint.setWrapText(true)

    val content = new VBox(10, filesHeader, filesList, includesHeader, includeList, selectionHint, protocHint)
    content.setPadding(new Insets(14))

    val cancelBtn = new Button("Cancel")
    cancelBtn.getStyleClass.addAll("subtle", "interactive-hand")

    val loadBtn = new Button("Load Schema", FontIcon.of(Feather.PLAY, 12))
    loadBtn.getStyleClass.addAll("accent", "interactive-hand")
    loadBtn.setDefaultButton(true)

    def refreshState(): Unit = {
      val fileCount = filesList.getItems.size()
      val rootCount = includeList.getItems.size()
      loadBtn.setDisable(fileCount == 0 && rootCount == 0)
      clearFilesBtn.setDisable(fileCount == 0)
      clearIncludesBtn.setDisable(rootCount == 0)
      removeFileBtn.setDisable(filesList.getSelectionModel.getSelectedItems.isEmpty)
      removeIncludeBtn.setDisable(includeList.getSelectionModel.getSelectedItems.isEmpty)

      if (fileCount > 0) {
        selectionHint.setText(s"$fileCount .proto file(s) selected · $rootCount import root(s). Tip: drag & drop files or folders here.")
      } else if (rootCount > 0) {
        selectionHint.setText(s"No individual files selected — Load Schema will recursively scan all *.proto files under your $rootCount root directory(s).")
      } else {
        selectionHint.setText("Add .proto files, add a folder, or drop files/folders directly into this dialog.")
      }

      val files = filesList.getItems.asScala.toList.map(Paths.get(_))
      protocHint.setText(ProtocProtoSchemaAdapter.describeCompilerStatus(protocExecutable, files))
    }

    def addIncludeDirIfNotCovered(dir: Path): Unit = {
      val norm = dir.toAbsolutePath.normalize()
      val existingPaths = includeList.getItems.asScala.toList.map(p => Paths.get(p).toAbsolutePath.normalize())
      if (!existingPaths.exists(existing => norm.startsWith(existing))) {
        includeList.getItems.add(norm.toString)
      }
    }

    def addFolderRecursive(dir: Path): Unit = {
      val norm = dir.toAbsolutePath.normalize()
      currentDir = Some(norm.toFile)
      addIncludeDirIfNotCovered(norm)
      val scanned = ProtoFileScanner.scanDirectory(norm)
      scanned.foreach { p =>
        val str = p.toString
        if (!filesList.getItems.contains(str)) filesList.getItems.add(str)
      }
      refreshState()
    }

    def installListKeyShortcuts(list: ListView[String]): Unit = {
      list.addEventFilter(KeyEvent.KEY_PRESSED, (ev: KeyEvent) => {
        if (ev.getCode == KeyCode.A && ev.isShortcutDown) {
          ev.consume()
          list.getSelectionModel.selectAll()
          refreshState()
        } else if (ev.getCode == KeyCode.BACK_SPACE || ev.getCode == KeyCode.DELETE) {
          val selected = list.getSelectionModel.getSelectedItems.asScala.toList
          if (selected.nonEmpty) {
            ev.consume()
            list.getItems.removeAll(selected.asJava)
            refreshState()
          }
        }
      })
    }

    installListKeyShortcuts(filesList)
    installListKeyShortcuts(includeList)

    // Drag-and-drop support for .proto files and folders
    content.setOnDragOver { ev =>
      if (ev.getDragboard.hasFiles) {
        ev.acceptTransferModes(TransferMode.COPY)
      }
      ev.consume()
    }
    content.setOnDragDropped { ev =>
      val db = ev.getDragboard
      var success = false
      if (db.hasFiles) {
        db.getFiles.asScala.foreach { f =>
          if (f.isDirectory) {
            addFolderRecursive(f.toPath)
            success = true
          } else if (f.isFile && f.getName.toLowerCase.endsWith(".proto")) {
            val p = f.toPath.toAbsolutePath.normalize()
            if (!filesList.getItems.contains(p.toString)) filesList.getItems.add(p.toString)
            Option(f.getParentFile).foreach(parent => currentDir = Some(parent))
            success = true
          }
        }
        refreshState()
      }
      ev.setDropCompleted(success)
      ev.consume()
    }

    val stage = CustomDialogStage.createStage(
      title = "Load Raw .proto Source Files",
      subtitle = Some("Load .proto definitions via protoc or the built-in pure-JVM parser"),
      iconCode = Feather.CODE,
      content = content,
      footer = Some(CustomDialogStage.buildFooterBar(cancelBtn, loadBtn)),
      prefWidth = 660,
      prefHeight = 500,
      minWidth = 520,
      minHeight = 400,
      resizable = true
    )

    filesList.getSelectionModel.getSelectedItems.addListener((_: javafx.collections.ListChangeListener.Change[_ <: String]) => refreshState())
    includeList.getSelectionModel.getSelectedItems.addListener((_: javafx.collections.ListChangeListener.Change[_ <: String]) => refreshState())

    addFilesBtn.setOnAction { _ =>
      val chooser = new FileChooser()
      chooser.setTitle("Select .proto Files")
      currentDir.filter(d => d.exists() && d.isDirectory).foreach(chooser.setInitialDirectory)
      chooser.getExtensionFilters.addAll(
        new FileChooser.ExtensionFilter("Protocol Buffer Files (*.proto)", "*.proto"),
        new FileChooser.ExtensionFilter("All Files (*.*)", "*.*")
      )
      Option(chooser.showOpenMultipleDialog(stage)).foreach { selected =>
        val protoOnly = selected.asScala.filter(f => f.isFile && f.getName.toLowerCase.endsWith(".proto"))
        protoOnly.foreach { f =>
          val p = f.toPath.toAbsolutePath.normalize().toString
          if (!filesList.getItems.contains(p)) filesList.getItems.add(p)
        }
        selected.asScala.headOption.flatMap(f => Option(f.getParentFile)).foreach(d => currentDir = Some(d))
        refreshState()
      }
    }

    addFolderBtn.setOnAction { _ =>
      val chooser = new DirectoryChooser()
      chooser.setTitle("Select Folder Containing .proto Files")
      currentDir.filter(d => d.exists() && d.isDirectory).foreach(chooser.setInitialDirectory)
      Option(chooser.showDialog(stage)).foreach { dir =>
        addFolderRecursive(dir.toPath)
      }
    }

    removeFileBtn.setOnAction { _ =>
      val selected = filesList.getSelectionModel.getSelectedItems.asScala.toList
      if (selected.nonEmpty) filesList.getItems.removeAll(selected.asJava)
      refreshState()
    }

    clearFilesBtn.setOnAction { _ =>
      filesList.getItems.clear()
      refreshState()
    }

    addIncludeBtn.setOnAction { _ =>
      val chooser = new DirectoryChooser()
      chooser.setTitle("Select Protobuf Include Root (-I)")
      currentDir.filter(d => d.exists() && d.isDirectory).foreach(chooser.setInitialDirectory)
      Option(chooser.showDialog(stage)).foreach { dir =>
        val p = dir.toPath.toAbsolutePath.normalize().toString
        if (!includeList.getItems.contains(p)) includeList.getItems.add(p)
        currentDir = Some(dir)
        refreshState()
      }
    }

    removeIncludeBtn.setOnAction { _ =>
      val selected = includeList.getSelectionModel.getSelectedItems.asScala.toList
      if (selected.nonEmpty) includeList.getItems.removeAll(selected.asJava)
      refreshState()
    }

    clearIncludesBtn.setOnAction { _ =>
      includeList.getItems.clear()
      refreshState()
    }

    cancelBtn.setOnAction(_ => stage.close())
    loadBtn.setOnAction { _ =>
      val includes = includeList.getItems.asScala.toList.map(p => Paths.get(p).toAbsolutePath.normalize()).distinct
      val explicitFiles = filesList.getItems.asScala.toList.map(p => Paths.get(p).toAbsolutePath.normalize()).distinct
      val finalFiles =
        if (explicitFiles.nonEmpty) explicitFiles
        else ProtoFileScanner.scanDirectories(includes)

      if (finalFiles.isEmpty) {
        CustomDialogStage.showErrorAlert(
          "No .proto Files Found",
          "No *.proto files were found in the selected root director(ies)."
        )
      } else {
        val lastDir = currentDir
          .map(_.toPath.toAbsolutePath.normalize())
          .orElse(finalFiles.headOption.flatMap(p => Option(p.getParent)))
          .orElse(includes.headOption)
        result = Some(ProtoImportRequest(finalFiles, includes, lastDir))
        stage.close()
      }
    }

    refreshState()
    stage.showAndWait()
    result
  }

  private def resolveInitialDir(
    initialDir: Option[String],
    initialFiles: List[String],
    initialIncludes: List[String]
  ): Option[File] = {
    val candidates =
      initialDir.toList ++
        initialFiles.headOption.flatMap(p => safeParent(p)).toList ++
        initialIncludes
    candidates.flatMap(safeDir).headOption
  }

  private def safeParent(raw: String): Option[String] = {
    try Option(Paths.get(raw).toAbsolutePath.normalize().getParent).map(_.toString)
    catch { case NonFatal(_) => None }
  }

  private def safeDir(raw: String): Option[File] = {
    try {
      val f = new File(raw)
      if (f.exists() && f.isDirectory) Some(f) else None
    } catch {
      case NonFatal(_) => None
    }
  }

  private def isExistingRegularFile(raw: String): Boolean = {
    try {
      val p = Paths.get(raw)
      Files.exists(p) && Files.isRegularFile(p)
    } catch {
      case NonFatal(_) => false
    }
  }

  private def isExistingDirectory(raw: String): Boolean = {
    try {
      val p = Paths.get(raw)
      Files.exists(p) && Files.isDirectory(p)
    } catch {
      case NonFatal(_) => false
    }
  }
}
