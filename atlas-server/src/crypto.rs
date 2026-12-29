use aes::cipher::{generic_array::GenericArray, BlockEncrypt};
use aes::Aes256;
use anyhow::{anyhow, bail, Result};
use argon2::{Algorithm, Argon2, Params, Version};
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use hmac::{Hmac, Mac};
use rand::{rngs::OsRng, RngCore};
use sha2::Sha256;
use std::io::{Read, Write};

use crate::config::Config;

type HmacSha256 = Hmac<Sha256>;

#[allow(dead_code)]
pub const KEY_LEN: usize = 32;
pub const SALT_LEN: usize = 16;
pub const CHUNK_SIZE: usize = 1 << 20; // 1 MiB
#[allow(dead_code)]
pub const HMAC_KEY_LEN: usize = 32;
pub const TOTAL_KEY_LEN: usize = 64; // 64 bytes from Argon2id (v2 uses the first 32)

/// Magic prefix for the v2 XChaCha20-Poly1305 format. The legacy format starts
/// with 16 random salt bytes, so an 8-byte magic makes accidental collisions
/// negligible while remaining easy to detect.
pub const V2_MAGIC: &[u8; 8] = b"ATLAS2\0\0";
pub const V2_VERSION: u8 = 2;
pub const V2_HEADER_LEN: usize = 64;
pub const TAG_LEN: usize = 16;
pub const NONCE_PREFIX_LEN: usize = 16;
const V2_RESERVED_START: usize = 10;
const V2_SALT_START: usize = 12;
const V2_NONCE_PREFIX_START: usize = 28;
const V2_PLAINTEXT_SIZE_START: usize = 44;
const V2_CHUNK_COUNT_START: usize = 52;

/// Crypter handles authenticated encryption with XChaCha20-Poly1305 AEAD.
/// Keys are derived via Argon2id from a password and salt. The legacy
/// AES-256-CTR + HMAC-SHA256 format remains decryptable for compatibility.
#[derive(Debug, Clone)]
pub struct Crypter {
    memory: u32,
    time: u32,
    threads: u32,
    disabled: bool,
}

impl Crypter {
    pub fn new(cfg: &Config) -> Result<Self> {
        Ok(Self {
            memory: cfg.argon2_memory,
            time: cfg.argon2_time,
            threads: cfg.argon2_threads,
            disabled: cfg.disable_encryption,
        })
    }

    /// Generates a random salt for key derivation.
    pub fn generate_salt(&self) -> Result<Vec<u8>> {
        if self.disabled {
            return Ok(b"disabled-salt-000".to_vec());
        }
        let mut salt = vec![0u8; SALT_LEN];
        OsRng.fill_bytes(&mut salt);
        Ok(salt)
    }

    /// Derives 64 bytes from passphrase + salt via Argon2id.
    /// The v2 AEAD format uses the first 32 bytes as the XChaCha20-Poly1305 key.
    /// The legacy format uses bytes 0..32 as AES-CTR key and 32..64 as HMAC key.
    pub fn derive_key(&self, password: &str, salt: &[u8]) -> Result<Vec<u8>> {
        if self.disabled {
            return Ok(vec![0x42; TOTAL_KEY_LEN]);
        }
        if salt.len() != SALT_LEN {
            bail!("salt must be {} bytes", SALT_LEN);
        }
        let params = Params::new(self.memory, self.time, self.threads, Some(TOTAL_KEY_LEN))
            .map_err(|e| anyhow!("argon2 params: {e}"))?;
        let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
        let mut key = vec![0u8; TOTAL_KEY_LEN];
        argon2
            .hash_password_into(password.as_bytes(), salt, &mut key)
            .map_err(|e| anyhow!("argon2 derive key: {e}"))?;
        Ok(key)
    }
}

fn ctr_key(key: &[u8]) -> Result<&[u8]> {
    if key.len() < TOTAL_KEY_LEN {
        bail!("key must be {} bytes", TOTAL_KEY_LEN);
    }
    Ok(&key[..32])
}

fn hmac_key(key: &[u8]) -> Result<&[u8]> {
    if key.len() < TOTAL_KEY_LEN {
        bail!("key must be {} bytes", TOTAL_KEY_LEN);
    }
    Ok(&key[32..64])
}

fn aead_key(key: &[u8]) -> Result<&[u8]> {
    if key.len() < KEY_LEN {
        bail!("key must be at least {} bytes", KEY_LEN);
    }
    Ok(&key[..KEY_LEN])
}

/// Returns the number of 1MiB chunks for a given plaintext size.
pub fn chunk_count(size: i64) -> usize {
    if size <= 0 {
        0
    } else {
        ((size + CHUNK_SIZE as i64 - 1) / CHUNK_SIZE as i64) as usize
    }
}

/// Returns true if `data` begins with the v2 AEAD magic prefix.
pub fn is_v2(data: &[u8]) -> bool {
    data.len() >= V2_MAGIC.len() && &data[..V2_MAGIC.len()] == V2_MAGIC
}

/// Constructs the 24-byte XChaCha20-Poly1305 nonce for a chunk.
fn v2_nonce(prefix: &[u8; NONCE_PREFIX_LEN], chunk_index: usize) -> [u8; 24] {
    let mut nonce = [0u8; 24];
    nonce[..NONCE_PREFIX_LEN].copy_from_slice(prefix);
    nonce[NONCE_PREFIX_LEN..].copy_from_slice(&(chunk_index as u64).to_be_bytes());
    nonce
}

/// Additional authenticated data binds the complete header and chunk index.
fn v2_aad(header: &[u8], chunk_index: usize) -> Vec<u8> {
    let mut aad = Vec::with_capacity(V2_HEADER_LEN + 8);
    aad.extend_from_slice(header);
    aad.extend_from_slice(&(chunk_index as u64).to_be_bytes());
    aad
}

/// Returns the plaintext length for chunk `chunk_index` in the v2 format.
fn v2_chunk_plain_len(
    plaintext_size: u64,
    chunk_count: usize,
    chunk_index: usize,
) -> Result<usize> {
    if chunk_count == 0 || chunk_index >= chunk_count {
        bail!("invalid chunk index {}", chunk_index);
    }
    if chunk_index + 1 == chunk_count {
        let full_chunks = (chunk_count - 1) as u64;
        let prefix_len = full_chunks
            .checked_mul(CHUNK_SIZE as u64)
            .ok_or_else(|| anyhow!("invalid plaintext size"))?;
        if prefix_len > plaintext_size {
            bail!("invalid plaintext size for chunk count");
        }
        let len = plaintext_size - prefix_len;
        if len > CHUNK_SIZE as u64 {
            bail!("invalid final chunk size");
        }
        Ok(len as usize)
    } else {
        Ok(CHUNK_SIZE)
    }
}

/// Encrypts/decrypts a single legacy AES-CTR chunk at the given chunk index.
fn encrypt_chunk(data: &[u8], ct_key: &[u8], counter_start: u64, chunk_index: usize) -> Vec<u8> {
    let cipher = Aes256::new(GenericArray::from_slice(ct_key));
    let global_block_offset = chunk_index as u64 * (CHUNK_SIZE as u64 / 16);
    let mut out = vec![0u8; data.len()];

    for i in (0..data.len()).step_by(16) {
        let end = (i + 16).min(data.len());
        let block_count = counter_start + global_block_offset + (i / 16) as u64;
        let mut counter = [0u8; 16];
        counter[8..16].copy_from_slice(&block_count.to_be_bytes());
        let mut block = GenericArray::clone_from_slice(&counter);
        cipher.encrypt_block(&mut block);
        for j in i..end {
            out[j] = data[j] ^ block[j - i];
        }
    }
    out
}

/// Computes legacy HMAC-SHA256 of chunk_index (4 bytes LE) || ciphertext.
#[allow(dead_code)]
fn compute_chunk_mac(hmac_key: &[u8], chunk_index: usize, ciphertext: &[u8]) -> Vec<u8> {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(hmac_key).expect("HMAC accepts any key size");
    mac.update(&(chunk_index as u32).to_le_bytes());
    mac.update(ciphertext);
    mac.finalize().into_bytes().to_vec()
}

/// Computes legacy HMAC-SHA256 of all chunk MACs concatenated, prefixed with "meta".
#[allow(dead_code)]
fn compute_meta_mac(hmac_key: &[u8], chunk_macs: &[Vec<u8>]) -> Vec<u8> {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(hmac_key).expect("HMAC accepts any key size");
    mac.update(b"meta");
    for cm in chunk_macs {
        mac.update(cm);
    }
    mac.finalize().into_bytes().to_vec()
}

/// Returns the size of the legacy encryption header for a given chunk count.
#[allow(dead_code)]
pub fn header_size(chunk_count: usize) -> i64 {
    (60 + chunk_count * 32) as i64
}

/// Returns the fixed size of the v2 AEAD header.
pub fn v2_header_size() -> i64 {
    V2_HEADER_LEN as i64
}

impl Crypter {
    /// Encrypts plaintext with XChaCha20-Poly1305 chunked AEAD.
    ///
    /// Returns:
    /// `magic(8) || version(1) || flags(1) || reserved(2) || salt(16) ||
    /// nonce_prefix(16) || plaintext_size(8 BE) || chunk_count(4 BE) || reserved(8) ||
    /// chunk_ciphertexts_with_tags`
    ///
    /// Each 1MiB chunk is independently authenticated with the header and chunk
    /// index as AAD, so the client can seek and decrypt individual chunks while
    /// still detecting reordering/truncation/tampering.
    pub fn encrypt(&self, plaintext: &[u8], key: &[u8], salt: &[u8]) -> Result<Vec<u8>> {
        if self.disabled {
            return Ok(plaintext.to_vec());
        }
        if salt.len() != SALT_LEN {
            bail!("salt must be {} bytes", SALT_LEN);
        }
        let key = aead_key(key)?;
        let size = plaintext.len() as u64;
        let mut count = chunk_count(plaintext.len() as i64);
        if count == 0 {
            count = 1;
        }
        if count > u32::MAX as usize {
            bail!("too many chunks");
        }

        let mut nonce_prefix = [0u8; NONCE_PREFIX_LEN];
        OsRng.fill_bytes(&mut nonce_prefix);

        let mut header = vec![0u8; V2_HEADER_LEN];
        header[..V2_MAGIC.len()].copy_from_slice(V2_MAGIC);
        header[V2_MAGIC.len()] = V2_VERSION;
        header[V2_MAGIC.len() + 1] = 0; // flags
        header[V2_RESERVED_START..V2_RESERVED_START + 2].copy_from_slice(&[0, 0]);
        header[V2_SALT_START..V2_SALT_START + SALT_LEN].copy_from_slice(salt);
        header[V2_NONCE_PREFIX_START..V2_NONCE_PREFIX_START + NONCE_PREFIX_LEN]
            .copy_from_slice(&nonce_prefix);
        header[V2_PLAINTEXT_SIZE_START..V2_PLAINTEXT_SIZE_START + 8]
            .copy_from_slice(&size.to_be_bytes());
        header[V2_CHUNK_COUNT_START..V2_CHUNK_COUNT_START + 4]
            .copy_from_slice(&(count as u32).to_be_bytes());

        let cipher = XChaCha20Poly1305::new_from_slice(key)
            .map_err(|_| anyhow!("invalid XChaCha20-Poly1305 key"))?;

        let capacity = V2_HEADER_LEN
            .checked_add(plaintext.len())
            .and_then(|n| n.checked_add(count.checked_mul(TAG_LEN)?))
            .ok_or_else(|| anyhow!("encrypted output too large"))?;
        let mut out = Vec::with_capacity(capacity);
        out.extend_from_slice(&header);

        let mut offset = 0usize;
        for i in 0..count {
            let chunk_len = v2_chunk_plain_len(size, count, i)?;
            let chunk_plain = &plaintext[offset..offset + chunk_len];
            let nonce = v2_nonce(&nonce_prefix, i);
            let aad = v2_aad(&header, i);
            let chunk_ct = cipher
                .encrypt(
                    XNonce::from_slice(&nonce),
                    Payload {
                        msg: chunk_plain,
                        aad: &aad,
                    },
                )
                .map_err(|_| anyhow!("chunk {}: encryption failed", i))?;
            if chunk_ct.len() != chunk_len + TAG_LEN {
                bail!("chunk {}: unexpected encrypted size", i);
            }
            out.extend_from_slice(&chunk_ct);
            offset += chunk_len;
        }
        Ok(out)
    }

    /// Encrypts data from a reader into a writer using the same v2 streaming
    /// format as [`Crypter::encrypt`], without buffering the whole plaintext
    /// or ciphertext in memory.
    pub fn encrypt_stream<R: Read, W: Write>(
        &self,
        mut reader: R,
        mut writer: W,
        plaintext_size: u64,
        key: &[u8],
        salt: &[u8],
    ) -> Result<usize> {
        if self.disabled {
            std::io::copy(&mut reader, &mut writer).map_err(|e| anyhow!("copy stream: {e}"))?;
            return Ok(0);
        }
        if salt.len() != SALT_LEN {
            bail!("salt must be {} bytes", SALT_LEN);
        }
        if plaintext_size > i64::MAX as u64 {
            bail!("plaintext too large");
        }
        let key = aead_key(key)?;
        let mut count = chunk_count(plaintext_size as i64);
        if count == 0 {
            count = 1;
        }
        if count > u32::MAX as usize {
            bail!("too many chunks");
        }

        let mut nonce_prefix = [0u8; NONCE_PREFIX_LEN];
        OsRng.fill_bytes(&mut nonce_prefix);

        let mut header = vec![0u8; V2_HEADER_LEN];
        header[..V2_MAGIC.len()].copy_from_slice(V2_MAGIC);
        header[V2_MAGIC.len()] = V2_VERSION;
        header[V2_MAGIC.len() + 1] = 0;
        header[V2_RESERVED_START..V2_RESERVED_START + 2].copy_from_slice(&[0, 0]);
        header[V2_SALT_START..V2_SALT_START + SALT_LEN].copy_from_slice(salt);
        header[V2_NONCE_PREFIX_START..V2_NONCE_PREFIX_START + NONCE_PREFIX_LEN]
            .copy_from_slice(&nonce_prefix);
        header[V2_PLAINTEXT_SIZE_START..V2_PLAINTEXT_SIZE_START + 8]
            .copy_from_slice(&plaintext_size.to_be_bytes());
        header[V2_CHUNK_COUNT_START..V2_CHUNK_COUNT_START + 4]
            .copy_from_slice(&(count as u32).to_be_bytes());

        let cipher = XChaCha20Poly1305::new_from_slice(key)
            .map_err(|_| anyhow!("invalid XChaCha20-Poly1305 key"))?;

        writer
            .write_all(&header)
            .map_err(|e| anyhow!("write v2 header: {e}"))?;

        for i in 0..count {
            let chunk_len = v2_chunk_plain_len(plaintext_size, count, i)?;
            let mut chunk_plain = vec![0u8; chunk_len];
            reader
                .read_exact(&mut chunk_plain)
                .map_err(|e| anyhow!("chunk {}: read plaintext: {}", i, e))?;
            let nonce = v2_nonce(&nonce_prefix, i);
            let aad = v2_aad(&header, i);
            let chunk_ct = cipher
                .encrypt(
                    XNonce::from_slice(&nonce),
                    Payload {
                        msg: &chunk_plain,
                        aad: &aad,
                    },
                )
                .map_err(|_| anyhow!("chunk {}: encryption failed", i))?;
            if chunk_ct.len() != chunk_len + TAG_LEN {
                bail!("chunk {}: unexpected encrypted size", i);
            }
            writer
                .write_all(&chunk_ct)
                .map_err(|e| anyhow!("chunk {}: write ciphertext: {}", i, e))?;
        }

        let mut extra = [0u8; 1];
        if reader
            .read(&mut extra)
            .map_err(|e| anyhow!("check plaintext eof: {e}"))?
            != 0
        {
            bail!("source data is larger than declared plaintext size");
        }
        writer
            .flush()
            .map_err(|e| anyhow!("flush ciphertext: {}", e))?;
        Ok(count)
    }

    /// Decrypts v2 XChaCha20-Poly1305 data.
    fn decrypt_v2(&self, data: &[u8], key: &[u8]) -> Result<Vec<u8>> {
        let info = parse_v2_header(data)?;
        let key = aead_key(key)?;
        let cipher = XChaCha20Poly1305::new_from_slice(key)
            .map_err(|_| anyhow!("invalid XChaCha20-Poly1305 key"))?;
        let header = &data[..V2_HEADER_LEN];

        let mut plaintext = Vec::with_capacity(info.plaintext_size as usize);
        let mut offset = V2_HEADER_LEN;
        for i in 0..info.chunk_count {
            let chunk_len = v2_chunk_plain_len(info.plaintext_size, info.chunk_count, i)?;
            let ct_len = chunk_len + TAG_LEN;
            if offset + ct_len > data.len() {
                bail!("chunk {}: encrypted data truncated", i);
            }
            let chunk_ct = &data[offset..offset + ct_len];
            let nonce = v2_nonce(&info.nonce_prefix, i);
            let aad = v2_aad(header, i);
            let chunk_plain = cipher
                .decrypt(
                    XNonce::from_slice(&nonce),
                    Payload {
                        msg: chunk_ct,
                        aad: &aad,
                    },
                )
                .map_err(|_| anyhow!("chunk {}: integrity check failed", i))?;
            if chunk_plain.len() != chunk_len {
                bail!("chunk {}: unexpected plaintext size", i);
            }
            plaintext.extend_from_slice(&chunk_plain);
            offset += ct_len;
        }
        if offset != data.len() {
            bail!("trailing encrypted data");
        }
        if plaintext.len() as u64 != info.plaintext_size {
            bail!("plaintext size mismatch");
        }
        Ok(plaintext)
    }

    /// Decrypts the legacy AES-256-CTR + HMAC-SHA256 format.
    fn decrypt_legacy(&self, data: &[u8], key: &[u8]) -> Result<Vec<u8>> {
        let info = parse_header(data)?;
        let ct_key = ctr_key(key)?;
        let hmac_key = hmac_key(key)?;
        let ciphertext = &data[info.ciphertext_start as usize..];

        let mut offset: i64 = 0;
        for (i, expected_mac) in info.chunk_macs.iter().enumerate() {
            let remaining = ciphertext.len() as i64 - offset;
            let chunk_size = CHUNK_SIZE.min(remaining.max(0) as usize);
            let chunk_ct = &ciphertext[offset as usize..offset as usize + chunk_size];
            let mut mac =
                <HmacSha256 as Mac>::new_from_slice(hmac_key).expect("HMAC accepts any key size");
            mac.update(&(i as u32).to_le_bytes());
            mac.update(chunk_ct);
            if mac.verify_slice(expected_mac).is_err() {
                bail!("chunk {}: integrity check failed", i);
            }
            offset += chunk_size as i64;
        }

        let mut meta =
            <HmacSha256 as Mac>::new_from_slice(hmac_key).expect("HMAC accepts any key size");
        meta.update(b"meta");
        for cm in &info.chunk_macs {
            meta.update(cm);
        }
        if meta.verify_slice(&info.meta_mac).is_err() {
            bail!("meta MAC: integrity check failed");
        }

        let mut plaintext = Vec::with_capacity(ciphertext.len());
        let mut offset: i64 = 0;
        for i in 0..info.chunk_count {
            let remaining = ciphertext.len() as i64 - offset;
            let chunk_size = CHUNK_SIZE.min(remaining.max(0) as usize);
            let chunk_ct = &ciphertext[offset as usize..offset as usize + chunk_size];
            plaintext.extend_from_slice(&encrypt_chunk(chunk_ct, ct_key, info.counter_start, i));
            offset += chunk_size as i64;
        }
        Ok(plaintext)
    }

    /// Decrypts full file data (v2 AEAD or legacy AES-CTR/HMAC) and returns plaintext.
    #[allow(dead_code)]
    pub fn decrypt(&self, data: &[u8], key: &[u8]) -> Result<Vec<u8>> {
        if self.disabled {
            return Ok(data.to_vec());
        }
        if is_v2(data) {
            self.decrypt_v2(data, key)
        } else {
            self.decrypt_legacy(data, key)
        }
    }

    /// Encrypts plaintext and returns the result as a hex string.
    #[allow(dead_code)]
    pub fn encrypt_hex(&self, plaintext: &[u8], key: &[u8], salt: &[u8]) -> Result<String> {
        Ok(hex::encode(self.encrypt(plaintext, key, salt)?))
    }

    /// Decodes hex data and decrypts it.
    #[allow(dead_code)]
    pub fn decrypt_hex(&self, data: &str, key: &[u8]) -> Result<Vec<u8>> {
        let raw = hex::decode(data).map_err(|e| anyhow!("hex decode: {e}"))?;
        self.decrypt(&raw, key)
    }
}

/// Parsed header info from a legacy AES-CTR/HMAC encrypted file.
#[allow(dead_code)]
#[derive(Debug, Clone)]
pub struct EncryptedInfo {
    pub salt: Vec<u8>,
    pub counter_start: u64,
    pub meta_mac: Vec<u8>,
    pub chunk_count: usize,
    pub chunk_macs: Vec<Vec<u8>>,
    pub plaintext_size: i64,
    pub header_size: i64,
    pub total_enc_size: i64,
    pub ciphertext_start: i64,
}

/// Parses a legacy encryption header from the beginning of an encrypted file.
#[allow(dead_code)]
pub fn parse_header(data: &[u8]) -> Result<EncryptedInfo> {
    if data.len() < 60 {
        bail!("data too short for header: {}", data.len());
    }
    let salt = data[..16].to_vec();
    let counter_start = u64::from_be_bytes(data[16..24].try_into().unwrap());
    let meta_mac = data[24..56].to_vec();
    let chunk_count = u32::from_be_bytes(data[56..60].try_into().unwrap()) as usize;

    if chunk_count < 1 {
        bail!("invalid chunk count: {}", chunk_count);
    }
    let mac_offset = 60usize;
    let mac_total = chunk_count
        .checked_mul(32)
        .ok_or_else(|| anyhow!("invalid chunk count: {}", chunk_count))?;
    if data.len() < mac_offset + mac_total {
        bail!(
            "data too short for chunk MACs: {} < {}",
            data.len(),
            mac_offset + mac_total
        );
    }

    let mut chunk_macs = Vec::with_capacity(chunk_count);
    for i in 0..chunk_count {
        let start = mac_offset + i * 32;
        chunk_macs.push(data[start..start + 32].to_vec());
    }

    let header_size = (mac_offset + mac_total) as i64;
    let ciphertext_start = header_size;
    let ciphertext_len = data.len() as i64 - ciphertext_start;

    Ok(EncryptedInfo {
        salt,
        counter_start,
        meta_mac,
        chunk_count,
        chunk_macs,
        plaintext_size: ciphertext_len,
        header_size,
        total_enc_size: data.len() as i64,
        ciphertext_start,
    })
}

/// Parsed header info from a v2 XChaCha20-Poly1305 encrypted file.
#[derive(Debug, Clone)]
pub struct EncryptedInfoV2 {
    pub salt: Vec<u8>,
    pub nonce_prefix: [u8; NONCE_PREFIX_LEN],
    pub plaintext_size: u64,
    pub chunk_count: usize,
    pub header_size: usize,
    pub total_enc_size: u64,
}

/// Parses and validates the v2 AEAD header.
pub fn parse_v2_header(data: &[u8]) -> Result<EncryptedInfoV2> {
    if data.len() < V2_HEADER_LEN {
        bail!("data too short for v2 header: {}", data.len());
    }
    if &data[..V2_MAGIC.len()] != V2_MAGIC {
        bail!("invalid v2 magic");
    }
    let version = data[V2_MAGIC.len()];
    if version != V2_VERSION {
        bail!("unsupported encryption version: {}", version);
    }
    if data[V2_MAGIC.len() + 1] != 0 {
        bail!("unsupported v2 flags");
    }
    let salt = data[V2_SALT_START..V2_SALT_START + SALT_LEN].to_vec();
    let mut nonce_prefix = [0u8; NONCE_PREFIX_LEN];
    nonce_prefix
        .copy_from_slice(&data[V2_NONCE_PREFIX_START..V2_NONCE_PREFIX_START + NONCE_PREFIX_LEN]);
    let plaintext_size =
        u64::from_be_bytes(data[V2_PLAINTEXT_SIZE_START..V2_PLAINTEXT_SIZE_START + 8].try_into()?);
    let chunks =
        u32::from_be_bytes(data[V2_CHUNK_COUNT_START..V2_CHUNK_COUNT_START + 4].try_into()?)
            as usize;
    if chunks < 1 {
        bail!("invalid chunk count: {}", chunks);
    }
    if plaintext_size > i64::MAX as u64 {
        bail!("plaintext size too large");
    }
    let expected_chunks = chunk_count(plaintext_size as i64).max(1);
    if chunks != expected_chunks {
        bail!(
            "chunk count {} does not match plaintext size {}",
            chunks,
            plaintext_size
        );
    }
    let expected_len = (V2_HEADER_LEN as u64)
        .checked_add(plaintext_size)
        .and_then(|n| n.checked_add((chunks as u64).checked_mul(TAG_LEN as u64)?))
        .ok_or_else(|| anyhow!("encrypted size overflow"))?;
    if data.len() as u64 != expected_len {
        bail!(
            "encrypted size mismatch: got {}, expected {}",
            data.len(),
            expected_len
        );
    }
    Ok(EncryptedInfoV2 {
        salt,
        nonce_prefix,
        plaintext_size,
        chunk_count: chunks,
        header_size: V2_HEADER_LEN,
        total_enc_size: expected_len,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use sha2::{Digest, Sha256};

    fn test_crypter() -> Crypter {
        Crypter {
            memory: 32768,
            time: 2,
            threads: 4,
            disabled: false,
        }
    }

    fn disabled_crypter() -> Crypter {
        Crypter {
            memory: 32768,
            time: 2,
            threads: 4,
            disabled: true,
        }
    }

    #[test]
    fn argon2id_key_matches_go() {
        let c = test_crypter();
        let meta: serde_json::Value =
            serde_json::from_str(include_str!("../tests/fixtures/go_encrypted.json")).unwrap();
        let passphrase = meta["passphrase"].as_str().unwrap();
        let salt = hex::decode(meta["salt"].as_str().unwrap()).unwrap();
        let key = c.derive_key(passphrase, &salt).unwrap();
        assert_eq!(hex::encode(&key), meta["key"].as_str().unwrap());
    }

    #[test]
    fn decrypts_legacy_go_generated_fixture() {
        let c = test_crypter();
        let meta: serde_json::Value =
            serde_json::from_str(include_str!("../tests/fixtures/go_encrypted.json")).unwrap();
        let passphrase = meta["passphrase"].as_str().unwrap();
        let salt = hex::decode(meta["salt"].as_str().unwrap()).unwrap();
        let key = c.derive_key(passphrase, &salt).unwrap();
        let encrypted = include_bytes!("../tests/fixtures/go_encrypted.bin");
        assert!(!is_v2(encrypted));
        let plain = c.decrypt(encrypted, &key).unwrap();

        assert_eq!(plain.len() as i64, meta["plaintext_size"].as_i64().unwrap());
        let mut hasher = Sha256::new();
        hasher.update(&plain);
        assert_eq!(
            hex::encode(hasher.finalize()),
            meta["plaintext_sha256"].as_str().unwrap()
        );
        for (i, b) in plain.iter().enumerate() {
            assert_eq!(*b, ((i * 31 + 7) % 251) as u8);
        }
    }

    #[test]
    fn parses_header_from_fixture() {
        let encrypted = include_bytes!("../tests/fixtures/go_encrypted.bin");
        let info = parse_header(encrypted).unwrap();
        assert_eq!(info.salt.len(), 16);
        assert_eq!(info.chunk_count, 2);
        assert_eq!(info.header_size, 60 + 2 * 32);
        assert_eq!(info.ciphertext_start, 124);
        assert_eq!(info.plaintext_size, encrypted.len() as i64 - 124);
        assert_eq!(info.total_enc_size, encrypted.len() as i64);
    }

    #[test]
    fn round_trip_various_sizes() {
        let c = test_crypter();
        let salt = vec![7u8; SALT_LEN];
        let key = c.derive_key("roundtrip-pass", &salt).unwrap();

        let sizes = [
            0usize,
            1,
            15,
            16,
            17,
            1024,
            CHUNK_SIZE - 1,
            CHUNK_SIZE,
            CHUNK_SIZE + 1,
            CHUNK_SIZE * 2,
            CHUNK_SIZE * 2 + 1234,
        ];
        for size in sizes {
            let plain: Vec<u8> = (0..size).map(|i| ((i * 17 + 3) % 251) as u8).collect();
            let encrypted = c.encrypt(&plain, &key, &salt).unwrap();
            assert!(is_v2(&encrypted), "size {size}");
            assert_eq!(&encrypted[..V2_MAGIC.len()], V2_MAGIC);
            let info = parse_v2_header(&encrypted).unwrap();
            assert_eq!(info.plaintext_size, plain.len() as u64, "size {size}");
            assert_eq!(
                info.chunk_count,
                chunk_count(plain.len() as i64).max(1),
                "size {size}"
            );
            assert_eq!(info.salt, salt, "size {size}");
            assert_eq!(
                encrypted.len(),
                V2_HEADER_LEN + plain.len() + info.chunk_count * TAG_LEN,
                "size {size}"
            );
            let decrypted = c.decrypt(&encrypted, &key).unwrap();
            assert_eq!(decrypted, plain, "size {size}");
        }
    }

    #[test]
    fn detects_v2_tampering() {
        let c = test_crypter();
        let salt = vec![9u8; SALT_LEN];
        let key = c.derive_key("tamper-pass", &salt).unwrap();
        let plain: Vec<u8> = (0..(CHUNK_SIZE + 5000)).map(|i| (i % 256) as u8).collect();
        let encrypted = c.encrypt(&plain, &key, &salt).unwrap();

        // Flip a ciphertext byte (first chunk body).
        let mut tampered = encrypted.clone();
        let last = tampered.len() - 1;
        tampered[last] ^= 0x01;
        assert!(c.decrypt(&tampered, &key).is_err());

        // Flip a byte in the authenticated header.
        let mut tampered = encrypted.clone();
        tampered[V2_NONCE_PREFIX_START] ^= 0x01;
        assert!(c.decrypt(&tampered, &key).is_err());

        // Truncate a chunk.
        let mut tampered = encrypted.clone();
        tampered.pop();
        assert!(c.decrypt(&tampered, &key).is_err());

        // Wrong key.
        let wrong_key = c.derive_key("wrong-pass", &salt).unwrap();
        assert!(c.decrypt(&encrypted, &wrong_key).is_err());

        // Tampering with chunk order/tag is rejected by AAD/index.
        if encrypted.len() > V2_HEADER_LEN + 2 * (CHUNK_SIZE + TAG_LEN) {
            let mut tampered = encrypted.clone();
            let a = V2_HEADER_LEN;
            let b = V2_HEADER_LEN + CHUNK_SIZE + TAG_LEN;
            tampered.swap(a, b);
            assert!(c.decrypt(&tampered, &key).is_err());
        }
    }

    #[test]
    fn disabled_mode_is_identity() {
        let c = disabled_crypter();
        let salt = c.generate_salt().unwrap();
        assert_eq!(salt, b"disabled-salt-000");
        let key = c.derive_key("anything", &salt).unwrap();
        assert_eq!(key, vec![0x42u8; TOTAL_KEY_LEN]);
        let plain = b"hello world".to_vec();
        let encrypted = c.encrypt(&plain, &key, &salt).unwrap();
        assert_eq!(encrypted, plain);
        let decrypted = c.decrypt(&encrypted, &key).unwrap();
        assert_eq!(decrypted, plain);
    }

    #[test]
    fn rejects_bad_salt_and_short_header() {
        let c = test_crypter();
        assert!(c.derive_key("pw", &[0u8; 15]).is_err());
        assert!(c.encrypt(b"data", &[0u8; 64], &[0u8; 15]).is_err());
        assert!(parse_header(&[0u8; 59]).is_err());
        assert!(parse_v2_header(&[0u8; 63]).is_err());
        assert!(c.decrypt(&[0u8; 10], &[0u8; 64]).is_err());
    }

    #[test]
    fn hex_helpers_round_trip() {
        let c = test_crypter();
        let salt = vec![1u8; SALT_LEN];
        let key = c.derive_key("hex-pass", &salt).unwrap();
        let enc = c.encrypt_hex(b"secret", &key, &salt).unwrap();
        let dec = c.decrypt_hex(&enc, &key).unwrap();
        assert_eq!(dec, b"secret");
    }
    #[test]
    fn streaming_encryption_matches_decrypt_and_handles_chunks() {
        let c = test_crypter();
        let key = vec![7u8; KEY_LEN];
        let salt = vec![9u8; SALT_LEN];
        let plain: Vec<u8> = (0..(CHUNK_SIZE * 2 + 123))
            .map(|i| (i % 251) as u8)
            .collect();
        let mut out = Vec::new();
        let chunks = c
            .encrypt_stream(
                std::io::Cursor::new(&plain),
                &mut out,
                plain.len() as u64,
                &key,
                &salt,
            )
            .unwrap();
        assert_eq!(chunks, 3);
        assert!(is_v2(&out));
        assert_eq!(c.decrypt(&out, &key).unwrap(), plain);
        assert!(c
            .encrypt_stream(
                std::io::Cursor::new(&plain[..plain.len() - 1]),
                Vec::new(),
                plain.len() as u64,
                &key,
                &salt
            )
            .is_err());
    }
}
