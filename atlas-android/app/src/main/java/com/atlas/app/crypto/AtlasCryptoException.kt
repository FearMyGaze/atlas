package com.atlas.app.crypto

open class AtlasCryptoException(message: String) : Exception(message)

class PassphraseRequiredException : AtlasCryptoException("A passphrase is required to decrypt this file")

class CorruptEncryptedFileException(message: String) : AtlasCryptoException(message)
