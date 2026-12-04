package net.protoform.infrastructure

import net.protoform.core.schema.{ProtoType, RpcPattern}
import net.protoform.infrastructure.schema.{
  DescriptorRegistry,
  DescriptorSetSchemaAdapter,
  ProtoFileScanner,
  ProtocLocator,
  ProtocProtoSchemaAdapter,
  WireProtoSchemaAdapter
}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Paths}

class WireProtoSchemaAdapterSpec extends AnyFunSuite with Matchers {

  test("parses demo-server .proto files with package-relative imports and well-known types without -I") {
    val sandboxProto = Paths.get("demo-server/protos/demo/sandbox.proto").toAbsolutePath.normalize()
    val ordersProto = Paths.get("demo-server/protos/demo/orders.proto").toAbsolutePath.normalize()
    assume(Files.exists(sandboxProto) && Files.exists(ordersProto), "demo-server protos must exist")

    val registry = new DescriptorRegistry()
    val adapter = new WireProtoSchemaAdapter(registry)

    // Intentionally pass Nil for includeDirs to verify automatic import-root inference
    val services = adapter.loadProtoFiles(List(sandboxProto, ordersProto), Nil).fold(
      err => fail(s"Wire parser failed: ${err.message}"),
      identity
    )

    services.map(_.fullName) should contain allOf ("demo.sandbox.v1.SandboxService", "demo.orders.v1.OrderService")
    val sandbox = services.find(_.fullName == "demo.sandbox.v1.SandboxService").get
    sandbox.methods.find(_.name == "Echo").map(_.pattern) shouldBe Some(RpcPattern.Unary)
    sandbox.methods.find(_.name == "StreamEvents").map(_.pattern) shouldBe Some(RpcPattern.ServerStreaming)
    sandbox.methods.find(_.name == "CollectMetrics").map(_.pattern) shouldBe Some(RpcPattern.ClientStreaming)
    sandbox.methods.find(_.name == "InteractiveChat").map(_.pattern) shouldBe Some(RpcPattern.BidirectionalStreaming)

    // Verify descriptors are registered in DescriptorRegistry for DynamicCallAdapter
    val echoMethod = sandbox.methods.find(_.name == "Echo").get
    registry.resolveMessage(echoMethod.schemaHandle, echoMethod.inputSchema.fullName).isDefined shouldBe true
  }

  test("parses maps, oneofs, proto3 optional fields, nested messages, and enums") {
    val tempDir = Files.createTempDirectory("protoform-wire-test-")
    try {
      val protoFile = tempDir.resolve("complex.proto")
      Files.writeString(
        protoFile,
        """syntax = "proto3";
          |package acme.v1;
          |
          |import "google/protobuf/timestamp.proto";
          |
          |enum Priority {
          |  PRIORITY_UNSPECIFIED = 0;
          |  PRIORITY_HIGH = 1;
          |}
          |
          |message ComplexRequest {
          |  string id = 1;
          |  optional string nickname = 2;
          |  Priority priority = 3;
          |  map<string, int32> scores = 4;
          |  repeated string tags = 5;
          |  google.protobuf.Timestamp created_at = 6;
          |  oneof target {
          |    string email = 7;
          |    int64 user_id = 8;
          |  }
          |  message Meta {
          |    string source = 1;
          |  }
          |  Meta meta = 9;
          |}
          |
          |message ComplexResponse {
          |  bool ok = 1;
          |}
          |
          |service ComplexService {
          |  rpc Submit(ComplexRequest) returns (ComplexResponse);
          |}
          |""".stripMargin
      )

      val registry = new DescriptorRegistry()
      val adapter = new WireProtoSchemaAdapter(registry)
      val services = adapter.loadProtoFiles(List(protoFile), Nil).fold(
        err => fail(s"Wire parser failed: ${err.message}"),
        identity
      )

      services.map(_.fullName) shouldBe List("acme.v1.ComplexService")
      val submit = services.head.methods.head
      val fields = submit.inputSchema.fields()

      val nickname = fields.find(_.name == "nickname").get
      nickname.isOptional shouldBe true
      nickname.oneofGroup shouldBe None

      val scores = fields.find(_.name == "scores").get
      scores.protoType should matchPattern { case ProtoType.MapType(ProtoType.StringType, ProtoType.Int32Type) => }

      val email = fields.find(_.name == "email").get
      val userId = fields.find(_.name == "user_id").get
      email.oneofGroup shouldBe Some("target")
      userId.oneofGroup shouldBe Some("target")

      val priority = fields.find(_.name == "priority").get
      priority.protoType should matchPattern { case _: ProtoType.EnumType => }

      val meta = fields.find(_.name == "meta").get
      meta.protoType should matchPattern { case m: ProtoType.MessageType if m.simpleName == "Meta" => }

      registry.resolveMessage(submit.schemaHandle, "acme.v1.ComplexRequest").isDefined shouldBe true
    } finally {
      Files.walk(tempDir).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
    }
  }

  test("ProtocProtoSchemaAdapter falls back to WireProtoSchemaAdapter when protoc is missing") {
    val tempDir = Files.createTempDirectory("protoform-fallback-test-")
    try {
      val protoFile = tempDir.resolve("ping.proto")
      Files.writeString(
        protoFile,
        """syntax = "proto3";
          |package ping.v1;
          |message PingReq { string msg = 1; }
          |message PingResp { string reply = 1; }
          |service PingService { rpc Ping(PingReq) returns (PingResp); }
          |""".stripMargin
      )

      val registry = new DescriptorRegistry()
      val adapter = new ProtocProtoSchemaAdapter(
        descriptorSetAdapter = new DescriptorSetSchemaAdapter(registry),
        commandRunner = _ => Left("Could not execute 'protoc'"),
        fallbackParser = Some(new WireProtoSchemaAdapter(registry)),
        locateProtoc = (_, _) => None
      )

      val services = adapter.loadProtoFiles(List(protoFile), Nil).fold(
        err => fail(s"Fallback failed: ${err.message}"),
        identity
      )
      services.map(_.fullName) shouldBe List("ping.v1.PingService")
    } finally {
      Files.walk(tempDir).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
    }
  }

  test("ProtocLocator discovers protoc binary in a nearby tools/ directory") {
    val tempDir = Files.createTempDirectory("protoform-locator-test-")
    try {
      val protoDir = Files.createDirectories(tempDir.resolve("api/v1"))
      val protoFile = protoDir.resolve("svc.proto")
      Files.writeString(protoFile, "syntax = \"proto3\";")

      val toolsDir = Files.createDirectories(tempDir.resolve("tools"))
      val isWin = System.getProperty("os.name", "").toLowerCase.contains("win")
      val fakeProtoc = toolsDir.resolve(if (isWin) "protoc.exe" else "protoc")
      Files.writeString(fakeProtoc, "stub")
      fakeProtoc.toFile.setExecutable(true)

      val located = ProtocLocator.locate(configuredPath = None, protoFiles = List(protoFile), envPath = Some(""))
      located.isDefined shouldBe true
      located.get.executable shouldBe fakeProtoc.toAbsolutePath.normalize().toString
      located.get.source shouldBe "Project"
    } finally {
      Files.walk(tempDir).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
    }
  }

  test("ProtoFileScanner scans root directories recursively while skipping VCS/build folders and Wire loads them with explicit -I root") {
    val tempDir = Files.createTempDirectory("protoform-root-scan-test-")
    try {
      val root = Files.createDirectories(tempDir.resolve("protos"))
      val commonDir = Files.createDirectories(root.resolve("common/v1"))
      val svcDir = Files.createDirectories(root.resolve("api/v1"))
      val gitDir = Files.createDirectories(root.resolve(".git"))
      val targetDir = Files.createDirectories(root.resolve("target"))

      Files.writeString(
        commonDir.resolve("types.proto"),
        """syntax = "proto3";
          |package common.v1;
          |message UserId { string value = 1; }
          |""".stripMargin
      )
      Files.writeString(
        svcDir.resolve("users.proto"),
        """syntax = "proto3";
          |package api.v1;
          |import "common/v1/types.proto";
          |message GetUserReq { common.v1.UserId id = 1; }
          |message GetUserResp { string name = 1; }
          |service UserService { rpc GetUser(GetUserReq) returns (GetUserResp); }
          |""".stripMargin
      )
      // Ignored files inside .git and target must not be scanned
      Files.writeString(gitDir.resolve("ignored.proto"), "broken proto syntax {{{")
      Files.writeString(targetDir.resolve("generated.proto"), "broken proto syntax {{{")

      val scanned = ProtoFileScanner.scanDirectory(root)
      scanned.map(_.getFileName.toString) should contain theSameElementsAs List("types.proto", "users.proto")

      val registry = new DescriptorRegistry()
      val adapter = new WireProtoSchemaAdapter(registry)
      val services = adapter.loadProtoFiles(scanned, List(root)).fold(
        err => fail(s"Root directory load failed: ${err.message}"),
        identity
      )
      services.map(_.fullName) shouldBe List("api.v1.UserService")
    } finally {
      Files.walk(tempDir).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
    }
  }
}
