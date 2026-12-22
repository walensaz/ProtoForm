package net.protoform.infrastructure.grpc

import io.grpc.{HttpConnectProxiedSocketAddress, ManagedChannel, ProxiedSocketAddress, ProxyDetector}
import io.grpc.netty.shaded.io.grpc.netty.{GrpcSslContexts, NettyChannelBuilder}
import io.grpc.netty.shaded.io.netty.handler.ssl.util.InsecureTrustManagerFactory
import net.protoform.core.error.DomainError
import net.protoform.core.model.{EndpointTarget, ProxyConfig, ProxyMode}
import net.protoform.ports.rpc.GrpcChannelPort

import java.io.File
import java.net.{InetSocketAddress, SocketAddress}
import java.util.concurrent.{ConcurrentHashMap, TimeUnit}
import scala.util.control.NonFatal

class NettyGrpcChannelAdapter extends GrpcChannelPort {
  private case class ChannelKey(
    uriString: String,
    overrideAuthority: Option[String],
    tlsCertPath: Option[String],
    insecureSkipTlsVerify: Boolean,
    clientCertPath: Option[String],
    clientKeyPath: Option[String],
    maxInboundBytes: Int,
    proxyConfig: ProxyConfig
  )

  private val channels = new ConcurrentHashMap[ChannelKey, ManagedChannel]()

  private def normalizeOpt(opt: Option[String]): Option[String] = {
    opt.map(_.trim).filter(_.nonEmpty)
  }

  private def effectiveProxy(target: EndpointTarget): ProxyConfig = {
    target.proxyConfig.map(_.normalized).getOrElse(ProxyConfig())
  }

  private def cacheKey(target: EndpointTarget, maxInboundMessageMb: Int): ChannelKey = {
    val safeMb = Math.max(1, Math.min(512, maxInboundMessageMb))
    ChannelKey(
      uriString = target.uriString,
      overrideAuthority = target.overrideAuthority,
      tlsCertPath = normalizeOpt(target.tlsCertPath),
      insecureSkipTlsVerify = target.insecureSkipTlsVerify,
      clientCertPath = normalizeOpt(target.clientCertPath),
      clientKeyPath = normalizeOpt(target.clientKeyPath),
      maxInboundBytes = safeMb * 1024 * 1024,
      proxyConfig = effectiveProxy(target)
    )
  }

  override def getOrCreateChannel(target: EndpointTarget): Either[DomainError, ManagedChannel] = {
    getOrCreateChannel(target, maxInboundMessageMb = 32)
  }

  override def getOrCreateChannel(target: EndpointTarget, maxInboundMessageMb: Int): Either[DomainError, ManagedChannel] = {
    try {
      val key = cacheKey(target, maxInboundMessageMb)
      val channel = channels.compute(
        key,
        (_, existing) => {
          if (existing != null && !existing.isShutdown && !existing.isTerminated) {
            existing
          } else {
            buildChannel(target, key.maxInboundBytes)
          }
        }
      )
      Right(channel)
    } catch {
      case NonFatal(e) =>
        Left(DomainError.EndpointUnreachable(
          target,
          Option(e.getMessage).getOrElse(e.getClass.getSimpleName),
          Some(e)
        ))
    }
  }

  private def buildChannel(target: EndpointTarget, maxInboundBytes: Int): ManagedChannel = {
    val builder = NettyChannelBuilder
      .forAddress(target.host, target.port)
      .maxInboundMessageSize(maxInboundBytes)
      .keepAliveTime(60, TimeUnit.SECONDS)
      .keepAliveTimeout(20, TimeUnit.SECONDS)

    target.overrideAuthority.foreach(builder.overrideAuthority)
    builder.proxyDetector(buildProxyDetector(effectiveProxy(target), target.useTls))

    if (target.useTls) {
      val caOpt = normalizeOpt(target.tlsCertPath)
      val certOpt = normalizeOpt(target.clientCertPath)
      val keyOpt = normalizeOpt(target.clientKeyPath)

      val hasClientPair = (certOpt, keyOpt) match {
        case (Some(_), Some(_)) => true
        case (None, None)       => false
        case _ =>
          throw new IllegalArgumentException(
            "mTLS requires both a client certificate (.pem/.crt) and a client private key (.pem/.key)."
          )
      }

      if (!target.insecureSkipTlsVerify && caOpt.isEmpty && !hasClientPair) {
        builder.useTransportSecurity()
      } else {
        val sslBuilder = GrpcSslContexts.forClient()
        if (target.insecureSkipTlsVerify) {
          sslBuilder.trustManager(InsecureTrustManagerFactory.INSTANCE)
        } else {
          caOpt.foreach(p => sslBuilder.trustManager(requireReadableFile(p, "CA certificate")))
        }
        if (hasClientPair) {
          val certFile = requireReadableFile(certOpt.get, "client certificate")
          val keyFile = requireReadableFile(keyOpt.get, "client private key")
          try {
            sslBuilder.keyManager(certFile, keyFile)
          } catch {
            case NonFatal(e) =>
              throw new IllegalArgumentException(
                s"Failed to load mTLS client certificate/key (ensure private key is unencrypted PKCS#8 PEM): ${e.getMessage}",
                e
              )
          }
        }
        builder.sslContext(sslBuilder.build())
      }
    } else {
      builder.usePlaintext()
    }

    builder.build()
  }

  private[protoform] def buildProxyDetector(proxy: ProxyConfig, useTls: Boolean): ProxyDetector = {
    proxy.mode match {
      case ProxyMode.Direct =>
        new ProxyDetector {
          override def proxyFor(targetServerAddress: SocketAddress): ProxiedSocketAddress = null
        }

      case ProxyMode.System =>
        new ProxyDetector {
          override def proxyFor(targetServerAddress: SocketAddress): ProxiedSocketAddress = {
            resolveSystemProxy(targetServerAddress, useTls, proxy.noProxy)
          }
        }

      case ProxyMode.Http =>
        if (!proxy.isValidHttpProxy) {
          throw new IllegalArgumentException("HTTP proxy mode requires a valid proxy host and port (1-65535).")
        }
        new ProxyDetector {
          override def proxyFor(targetServerAddress: SocketAddress): ProxiedSocketAddress = {
            targetServerAddress match {
              case inet: InetSocketAddress =>
                val hostStr = Option(inet.getHostString).getOrElse("")
                if (proxy.shouldBypass(hostStr)) null
                else buildHttpConnectAddress(inet, proxy)
              case _ => null
            }
          }
        }
    }
  }

  private def resolveSystemProxy(
    targetServerAddress: SocketAddress,
    useTls: Boolean,
    extraNoProxy: String
  ): ProxiedSocketAddress = {
    targetServerAddress match {
      case inet: InetSocketAddress =>
        val targetHost = Option(inet.getHostString).getOrElse("")
        val envNoProxy = sys.env.get("NO_PROXY").orElse(sys.env.get("no_proxy")).getOrElse("")
        val jvmNonProxy = Option(System.getProperty("http.nonProxyHosts")).map(_.replace('|', ',')).getOrElse("")
        val combinedNoProxy = Seq(envNoProxy, jvmNonProxy, extraNoProxy).filter(_.nonEmpty).mkString(",")
        if (ProxyConfig.matchesNoProxy(targetHost, combinedNoProxy)) {
          return null
        }

        val envKeys =
          if (useTls) Seq("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
          else Seq("HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy")
        val envProxy = envKeys.flatMap(k => sys.env.get(k)).map(_.trim).find(_.nonEmpty).flatMap(ProxyConfig.parseProxyUrl)

        def propPair(hostKey: String, portKey: String): Option[ProxyConfig] = {
          Option(System.getProperty(hostKey)).map(_.trim).filter(_.nonEmpty).map { h =>
            val p = Option(System.getProperty(portKey)).flatMap(_.trim.toIntOption).filter(v => v > 0 && v <= 65535).getOrElse(8080)
            ProxyConfig(mode = ProxyMode.Http, host = h, port = p)
          }
        }

        val propProxy = envProxy.orElse {
          if (useTls) propPair("https.proxyHost", "https.proxyPort").orElse(propPair("http.proxyHost", "http.proxyPort"))
          else propPair("http.proxyHost", "http.proxyPort").orElse(propPair("https.proxyHost", "https.proxyPort"))
        }

        propProxy.map(cfg => buildHttpConnectAddress(inet, cfg)).orNull
      case _ => null
    }
  }

  private def buildHttpConnectAddress(target: InetSocketAddress, proxy: ProxyConfig): ProxiedSocketAddress = {
    val b = HttpConnectProxiedSocketAddress.newBuilder()
      .setProxyAddress(new InetSocketAddress(proxy.host, proxy.port))
      .setTargetAddress(target)
    proxy.username.foreach(b.setUsername)
    proxy.password.foreach(b.setPassword)
    b.build()
  }

  private def requireReadableFile(path: String, label: String): File = {
    val file = new File(path)
    if (!file.exists() || !file.isFile) {
      throw new IllegalArgumentException(s"Configured $label file does not exist: $path")
    }
    file
  }

  override def shutdownChannel(target: EndpointTarget): Unit = {
    val caOpt = normalizeOpt(target.tlsCertPath)
    val clientCertOpt = normalizeOpt(target.clientCertPath)
    val clientKeyOpt = normalizeOpt(target.clientKeyPath)
    val snapshot = channels.entrySet().toArray(Array.empty[java.util.Map.Entry[ChannelKey, ManagedChannel]])
    snapshot.foreach { entry =>
      val k = entry.getKey
      if (
        k.uriString == target.uriString &&
        k.overrideAuthority == target.overrideAuthority &&
        k.tlsCertPath == caOpt &&
        k.clientCertPath == clientCertOpt &&
        k.clientKeyPath == clientKeyOpt
      ) {
        val removed = channels.remove(k)
        if (removed != null) {
          awaitShutdown(removed)
        }
      }
    }
  }

  override def shutdownAll(): Unit = {
    val snapshot = channels.values().toArray(Array.empty[ManagedChannel])
    channels.clear()
    snapshot.foreach { channel =>
      try {
        channel.shutdown()
      } catch {
        case NonFatal(_) => ()
      }
    }
    snapshot.foreach(awaitTerminationOrForce)
  }

  private def awaitShutdown(channel: ManagedChannel): Unit = {
    try {
      channel.shutdown()
    } catch {
      case NonFatal(_) => ()
    }
    awaitTerminationOrForce(channel)
  }

  private def awaitTerminationOrForce(channel: ManagedChannel): Unit = {
    try {
      if (!channel.awaitTermination(3, TimeUnit.SECONDS)) {
        channel.shutdownNow()
      }
    } catch {
      case _: InterruptedException =>
        channel.shutdownNow()
        Thread.currentThread().interrupt()
      case NonFatal(_) =>
        try {
          channel.shutdownNow()
        } catch {
          case NonFatal(_) => ()
        }
    }
  }
}
