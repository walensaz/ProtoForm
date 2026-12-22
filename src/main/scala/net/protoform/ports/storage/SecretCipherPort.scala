package net.protoform.ports.storage

trait SecretCipherPort {
  def encrypt(plaintext: String): String
  def decrypt(value: String): String
  def isEncrypted(value: String): Boolean
}

object SecretCipherPort {
  val NoOp: SecretCipherPort = new SecretCipherPort {
    override def encrypt(plaintext: String): String = Option(plaintext).getOrElse("")
    override def decrypt(value: String): String = Option(value).getOrElse("")
    override def isEncrypted(value: String): Boolean = false
  }
}
