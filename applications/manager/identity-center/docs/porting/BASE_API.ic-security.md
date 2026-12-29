# BASE_API: ic-security (identity_center/security)

Package `com.openjiuwen.manager.identity.security`. Port of
`identity_center/security/{__init__,jwt_keys,tokens,federation_code}.py`.
All three main types are Spring `@Component` singletons; inject them by constructor.

## JwtKeys (`jwt_keys.py`)

Owns the RS256 signing key row (table `auth_jwt_signing_key`, singleton `key_id = "default"`,
`sign_alg = "RS256"`, `key_version = "v1"`, fingerprint = SHA-256 hex of the public PEM) and the
process cache that Python keeps in module globals.

```java
JwtSigningKey getOrCreateJwtSigningKey(DbHandler handler); // get, else generate RSA-2048 + create, re-read on race
JwtSigningKey loadSigningKey(DbHandler handler);           // call ONCE at startup (port of app.py lifespan)
byte[] privatePem();    // PKCS#8 PEM; IllegalStateException (Python RuntimeError) when not loaded
byte[] publicPem();     // SPKI PEM; served by GET /v1/auth/public_key as application/x-pem-file
RSAPrivateKey privateKey(); RSAPublicKey publicKey();      // parsed JCA keys (Java convenience)
```

The application bootstrap (ic-base-a, port of `app.py`) must call
`jwtKeys.loadSigningKey(dbHandler)` after tables are initialised and before serving requests.

## JwtSigningKey (record)

`record JwtSigningKey(String keyVersion, byte[] privatePem, byte[] publicPem, String fingerprint)`;
value equality, defensive copies, `toString()` never prints the private key.

## Tokens (`tokens.py`)

```java
Tokens.IssuedAccessToken issueAccessToken(String userId);   // Python defaults
Tokens.IssuedAccessToken issueAccessToken(String userId, String displayName, boolean isAdmin,
                                          List<String> groups, String surface); // surface "manager" | "user"
Map<String, Object> decodeAccessToken(String token);        // throws PyJWTError
record IssuedAccessToken(String accessToken, int expiresIn) // Python tuple (access_token, expires_in)
Tokens.DEFAULT_SURFACE = "manager"
```

- Claims: `sub, name (display_name or user_id), is_admin, groups, iss, aud (string), iat, exp (epoch
  seconds), jti (uuid4), typ="access", surface`. Header `{"typ":"JWT","alg":"RS256"}`.
- `surface` is a plain `String` (Python `LoginSurface = Literal["manager", "user"]`); `null` means `manager`.
  Callers holding a `LoginSurface` enum must pass its wire value.
- `decodeAccessToken` reproduces PyJWT 2.x `jwt.decode(..., algorithms=["RS256"], audience, issuer,
  options={"require": ["exp","iat","sub"]})`, zero leeway; returns the raw JSON payload (numbers as `Long`).

## PyJWTError (Java stand-in for `jwt.PyJWTError`)

`class PyJWTError extends RuntimeException` with `String kind()` = PyJWT class name
(`DecodeError`, `InvalidAlgorithmError`, `InvalidSignatureError`, `MissingRequiredClaimError`,
`InvalidIssuedAtError`, `ImmatureSignatureError`, `ExpiredSignatureError`, `InvalidAudienceError`,
`InvalidIssuerError`, `InvalidSubjectError`, `InvalidJTIError`). Where Python code does
`except jwt.PyJWTError`, catch this type (e.g. the `routers/deps.py` port maps it to the 401 credentials
error). Other units validating external JWTs may reuse it.

## FederationCode (`federation_code.py`)

```java
String sealToken(String token, String userId);     // urlsafe_b64(nonce12 || AES-256-GCM(ct||tag)), AAD = userId
String openToken(String envelope, String userId);  // throws com.openjiuwen.runtime.service.FederationError
                                                   //   "federation login code is invalid"
```

Key = HKDF-SHA256(salt none, info `identity-center/federation-code/v1`, 32 bytes) over the private
key PEM bytes, so envelopes are interchangeable with the Python service sharing the same DB row.

## Dependencies assumed from other units

- `com.openjiuwen.manager.identity.infrastructure.Settings` (ic-base-a) with record-style accessors
  `int accessTtlSeconds()`, `String jwtIssuer()`, `String jwtAudience()`
  (env `IDENTITY_ACCESS_TTL`, `IDENTITY_JWT_ISSUER`, `IDENTITY_JWT_AUDIENCE`).
- `com.openjiuwen.manager.identity.models.IdentityModels.AUTH_JWT_SIGNING_KEY_TABLE_DEF` (ic-base-b, exists).
- Optional `java.time.Clock` bean; falls back to `Clock.systemUTC()` when none is defined.
