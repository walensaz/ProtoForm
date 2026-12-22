package net.protoform.core

import io.grpc.HttpConnectProxiedSocketAddress
import net.protoform.core.model.{EndpointTarget, ProxyConfig, ProxyMode}
import net.protoform.infrastructure.grpc.NettyGrpcChannelAdapter
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress

class ProxyConfigSpec extends AnyFunSuite with Matchers {

  test("matchesNoProxy handles exact hosts, wildcard, leading dots, star suffixes, and IPv6 brackets") {
    ProxyConfig.matchesNoProxy("localhost", "localhost,127.0.0.1,::1") shouldBe true
    ProxyConfig.matchesNoProxy("127.0.0.1", "localhost,127.0.0.1,::1") shouldBe true
    ProxyConfig.matchesNoProxy("[::1]", "localhost,127.0.0.1,::1") shouldBe true
    ProxyConfig.matchesNoProxy("api.internal", ".internal") shouldBe true
    ProxyConfig.matchesNoProxy("sub.corp.local", "*.corp.local") shouldBe true
    ProxyConfig.matchesNoProxy("corp.local", "*.corp.local") shouldBe true
    ProxyConfig.matchesNoProxy("anything.example.com", "*") shouldBe true
    ProxyConfig.matchesNoProxy("api.external.com", "localhost,.internal") shouldBe false
  }

  test("parseProxyUrl extracts host, port, and optional basic credentials") {
    val parsed = ProxyConfig.parseProxyUrl("http://alice:s3cr3t@proxy.corp.local:3128")
    parsed shouldBe Some(ProxyConfig(
      mode = ProxyMode.Http,
      host = "proxy.corp.local",
      port = 3128,
      username = Some("alice"),
      password = Some("s3cr3t")
    ))

    val bare = ProxyConfig.parseProxyUrl("proxy.corp.local")
    bare.map(p => (p.host, p.port, p.username)) shouldBe Some(("proxy.corp.local", 8080, None))
    ProxyConfig.parseProxyUrl("") shouldBe None
  }

  test("NettyGrpcChannelAdapter builds HTTP CONNECT proxy detector respecting noProxy and distinct channel keys") {
    val adapter = new NettyGrpcChannelAdapter()
    try {
      val proxy = ProxyConfig(
        mode = ProxyMode.Http,
        host = "127.0.0.1",
        port = 8443,
        username = Some("user"),
        password = Some("pass"),
        noProxy = "localhost,.local"
      )
      val detector = adapter.buildProxyDetector(proxy, useTls = true)

      val proxied = detector.proxyFor(InetSocketAddress.createUnresolved("api.prod.example.com", 443))
      proxied shouldBe a[HttpConnectProxiedSocketAddress]
      val connectAddr = proxied.asInstanceOf[HttpConnectProxiedSocketAddress]
      connectAddr.getUsername shouldBe "user"
      connectAddr.getPassword shouldBe "pass"
      connectAddr.getProxyAddress.asInstanceOf[InetSocketAddress].getPort shouldBe 8443

      // Bypassed host returns null (direct)
      detector.proxyFor(InetSocketAddress.createUnresolved("service.local", 50051)) shouldBe null

      // Direct mode always returns null
      val directDetector = adapter.buildProxyDetector(ProxyConfig(mode = ProxyMode.Direct), useTls = false)
      directDetector.proxyFor(InetSocketAddress.createUnresolved("api.prod.example.com", 443)) shouldBe null

      // Distinct proxy configs produce distinct channels in the pool
      val targetDirect = EndpointTarget(name = "t1", host = "127.0.0.1", port = 50051, proxyConfig = Some(ProxyConfig(mode = ProxyMode.Direct)))
      val targetProxied = targetDirect.copy(proxyConfig = Some(proxy))
      val ch1 = adapter.getOrCreateChannel(targetDirect).fold(e => fail(e.message), identity)
      val ch2 = adapter.getOrCreateChannel(targetProxied).fold(e => fail(e.message), identity)
      (ch1 eq ch2) shouldBe false
    } finally {
      adapter.shutdownAll()
    }
  }
}
