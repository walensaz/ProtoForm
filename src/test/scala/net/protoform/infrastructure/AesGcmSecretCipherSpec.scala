package net.protoform.infrastructure.storage

import net.protoform.core.auth.{AuthPreset, AuthProfile, MetadataHeader}
import net.protoform.core.workspace._
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files

class AesGcmSecretCipherSpec extends AnyFunSuite with Matchers {

  private def fixedCipher(): AesGcmSecretCipher = {
    val key = Array.tabulate[Byte](32)(i => (i + 7).toByte)
    AesGcmSecretCipher.withKeyBytes(key)
  }

  test("encrypt and decrypt round-trip with unique IVs and idempotent re-encryption") {
    val cipher = fixedCipher()
    val secret = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.super-secret-token"

    val enc1 = cipher.encrypt(secret)
    val enc2 = cipher.encrypt(secret)

    cipher.isEncrypted(enc1) shouldBe true
    enc1 should startWith(AesGcmSecretCipher.Prefix)
    enc1 should not include secret
    enc1 should not be enc2 // fresh random IV each call

    cipher.decrypt(enc1) shouldBe secret
    cipher.decrypt(enc2) shouldBe secret
    cipher.encrypt(enc1) shouldBe enc1 // idempotent
  }

  test("decrypt passes legacy plaintext through unchanged and handles tampered ciphertext safely") {
    val cipher = fixedCipher()

    cipher.decrypt("legacy-plaintext-token") shouldBe "legacy-plaintext-token"
    cipher.decrypt("") shouldBe ""

    val enc = cipher.encrypt("sensitive-value")
    val tampered = enc.dropRight(4) + "AAAA"
    cipher.decrypt(tampered) shouldBe ""
  }

  test("LocalJsonWorkspaceRepository encrypts secrets on disk, migrates legacy plaintext, and redacts project export") {
    val tempDir = Files.createTempDirectory("protoform-vault-test-")
    try {
      val cipher = fixedCipher()
      val repo = new LocalJsonWorkspaceRepository(tempDir, cipher)

      val profile = AuthProfile(
        id = "p1",
        name = "Prod Bearer",
        preset = AuthPreset.BearerToken("prod-bearer-xyz-999"),
        customHeaders = List(
          MetadataHeader("x-api-key", "api-key-secret-123"),
          MetadataHeader("x-trace-id", "public-trace-42")
        ),
        isGlobal = true
      )
      val env = EnvironmentConfig(
        id = "e1",
        name = "prod",
        endpoint = "api.prod:443",
        useTls = true,
        variables = Map("host" -> "api.prod", "api_secret" -> "env-super-secret-777"),
        secretVariableKeys = Set("api_secret")
      )
      val project = WorkspaceProject(
        id = "default",
        name = "Default",
        environments = List(env),
        sessionAuthPresetType = "BasicAuth",
        sessionAuthPresetData = Map("username" -> "alice", "password" -> "basic-pass-555")
      )
      val data = WorkspaceData(
        projects = List(project),
        activeProjectId = "default",
        globalAuthProfiles = List(profile)
      )

      repo.saveWorkspace(data) shouldBe Right(())

      val rawDiskJson = new String(Files.readAllBytes(repo.configFile), StandardCharsets.UTF_8)
      rawDiskJson should not include "prod-bearer-xyz-999"
      rawDiskJson should not include "api-key-secret-123"
      rawDiskJson should not include "env-super-secret-777"
      rawDiskJson should not include "basic-pass-555"
      rawDiskJson should include("enc:v1:")
      rawDiskJson should include("public-trace-42")
      rawDiskJson should include("api.prod")

      val reloaded = repo.loadWorkspace().fold(e => fail(e.message), identity)
      val reloadedProfile = reloaded.globalAuthProfiles.head
      reloadedProfile.preset shouldBe AuthPreset.BearerToken("prod-bearer-xyz-999")
      reloadedProfile.customHeaders.find(_.key == "x-api-key").map(_.value) shouldBe Some("api-key-secret-123")
      reloadedProfile.customHeaders.find(_.key == "x-trace-id").map(_.value) shouldBe Some("public-trace-42")
      reloaded.activeProject.environments.head.variables("api_secret") shouldBe "env-super-secret-777"
      reloaded.activeProject.environments.head.secretVariableKeys shouldBe Set("api_secret")
      reloaded.activeProject.sessionAuthPresetData("password") shouldBe "basic-pass-555"

      // Project bundle export redacts secrets by default
      val redactedExport = repo.exportProjectBundleJson(ProjectExportBundle(project, List(profile)))
      redactedExport should not include "prod-bearer-xyz-999"
      redactedExport should not include "api-key-secret-123"
      redactedExport should not include "env-super-secret-777"
      redactedExport should not include "basic-pass-555"
      redactedExport should not include "enc:v1:"
      redactedExport should include("public-trace-42")
      redactedExport should include("api.prod")
      // Full workspace export also redacts secrets by default
      val redactedWsExport = repo.exportWorkspaceJson(data)
      redactedWsExport should not include "prod-bearer-xyz-999"
      redactedWsExport should not include "api-key-secret-123"
      redactedWsExport should not include "env-super-secret-777"
      redactedWsExport should not include "basic-pass-555"
      redactedWsExport should not include "enc:v1:"

      // Legacy plaintext workspace.json loads transparently and migrates to enc:v1: on save
      val legacyJson =
        """{
          |  "settings": { "theme": "ProtoForm Carbon" },
          |  "activeProjectId": "default",
          |  "projects": [{
          |    "id": "default",
          |    "name": "Default",
          |    "sessionAuthPresetType": "BearerToken",
          |    "sessionAuthPresetData": { "token": "legacy-plain-bearer-42" },
          |    "environments": [{
          |      "id": "e-leg",
          |      "name": "legacy",
          |      "variables": { "api_token": "legacy-env-secret-99" },
          |      "secretVariableKeys": ["api_token"]
          |    }]
          |  }]
          |}""".stripMargin
      Files.write(repo.configFile, legacyJson.getBytes(StandardCharsets.UTF_8))
      val migrated = repo.loadWorkspace().fold(e => fail(e.message), identity)
      migrated.activeProject.sessionAuthPresetData("token") shouldBe "legacy-plain-bearer-42"
      migrated.activeProject.environments.head.variables("api_token") shouldBe "legacy-env-secret-99"

      repo.saveWorkspace(migrated) shouldBe Right(())
      val migratedDisk = new String(Files.readAllBytes(repo.configFile), StandardCharsets.UTF_8)
      migratedDisk should not include "legacy-plain-bearer-42"
      migratedDisk should not include "legacy-env-secret-99"
      migratedDisk should include("enc:v1:")
    } finally {
      Files.walk(tempDir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists)
    }
  }
}
