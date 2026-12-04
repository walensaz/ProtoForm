package net.protoform.ui.editor

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class CodeSearchEngineSpec extends AnyFlatSpec with Matchers {

  "CodeSearchEngine.findMatches" should "find case-insensitive literal matches by default" in {
    val json = """{"status": "OK", "StatusMessage": "ok"}"""
    val res = CodeSearchEngine.findMatches(json, "status")
    res.isRight shouldBe true
    val matches = res.toOption.get
    matches.size shouldBe 2
    json.substring(matches(0).start, matches(0).end) shouldBe "status"
    json.substring(matches(1).start, matches(1).end) shouldBe "Status"
  }

  it should "respect case-sensitive search when enabled" in {
    val json = """{"status": "OK", "StatusMessage": "ok"}"""
    val res = CodeSearchEngine.findMatches(json, "Status", caseSensitive = true)
    res.toOption.get.size shouldBe 1
    val m = res.toOption.get.head
    json.substring(m.start, m.end) shouldBe "Status"
  }

  it should "escape regex metacharacters in literal mode" in {
    val text = """{"price": "$10.00", "other": "10X00"}"""
    val res = CodeSearchEngine.findMatches(text, "10.00", caseSensitive = false, regex = false)
    res.toOption.get.size shouldBe 1
  }

  it should "support regex mode and reject invalid regexes gracefully" in {
    val text = """{"id": 123, "code": 4567}"""
    val valid = CodeSearchEngine.findMatches(text, "\\d{3,4}", regex = true)
    valid.toOption.get.size shouldBe 2

    val invalid = CodeSearchEngine.findMatches(text, "[unclosed", regex = true)
    invalid.isLeft shouldBe true
  }

  it should "guard against zero-length regex matches without looping" in {
    val res = CodeSearchEngine.findMatches("abc", "a*", regex = true)
    res.isRight shouldBe true
    res.toOption.get should contain only SearchMatch(0, 1)
  }

  "CodeSearchEngine.nextIndex" should "wrap around cleanly in both directions" in {
    CodeSearchEngine.nextIndex(-1, 3, forward = true) shouldBe 0
    CodeSearchEngine.nextIndex(-1, 3, forward = false) shouldBe 2
    CodeSearchEngine.nextIndex(2, 3, forward = true) shouldBe 0
    CodeSearchEngine.nextIndex(0, 3, forward = false) shouldBe 2
    CodeSearchEngine.nextIndex(0, 0, forward = true) shouldBe -1
  }

  "CodeSearchEngine.overlayHighlights" should "merge search highlight classes onto JSON syntax spans" in {
    val json = """{"name": "alice"}"""
    val base = JsonCodeArea.computeHighlighting(json)
    val matches = CodeSearchEngine.findMatches(json, "alice").toOption.get
    val overlaid = CodeSearchEngine.overlayHighlights(base, json.length, matches, activeIndex = 0)
    overlaid.length() shouldBe json.length
    val activeStyle = overlaid.subView(matches.head.start, matches.head.end).styleStream().findFirst().orElseThrow()
    activeStyle.contains("json-string") shouldBe true
    activeStyle.contains("search-match-active") shouldBe true
  }
}
