package com.atlas.app.crypto

import com.atlas.app.tr

import com.atlas.app.R

open class AtlasCryptoException(message: String) : Exception(message)

class PassphraseRequiredException : AtlasCryptoException(tr(R.string.atlas_a_passphrase_is_required_to_decrypt_this_83070f1b))

class CorruptEncryptedFileException(message: String) : AtlasCryptoException(message)
