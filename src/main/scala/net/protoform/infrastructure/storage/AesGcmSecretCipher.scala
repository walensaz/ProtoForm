package net.protoform.infrastructure.storage

import net.protoform.ports.storage.SecretCipherPort
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{AtomicMoveNotSupportedException, Files, Path, StandardCopyOption}
import java.security.{MessageDigest, SecureRandom}
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}
import scala.util.control.NonFatal

object AesGcmSecretCipher {
  val Prefix: String = "enc:v1:"
  private val KeyLengthBytes = 32
  private val IvLengthBytes = 12
  private val GcmTagLengthBits = 128
  private val VaultKeyFileName = ".vault.key"
  private val KeychainService = "ProtoForm-Workspace-Key"

  def forDirectory(configDir: Path): AesGcmSecretCipher = {
    new AesGcmSecretCipher(() => OsKeyringKeyProvider.loadOrCreateKey(configDir))
  }

  def withKeyBytes(keyBytes: Array[Byte]): AesGcmSecretCipher = {
    require(keyBytes != null && keyBytes.length == KeyLengthBytes, s"AES-256 key must be $KeyLengthBytes bytes")
    val copy = keyBytes.clone()
    new AesGcmSecretCipher(() => copy)
  }

  private[storage] object OsKeyringKeyProvider {
    private val logger = LoggerFactory.getLogger(getClass)
    private val secureRandom = new SecureRandom()

    def loadOrCreateKey(configDir: Path): Array[Byte] = {
      val os = System.getProperty("os.name", "").toLowerCase
      val keyFile = configDir.resolve(VaultKeyFileName)
      val accountId = accountHash(configDir)

      if (os.contains("win")) {
        loadOrCreateWindowsKey(configDir, keyFile)
      } else if (os.contains("mac")) {
        loadMacKeychainKey(accountId)
          .orElse(loadRawFileKey(keyFile))
          .getOrElse {
            val fresh = generateKey()
            if (!saveMacKeychainKey(accountId, fresh)) {
              saveRawFileKey(configDir, keyFile, fresh)
            }
            fresh
          }
      } else {
        loadLinuxKeyringKey(accountId)
          .orElse(loadRawFileKey(keyFile))
          .getOrElse {
            val fresh = generateKey()
            if (!saveLinuxKeyringKey(accountId, fresh)) {
              saveRawFileKey(configDir, keyFile, fresh)
            }
            fresh
          }
      }
    }

    private def generateKey(): Array[Byte] = {
      val bytes = new Array[Byte](KeyLengthBytes)
      secureRandom.nextBytes(bytes)
      bytes
    }

    private def accountHash(configDir: Path): String = {
      val normalized = configDir.toAbsolutePath.normalize().toString
      val digest = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8))
      digest.take(8).map(b => f"${b & 0xff}%02x").mkString
    }

    private val Base64Pattern = "^[A-Za-z0-9+/=]+$"

    private def loadOrCreateWindowsKey(configDir: Path, keyFile: Path): Array[Byte] = {
      if (Files.isRegularFile(keyFile)) {
        val raw = new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8).trim
        if (raw.startsWith("dpapi:")) {
          val protectedB64 = raw.stripPrefix("dpapi:").trim
          unprotectDpapi(protectedB64) match {
            case Some(key) if key.length == KeyLengthBytes => return key
            case _ =>
              // Never overwrite an existing DPAPI vault key on transient PowerShell/DPAPI failure.
              logger.warn("Failed to unprotect existing Windows DPAPI vault key at {}; preserving key file and using ephemeral session key.", keyFile)
              return generateKey()
          }
        } else {
          decodeRawKey(raw.stripPrefix("raw:")) match {
            case Some(key) => return key
            case None      => ()
          }
        }
      }

      val fresh = generateKey()
      protectDpapi(fresh) match {
        case Some(protectedB64) =>
          writeKeyFile(configDir, keyFile, s"dpapi:$protectedB64")
        case None =>
          saveRawFileKey(configDir, keyFile, fresh)
      }
      fresh
    }

    private def protectDpapi(keyBytes: Array[Byte]): Option[String] = {
      val b64 = Base64.getEncoder.encodeToString(keyBytes)
      val script =
        s"""Add-Type -AssemblyName System.Security; """ +
        s"""$$raw = [Convert]::FromBase64String('$b64'); """ +
        s"""$$enc = [System.Security.Cryptography.ProtectedData]::Protect($$raw, $$null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser); """ +
        s"""[Convert]::ToBase64String($$enc)"""
      runQuickCommand(Seq("powershell", "-NoProfile", "-NonInteractive", "-Command", script))
        .map(_.trim)
        .filter(s => s.nonEmpty && s.matches(Base64Pattern))
    }

    private def unprotectDpapi(protectedB64: String): Option[Array[Byte]] = {
      if (protectedB64 == null || !protectedB64.matches(Base64Pattern)) {
        return None
      }
      val script =
        s"""Add-Type -AssemblyName System.Security; """ +
        s"""$$enc = [Convert]::FromBase64String('$protectedB64'); """ +
        s"""$$raw = [System.Security.Cryptography.ProtectedData]::Unprotect($$enc, $$null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser); """ +
        s"""[Convert]::ToBase64String($$raw)"""
      runQuickCommand(Seq("powershell", "-NoProfile", "-NonInteractive", "-Command", script))
        .flatMap(out => decodeRawKey(out.trim))
    }

    private def loadMacKeychainKey(accountId: String): Option[Array[Byte]] = {
      runQuickCommand(Seq("security", "find-generic-password", "-s", KeychainService, "-a", accountId, "-w"))
        .flatMap(out => decodeRawKey(out.trim))
    }

    private def saveMacKeychainKey(accountId: String, keyBytes: Array[Byte]): Boolean = {
      val b64 = Base64.getEncoder.encodeToString(keyBytes)
      // Omit -U so we never clobber an existing keychain entry if a prior lookup failed transiently.
      runQuickCommand(Seq("security", "add-generic-password", "-s", KeychainService, "-a", accountId, "-w", b64)).isDefined
    }

    private def loadLinuxKeyringKey(accountId: String): Option[Array[Byte]] = {
      runQuickCommand(Seq("secret-tool", "lookup", "service", KeychainService, "account", accountId))
        .flatMap(out => decodeRawKey(out.trim))
    }

    private def saveLinuxKeyringKey(accountId: String, keyBytes: Array[Byte]): Boolean = {
      val b64 = Base64.getEncoder.encodeToString(keyBytes)
      runQuickCommand(
        Seq("secret-tool", "store", "--label=ProtoForm Workspace Key", "service", KeychainService, "account", accountId),
        stdinData = Some(b64)
      ).isDefined
    }

    private def loadRawFileKey(keyFile: Path): Option[Array[Byte]] = {
      if (!Files.isRegularFile(keyFile)) None
      else {
        try {
          val raw = new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8).trim
          decodeRawKey(raw.stripPrefix("raw:"))
        } catch {
          case NonFatal(_) => None
        }
      }
    }

    private def saveRawFileKey(configDir: Path, keyFile: Path, keyBytes: Array[Byte]): Unit = {
      val b64 = Base64.getEncoder.encodeToString(keyBytes)
      writeKeyFile(configDir, keyFile, s"raw:$b64")
    }

    private def writeKeyFile(configDir: Path, keyFile: Path, content: String): Unit = {
      var tempFile: Path = null
      try {
        if (!Files.exists(configDir)) {
          Files.createDirectories(configDir)
        }
        tempFile = Files.createTempFile(configDir, ".vault-key-", ".tmp")
        Files.write(tempFile, content.getBytes(StandardCharsets.UTF_8))
        try {
          Files.setPosixFilePermissions(tempFile, PosixFilePermissions.fromString("rw-------"))
        } catch {
          case _: UnsupportedOperationException => ()
          case NonFatal(_)                      => ()
        }
        try {
          Files.move(tempFile, keyFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch {
          case _: AtomicMoveNotSupportedException =>
            Files.move(tempFile, keyFile, StandardCopyOption.REPLACE_EXISTING)
        }
        tempFile = null
      } catch {
        case NonFatal(e) =>
          if (tempFile != null) {
            try { Files.deleteIfExists(tempFile) } catch { case NonFatal(_) => () }
          }
          logger.warn("Could not persist vault key file {}: {}", keyFile, e.getMessage)
      }
    }

    private def decodeRawKey(b64: String): Option[Array[Byte]] = {
      try {
        val bytes = Base64.getDecoder.decode(b64)
        if (bytes.length == KeyLengthBytes) Some(bytes) else None
      } catch {
        case NonFatal(_) => None
      }
    }

    private def runQuickCommand(cmd: Seq[String], stdinData: Option[String] = None): Option[String] = {
      try {
        val pb = new ProcessBuilder(cmd: _*)
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        val proc = pb.start()
        stdinData.foreach { data =>
          val os = proc.getOutputStream
          try {
            os.write(data.getBytes(StandardCharsets.UTF_8))
            os.flush()
          } finally {
            os.close()
          }
        }
        val finished = proc.waitFor(12, TimeUnit.SECONDS)
        if (!finished) {
          proc.destroyForcibly()
          None
        } else if (proc.exitValue() == 0) {
          val bytes = proc.getInputStream.readAllBytes()
          Some(new String(bytes, StandardCharsets.UTF_8))
        } else {
          None
        }
      } catch {
        case NonFatal(_) => None
      }
    }
  }
}

class AesGcmSecretCipher(keyLoader: () => Array[Byte]) extends SecretCipherPort {
  import AesGcmSecretCipher._

  private val logger = LoggerFactory.getLogger(getClass)
  private val secureRandom = new SecureRandom()

  // Lazily resolve & cache the 256-bit key once per session so OS keychain/DPAPI is touched at most once.
  private lazy val secretKey: SecretKeySpec = new SecretKeySpec(keyLoader(), "AES")

  override def isEncrypted(value: String): Boolean = {
    value != null && value.startsWith(Prefix)
  }

  override def encrypt(plaintext: String): String = {
    if (plaintext == null || plaintext.isEmpty) {
      ""
    } else if (isEncrypted(plaintext)) {
      plaintext
    } else {
      val iv = new Array[Byte](IvLengthBytes)
      secureRandom.nextBytes(iv)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GcmTagLengthBits, iv))
      val ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8))
      val ivB64 = Base64.getEncoder.encodeToString(iv)
      val ctB64 = Base64.getEncoder.encodeToString(ciphertext)
      s"$Prefix$ivB64:$ctB64"
    }
  }

  override def decrypt(value: String): String = {
    if (value == null || value.isEmpty) {
      ""
    } else if (!isEncrypted(value)) {
      value
    } else {
      try {
        val body = value.stripPrefix(Prefix)
        val sep = body.indexOf(':')
        if (sep <= 0 || sep >= body.length - 1) {
          logger.warn("Malformed encrypted secret entry; returning empty value.")
          ""
        } else {
          val iv = Base64.getDecoder.decode(body.substring(0, sep))
          val ciphertext = Base64.getDecoder.decode(body.substring(sep + 1))
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GcmTagLengthBits, iv))
          val plainBytes = cipher.doFinal(ciphertext)
          new String(plainBytes, StandardCharsets.UTF_8)
        }
      } catch {
        case NonFatal(e) =>
          logger.warn("Failed to decrypt stored secret ({}); returning empty value.", e.getClass.getSimpleName)
          ""
      }
    }
  }
}
