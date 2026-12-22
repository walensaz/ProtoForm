package net.protoform.core.call

import com.google.gson.{JsonElement, JsonParser}

import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

object ResponseFieldExtractor {

  /**
   * Extracts `(fieldName, displayValue)` from a single formatted JSON line such as
   * `  "access_token": "eyJhbGci...",` or `  "count": 42,`.
   * String primitives are unquoted for direct clipboard / `{{var}}` use.
   */
  def extractFieldFromLine(line: String): Option[(String, String)] = {
    val trimmed = Option(line).map(_.trim).getOrElse("")
    if (trimmed.isEmpty || !trimmed.startsWith("\"")) {
      None
    } else {
      val withoutComma = if (trimmed.endsWith(",")) trimmed.dropRight(1).trim else trimmed
      try {
        val parsed = JsonParser.parseString(s"{$withoutComma}")
        if (parsed != null && parsed.isJsonObject) {
          val entries = parsed.getAsJsonObject.entrySet().asScala.toList
          entries.headOption.map { entry =>
            entry.getKey -> formatExtractedValue(entry.getValue)
          }
        } else {
          None
        }
      } catch {
        case NonFatal(_) => None
      }
    }
  }

  private def formatExtractedValue(el: JsonElement): String = {
    if (el == null || el.isJsonNull) {
      "null"
    } else if (el.isJsonPrimitive) {
      val prim = el.getAsJsonPrimitive
      if (prim.isString) prim.getAsString else prim.toString
    } else {
      el.toString
    }
  }
}
