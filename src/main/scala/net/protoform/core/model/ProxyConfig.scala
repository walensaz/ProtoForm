package net.protoform.core.model

import java.net.URI
import scala.util.control.NonFatal

enum ProxyMode {
  case Direct, System, Http
}

object ProxyMode {
  def fromString(raw: String): ProxyMode = {
    Option(raw).map(_.trim.toLowerCase).getOrElse("") match {
      case "system" => ProxyMode.System
      case "http"   => ProxyMode.Http
      case _        => ProxyMode.Direct
    }
  }
}

final case class ProxyConfig(
  mode: ProxyMode = ProxyMode.Direct,
  host: String = "",
  port: Int = 8080,
  username: Option[String] = None,
  password: Option[String] = None,
  noProxy: String = "localhost,127.0.0.1,::1"
) {
  def normalized: ProxyConfig = copy(
    host = Option(host).map(_.trim).getOrElse(""),
    port = if (port > 0 && port <= 65535) port else 8080,
    username = username.map(_.trim).filter(_.nonEmpty),
    password = password.filter(_.nonEmpty),
    noProxy = Option(noProxy).map(_.trim).getOrElse("")
  )

  def isValidHttpProxy: Boolean = {
    val n = normalized
    n.mode == ProxyMode.Http && n.host.nonEmpty && n.port > 0 && n.port <= 65535
  }

  def shouldBypass(targetHost: String): Boolean = {
    ProxyConfig.matchesNoProxy(targetHost, noProxy)
  }
}

object ProxyConfig {
  def matchesNoProxy(targetHost: String, noProxyCsv: String): Boolean = {
    val cleanTarget = Option(targetHost).map(_.trim.stripPrefix("[").stripSuffix("]").toLowerCase).getOrElse("")
    if (cleanTarget.isEmpty || noProxyCsv == null || noProxyCsv.trim.isEmpty) {
      false
    } else {
      val entries = noProxyCsv.split("[,;\\s]+").map(_.trim.toLowerCase).filter(_.nonEmpty)
      entries.exists { rawEntry =>
        val entry = rawEntry.stripPrefix("[").stripSuffix("]")
        if (entry == "*") {
          true
        } else if (entry.startsWith("*.")) {
          val suffix = entry.stripPrefix("*") // ".corp.local"
          val bare = entry.stripPrefix("*.")
          cleanTarget == bare || cleanTarget.endsWith(suffix)
        } else if (entry.startsWith(".")) {
          val bare = entry.stripPrefix(".")
          cleanTarget == bare || cleanTarget.endsWith(entry)
        } else {
          cleanTarget == entry || cleanTarget.endsWith(s".$entry")
        }
      }
    }
  }

  def parseProxyUrl(rawUrl: String): Option[ProxyConfig] = {
    val trimmed = Option(rawUrl).map(_.trim).getOrElse("")
    if (trimmed.isEmpty) return None
    val withScheme = if (trimmed.contains("://")) trimmed else s"http://$trimmed"
    try {
      val uri = new URI(withScheme)
      Option(uri.getHost).map(_.trim).filter(_.nonEmpty).map { host =>
        val port = if (uri.getPort > 0 && uri.getPort <= 65535) uri.getPort else 8080
        val (userOpt, passOpt) = Option(uri.getUserInfo).filter(_.nonEmpty) match {
          case Some(info) =>
            val sep = info.indexOf(':')
            if (sep >= 0) (Some(info.substring(0, sep)).filter(_.nonEmpty), Some(info.substring(sep + 1)).filter(_.nonEmpty))
            else (Some(info), None)
          case None => (None, None)
        }
        ProxyConfig(
          mode = ProxyMode.Http,
          host = host,
          port = port,
          username = userOpt,
          password = passOpt
        )
      }
    } catch {
      case NonFatal(_) => None
    }
  }
}
