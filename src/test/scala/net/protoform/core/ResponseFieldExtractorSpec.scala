package net.protoform.core

import net.protoform.core.call.ResponseFieldExtractor
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class ResponseFieldExtractorSpec extends AnyFunSuite with Matchers {

  test("extractFieldFromLine parses unquoted strings, URLs, numbers, booleans, null, and inline objects") {
    ResponseFieldExtractor.extractFieldFromLine("""  "access_token": "eyJhbGciOiJIUzI1NiJ9.abc:123", """) shouldBe
      Some("access_token" -> "eyJhbGciOiJIUzI1NiJ9.abc:123")

    ResponseFieldExtractor.extractFieldFromLine("""  "endpoint": "https://api.example.com:443/v1" """) shouldBe
      Some("endpoint" -> "https://api.example.com:443/v1")

    ResponseFieldExtractor.extractFieldFromLine("""  "order_id": 42,""") shouldBe
      Some("order_id" -> "42")

    ResponseFieldExtractor.extractFieldFromLine("""  "is_active": true,""") shouldBe
      Some("is_active" -> "true")

    ResponseFieldExtractor.extractFieldFromLine("""  "deleted_at": null""") shouldBe
      Some("deleted_at" -> "null")

    ResponseFieldExtractor.extractFieldFromLine("""  "meta": {"env": "prod"},""") shouldBe
      Some("meta" -> """{"env":"prod"}""")
  }

  test("extractFieldFromLine returns None for structural braces, blank lines, or unclosed multiline objects") {
    ResponseFieldExtractor.extractFieldFromLine("{") shouldBe None
    ResponseFieldExtractor.extractFieldFromLine("}") shouldBe None
    ResponseFieldExtractor.extractFieldFromLine("") shouldBe None
    ResponseFieldExtractor.extractFieldFromLine("""  "nested": {""") shouldBe None
  }
}
