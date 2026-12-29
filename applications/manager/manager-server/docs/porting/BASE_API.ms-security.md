# BASE_API: ms-security (manager_server/security -> com.openjiuwen.manager.server.security)

Port of `manager_server/security/*.py`. All classes live in `com.openjiuwen.manager.server.security`.

## Static helpers (pure, `final` classes)

| Python | Java |
|---|---|
| `crypto_primitives.b64e/b64d/fingerprint` | `CryptoPrimitives.b64e(byte[])`, `b64d(String)`, `fingerprint(byte[])` |
| `ed25519_generate()` / `x25519_generate()` -> tuple | `CryptoPrimitives.ed25519Generate()` / `x25519Generate()` -> `CryptoPrimitives.RawKeyPair(privateRaw, publicRaw)` |
| `ed25519_sign/verify` | `CryptoPrimitives.ed25519Sign(byte[] priv, byte[] data)`, `ed25519Verify(pub, data, sig)` (false on any failure) |
| `wrap_dek(peer_pub, dek)` -> (epk, wrapped) | `CryptoPrimitives.wrapDek(...)` -> `CryptoPrimitives.WrappedKey(epk, wrapped)` |
| `unwrap_dek`, `aes_gcm_decrypt` | `unwrapDek(...)`, `aesGcmDecrypt(...)` - both `throws GeneralSecurityException` (Python `InvalidTag`) |
| `aes_gcm_encrypt(dek, str)` | `aesGcmEncrypt(byte[], String)` -> base64 |
| `field_crypto.ENC_PREFIX/ENC_VERSION/ENC_SCHEME/DEK_ALG/SENSITIVE_FIELDS` | `FieldCrypto.*` constants (`SENSITIVE_FIELDS` is `Map<String, List<String>>`) |
| `is_encrypted`, `new_dek`, `has_sensitive(section, body)` | `FieldCrypto.isEncrypted(Object)`, `newDek()`, `hasSensitive(String, Map<String,Object>)` |
| `encrypt_sensitive_fields(section, body, dek)` -> (body, paths) | `FieldCrypto.encryptSensitiveFields(...)` -> `FieldCrypto.EncryptedBody(body, encrypted)`; deep copy, input untouched |
| `wrap_dek_for_gateway(pub, dek)` -> (epk_b64, wrapped_b64) | `FieldCrypto.wrapDekForGateway(...)` -> `FieldCrypto.WrappedDek(epkB64, wrappedDekB64)` |
| `frame_signer.ALG_ED25519`, `canonical_json`, `build_signing_string` | `FrameSigner.ALG_ED25519`, `canonicalJson(Object)`, `buildSigningString(revision, clusterId, config, alg, keyId, ts, nonce)` |
| `attach_signature(frame, signer, key_id, *, ts, nonce)` | `FrameSigner.attachSignature(Map frame, SignatureProvider, String keyId)` and `(..., String ts, String nonce, Clock clock)`; mutates `frame.payload.sig` in place and returns `frame` |
| `SignatureProvider` protocol | interface `SignatureProvider { String alg(); String keyVersion(); byte[] sign(byte[]); }` |
| `Ed25519Signer(private_raw, key_version="v1")` | `Ed25519Signer(byte[])`, `Ed25519Signer(byte[], String)` |

`canonicalJson` is byte-identical to `json.dumps(sort_keys=True, separators=(",", ":"), ensure_ascii=False)`
(code-point key order, Python float repr). It accepts `Map`/`List`/scalars and Jackson `JsonNode`.

## Spring beans (constructor injection)

| Python module functions | Bean / methods |
|---|---|
| `keys.py` | `@Component Keys`: `ManagerSigningKey getOrCreateManagerSigningKey(DbHandler)`, `void storeInstanceEncPubkey(DbHandler, clusterId, publicKeyB64)` (+ overload `(…, encAlg, fingerprint)`), `Optional<GatewayEncPublicKey> loadInstanceEncPubkey(DbHandler, clusterId)`, `void deleteInstanceEncPubkey(DbHandler, clusterId)`. Constants `Keys.SIGN_ALG`, `Keys.ENC_ALG`. |
| `sign_provider.py` (module globals) | `@Component SignProvider`: `setManagerSigningKey(ManagerSigningKey or null)`, `Optional<SignatureProvider> getConfigSignatureProvider()`, `Optional<ManagerSigningKey> getManagerSigningKey()` |
| `jwt_verify.py` | `@Component JwtVerify(Settings)`: `Map<String,Object> decodeToken(String token)`, `byte[] getPublicPem()`, `getPublicPem(boolean force)` |

Records: `ManagerSigningKey(keyVersion, privateRaw, publicRaw, fingerprint)`,
`GatewayEncPublicKey(clusterId, publicRaw, fingerprint)` (array-aware equals; toString hides key bytes).

### JWT errors (for routers/auth_guards)

- `InvalidTokenError extends RuntimeException` = PyJWT `jwt.PyJWTError`/`InvalidTokenError` -> map to 401
  `unauthorized` + `WWW-Authenticate: Bearer`.
- `InvalidSignatureError extends InvalidTokenError` (already retried once with a refreshed key).
- `PublicKeyUnavailableError extends RuntimeException` -> map to 503 `authentication service unavailable`.

Claims map: numbers are `Long`/`Double`, arrays are `List`, `groups` (when present) is `List<String>`.

## Link mTLS (`link_mtls.py`)

- `record ManagerLinkMTLSConfig(LinkMTLSMode mode, LinkProfile profile, String caFile, String certFile, String keyFile)`
  - `static fromEnv()` / `fromEnv(Function<String,String> env)`
  - `String resolveEndpoint(String url, String role)`
  - `Map<String,Object> clientKwargs(String role)` (key `transport` -> foundation `PinnedAsyncTransport`)
  - `Map<String,Object> healthClientKwargs()` (key `verify` -> `SSLContext`; empty when not enforced)
  - `boolean enforced()`, `Optional<SSLContext> clientSslContext()`, `void requireSecureUrl(String url, String label)`
  - `Map<String,String> bindingHeaders(DbHandler handlerOrNull, String clusterId)`
  - `ManagerLinkTarget target(DbHandler handlerOrNull, String clusterId, String role, String endpoint)`
- `record ManagerLinkTarget(String endpoint, Map<String,String> headers, Map<String,Object> clientKwargs)`
- `LinkMtls.httpxVerify(ManagerLinkMTLSConfig)` -> `SSLContext` (JVM default context stands for Python `True`).
- Python `ManagerLinkMTLSError` is an alias of foundation `LinkProfileError`: catch
  `com.openjiuwen.runtime.foundation.security.LinkProfileError` (no separate Java class).
