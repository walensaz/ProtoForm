package net.protoform.ui.editor

import javafx.geometry.{Insets, Pos}
import javafx.scene.control._
import javafx.scene.input.{KeyCode, KeyEvent}
import javafx.scene.layout.{HBox, Priority, Region}
import org.fxmisc.richtext.model.{StyleSpans, StyleSpansBuilder}
import org.kordamp.ikonli.feather.Feather
import org.kordamp.ikonli.javafx.FontIcon

import java.util.{ArrayList, Collection => JCollection, Collections}
import java.util.regex.{Pattern, PatternSyntaxException}

final case class SearchMatch(start: Int, end: Int)

object CodeSearchEngine {
  val MaxMatches: Int = 10000

  def findMatches(
    text: String,
    query: String,
    caseSensitive: Boolean = false,
    regex: Boolean = false
  ): Either[String, Vector[SearchMatch]] = {
    if (text == null || text.isEmpty || query == null || query.isEmpty) {
      return Right(Vector.empty)
    }
    val flags = if (caseSensitive) 0 else Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    val compiled =
      try {
        val patternText = if (regex) query else Pattern.quote(query)
        Right(Pattern.compile(patternText, flags))
      } catch {
        case ex: PatternSyntaxException =>
          Left(Option(ex.getDescription).getOrElse("Invalid regex"))
      }

    compiled.map { pattern =>
      val matcher = pattern.matcher(text)
      val out = Vector.newBuilder[SearchMatch]
      var count = 0
      var searchFrom = 0
      while (searchFrom <= text.length && count < MaxMatches && matcher.find(searchFrom)) {
        val start = matcher.start()
        val end = matcher.end()
        if (end > start) {
          out += SearchMatch(start, end)
          count += 1
          searchFrom = end
        } else {
          // Guard against zero-width regex matches looping forever
          searchFrom = start + 1
        }
      }
      out.result()
    }
  }

  def buildSearchSpans(
    textLength: Int,
    matches: Vector[SearchMatch],
    activeIndex: Int
  ): StyleSpans[JCollection[String]] = {
    val builder = new StyleSpansBuilder[JCollection[String]]()
    var cursor = 0
    var idx = 0
    while (idx < matches.length) {
      val m = matches(idx)
      val clampedStart = Math.max(cursor, Math.min(m.start, textLength))
      val clampedEnd = Math.max(clampedStart, Math.min(m.end, textLength))
      if (clampedStart > cursor) {
        builder.add(Collections.emptyList[String](), clampedStart - cursor)
      }
      if (clampedEnd > clampedStart) {
        val cls = if (idx == activeIndex) "search-match-active" else "search-match"
        builder.add(Collections.singletonList(cls), clampedEnd - clampedStart)
        cursor = clampedEnd
      }
      idx += 1
    }
    if (cursor < textLength) {
      builder.add(Collections.emptyList[String](), textLength - cursor)
    } else if (textLength == 0) {
      builder.add(Collections.emptyList[String](), 0)
    }
    builder.create()
  }

  def overlayHighlights(
    baseSpans: StyleSpans[JCollection[String]],
    textLength: Int,
    matches: Vector[SearchMatch],
    activeIndex: Int
  ): StyleSpans[JCollection[String]] = {
    if (matches.isEmpty || textLength <= 0) return baseSpans
    val searchSpans = buildSearchSpans(textLength, matches, activeIndex)
    baseSpans.overlay(
      searchSpans,
      (base: JCollection[String], extra: JCollection[String]) => {
        if (extra == null || extra.isEmpty) base
        else if (base == null || base.isEmpty) extra
        else {
          val merged = new ArrayList[String](base.size() + extra.size())
          merged.addAll(base)
          merged.addAll(extra)
          merged
        }
      }
    )
  }

  def nextIndex(currentIndex: Int, total: Int, forward: Boolean): Int = {
    if (total <= 0) -1
    else if (currentIndex < 0 || currentIndex >= total) {
      if (forward) 0 else total - 1
    } else if (forward) {
      (currentIndex + 1) % total
    } else {
      (currentIndex - 1 + total) % total
    }
  }
}

class CodeSearchBar(
  target: JsonCodeArea,
  placeholder: String = "Find in JSON…"
) extends HBox(6) {
  getStyleClass.add("code-search-bar")
  setAlignment(Pos.CENTER_LEFT)
  setPadding(new Insets(5, 8, 5, 8))
  setVisible(false)
  setManaged(false)

  private var matches: Vector[SearchMatch] = Vector.empty
  private var activeIndex: Int = -1

  private val searchIcon = FontIcon.of(Feather.SEARCH, 12)
  searchIcon.getStyleClass.add("search-bar-icon")

  val searchField = new TextField()
  searchField.setPromptText(placeholder)
  searchField.getStyleClass.addAll("code-search-field")
  HBox.setHgrow(searchField, Priority.ALWAYS)

  val matchCountLabel = new Label("")
  matchCountLabel.getStyleClass.addAll("info-strip", "code-search-count")
  matchCountLabel.setMinWidth(Region.USE_PREF_SIZE)

  val caseToggle = new ToggleButton("Aa")
  caseToggle.getStyleClass.addAll("small", "subtle", "code-search-toggle", "interactive-hand")
  caseToggle.setTooltip(new Tooltip("Match Case"))
  caseToggle.setMinWidth(Region.USE_PREF_SIZE)

  val regexToggle = new ToggleButton(".*")
  regexToggle.getStyleClass.addAll("small", "subtle", "code-search-toggle", "interactive-hand")
  regexToggle.setTooltip(new Tooltip("Use Regular Expression"))
  regexToggle.setMinWidth(Region.USE_PREF_SIZE)

  val prevBtn = new Button("", FontIcon.of(Feather.CHEVRON_UP, 12))
  prevBtn.getStyleClass.addAll("small", "subtle", "icon-only-btn", "interactive-hand")
  prevBtn.setTooltip(new Tooltip("Previous Match (Shift+Enter)"))
  prevBtn.setDisable(true)

  val nextBtn = new Button("", FontIcon.of(Feather.CHEVRON_DOWN, 12))
  nextBtn.getStyleClass.addAll("small", "subtle", "icon-only-btn", "interactive-hand")
  nextBtn.setTooltip(new Tooltip("Next Match (Enter)"))
  nextBtn.setDisable(true)

  val closeBtn = new Button("", FontIcon.of(Feather.X, 12))
  closeBtn.getStyleClass.addAll("small", "subtle", "icon-only-btn", "interactive-hand")
  closeBtn.setTooltip(new Tooltip("Close Search (Esc)"))

  getChildren.addAll(searchIcon, searchField, matchCountLabel, caseToggle, regexToggle, prevBtn, nextBtn, closeBtn)

  searchField.textProperty().addListener((_, _, _) => runSearch(jumpToMatch = true))
  caseToggle.selectedProperty().addListener((_, _, _) => runSearch(jumpToMatch = true))
  regexToggle.selectedProperty().addListener((_, _, _) => runSearch(jumpToMatch = true))

  prevBtn.setOnAction(_ => navigate(forward = false))
  nextBtn.setOnAction(_ => navigate(forward = true))
  closeBtn.setOnAction(_ => close())

  searchField.addEventFilter(KeyEvent.KEY_PRESSED, (ev: KeyEvent) => {
    ev.getCode match {
      case KeyCode.ENTER =>
        ev.consume()
        navigate(forward = !ev.isShiftDown)
      case KeyCode.ESCAPE =>
        ev.consume()
        close()
      case _ => ()
    }
  })

  target.codeArea.textProperty().addListener((_, _, _) => {
    if (isVisible) {
      runSearch(jumpToMatch = false)
    }
  })

  def open(): Unit = {
    val selected = Option(target.codeArea.getSelectedText).map(_.trim).getOrElse("")
    if (selected.nonEmpty && !selected.contains("\n") && selected.length <= 120) {
      searchField.setText(selected)
    }
    setVisible(true)
    setManaged(true)
    searchField.requestFocus()
    searchField.selectAll()
    runSearch(jumpToMatch = true)
  }

  def close(): Unit = {
    setVisible(false)
    setManaged(false)
    matches = Vector.empty
    activeIndex = -1
    target.clearSearchHighlights()
    target.codeArea.requestFocus()
  }

  def navigate(forward: Boolean): Unit = {
    if (matches.isEmpty) return
    activeIndex = CodeSearchEngine.nextIndex(activeIndex, matches.size, forward)
    applyMatchState(jumpToMatch = true)
  }

  private def runSearch(jumpToMatch: Boolean): Unit = {
    val query = Option(searchField.getText).getOrElse("")
    if (query.isEmpty) {
      matches = Vector.empty
      activeIndex = -1
      matchCountLabel.setText("")
      matchCountLabel.getStyleClass.remove("status-text-error")
      prevBtn.setDisable(true)
      nextBtn.setDisable(true)
      target.clearSearchHighlights()
      return
    }

    CodeSearchEngine.findMatches(
      text = target.getText,
      query = query,
      caseSensitive = caseToggle.isSelected,
      regex = regexToggle.isSelected
    ) match {
      case Left(_) =>
        matches = Vector.empty
        activeIndex = -1
        matchCountLabel.setText("Invalid regex")
        if (!matchCountLabel.getStyleClass.contains("status-text-error")) {
          matchCountLabel.getStyleClass.add("status-text-error")
        }
        prevBtn.setDisable(true)
        nextBtn.setDisable(true)
        target.clearSearchHighlights()

      case Right(found) =>
        matchCountLabel.getStyleClass.remove("status-text-error")
        matches = found
        activeIndex = if (found.isEmpty) -1 else {
          val caret = target.codeArea.getCaretPosition
          val atOrAfter = found.indexWhere(_.start >= caret)
          if (atOrAfter >= 0) atOrAfter else 0
        }
        applyMatchState(jumpToMatch)
    }
  }

  private def applyMatchState(jumpToMatch: Boolean): Unit = {
    val hasMatches = matches.nonEmpty && activeIndex >= 0
    prevBtn.setDisable(!hasMatches)
    nextBtn.setDisable(!hasMatches)
    val cappedSuffix = if (matches.size >= CodeSearchEngine.MaxMatches) "+" else ""
    matchCountLabel.setText(
      if (hasMatches) s"${activeIndex + 1} / ${matches.size}$cappedSuffix"
      else "No matches"
    )
    target.setSearchHighlights(matches, activeIndex)
    if (jumpToMatch && hasMatches) {
      target.selectAndRevealMatch(matches(activeIndex))
    }
  }
}
