# runtime-foundation API index

Generated from the sources: every public type, its package, its one-line purpose and its Python origin. Read the source for signatures.

## com.openjiuwen.runtime.foundation.audit

- `AttributeOptions`: Optional keyword arguments {@code clock} and {@code caller} of Python
- `Attributes`: Port of foundation/audit/attributes.py: assembles the OTEL LogRecord attributes according to the
- `AuditContextTokens`: Port of foundation/audit/context.py (AuditContextTokens): the tokens returned by
- `AuditEmitter`: Port of foundation/audit/emitter.py (AuditEmitter protocol): the write-out end of audit events.
- `AuditError`: Port of foundation/audit/errors.py (AuditError): base exception of the audit module.
- `AuditLogConfig`: Port of foundation/audit/config.py (AuditLogConfig): the complete audit configuration. In this
- `AuditLogProvider`: Java stand-in for the process-wide OpenTelemetry SDK {@code LoggerProvider} that
- `AuditLogProviderFactory`: Creates the {@link AuditLogProvider} installed by {@link Provider#installLogProviderFromEnv(String)}
- `AuditManager`: Port of foundation/audit/facade.py (AuditManager): the in-process audit facade
- `AuditSnapshot`: Port of foundation/audit/models.py (AuditSnapshot): configuration captured at one
- `Clock`: Port of the module-level functions of foundation/audit/clock.py (timestamp formatting).
- `Config`: Port of the module-level functions of foundation/audit/config.py (audit log configuration:
- `Constants`: Port of foundation/audit/constants.py: default constants of the audit log (field lists and
- `Context`: Port of foundation/audit/context.py: request-scoped context variables plus the session routing
- `ContextToken`: Java counterpart of Python {@code contextvars.Token}: remembers the value a context variable had
- `Emitter`: Port of the module-level functions of foundation/audit/emitter.py. Audit events are written
- `Facade`: Port of the module-level functions of foundation/audit/facade.py: the unified logging facade
- `FormatError`: Port of foundation/audit/errors.py (FormatError): invalid logging arguments (for example a
- `FormatSpec`: Port of foundation/audit/schema.py (FormatSpec): decides which attribute keys every audit
- `LocalClock`: Port of foundation/audit/clock.py (LocalClock): the only time source in this phase is the local
- `LogEventArgs`: Keyword arguments of Python {@code log_event} (foundation/audit/facade.py) as a fluent argument
- `MemoryEmitter`: Port of foundation/audit/emitter.py (MemoryEmitter): records every emit, for unit tests. Each
- `NoopEmitter`: Port of foundation/audit/emitter.py (NoopEmitter): drops every record.
- `NtpConfig`: Port of foundation/audit/config.py (NtpConfig): reserved NTP configuration. In this phase it may
- `OtelConfig`: Port of foundation/audit/config.py (OtelConfig): OTEL Logs connection block. service.name is
- `Provider`: Port of foundation/audit/provider.py: installs the process-wide audit Logs provider from the
- `RuntimeIdentity`: Port of foundation/audit/models.py (RuntimeIdentity): deployment identity written to the header
- `RuntimeIdentityConfig`: Port of foundation/audit/config.py (RuntimeIdentityConfig): deployment identity configuration.
- `Schema`: Port of the module-level functions of foundation/audit/schema.py (audit log format as a field
- `SchemaValidationError`: Port of foundation/audit/errors.py (SchemaValidationError): a custom format / otel block failed
- `SharedProviderEmitter`: Port of foundation/audit/emitter.py (SharedProviderEmitter): emits through the process-wide
- `Slf4jAuditLogProvider`: Default {@link AuditLogProvider}: writes each audit record to the SLF4J logger
- `Validator`: Port of foundation/audit/validator.py: the configuration pre-check gate. A failure rejects

## com.openjiuwen.runtime.foundation.configcontract

- `ConfigContractError`: Port of foundation/config_contract/errors.py {@code ConfigContractError}.
- `ContainerSpec`: Port of foundation/config_contract/container_spec.py.
- `Containers`: Port of foundation/config_contract/containers.py.
- `Errors`: Port of foundation/config_contract/errors.py (module-level functions).
- `Mounts`: Port of foundation/config_contract/mounts.py.
- `PyCompat`: Python value semantics used by the config-contract validators.
- `TemplateSpec`: Port of foundation/config_contract/template_spec.py.
- `Validate`: Port of foundation/config_contract/validate.py.

## com.openjiuwen.runtime.foundation.db

- `ColumnDefinition`: Port of foundation/db/table_def.py {@code ColumnDefinition} (column definition).
- `ColumnIncrement`: Column increment marker for {@link DbHandler#update}: a data value equal to {@link #INSTANCE} compiles to
- `DbHandler`: Port of foundation/db/handler.py {@code DBHandler} (DB operation handle interface).
- `EngineOptions`: Port of foundation/db/engine_options.py.
- `GaussDBHandler`: Port of foundation/db/gaussdb_handler.py {@code GaussDBHandler} (GaussDB / openGauss database handle).
- `IndexDefinition`: Port of foundation/db/table_def.py {@code IndexDefinition} (index definition).
- `JsonColumnCodec`: JSON column codec with Python {@code json.dumps} output.
- `MySQLHandler`: Port of foundation/db/mysql_handler.py {@code MySQLHandler} (MySQL / MariaDB database handle).
- `PostgreSQLHandler`: Port of foundation/db/postgresql_handler.py {@code PostgreSQLHandler} (PostgreSQL database handle).
- `RedisHandler`: Port of foundation/db/redis_handler.py {@code RedisHandler} (Redis database handle).
- `SQLAlchemyHandler`: Port of foundation/db/sqlalchemy_handler.py {@code SQLAlchemyHandler} (SQL base implementation).
- `SQLiteHandler`: Port of foundation/db/sqlite_handler.py {@code SQLiteHandler} (SQLite database handle).
- `TableDef`: Port of foundation/db/table_def.py (module-level constants and functions).
- `TableDefinition`: Port of foundation/db/table_def.py {@code TableDefinition} (table definition).
- `Utils`: Port of foundation/db/utils.py.

## com.openjiuwen.runtime.foundation.db.dialects

- `Dialects`: Port of foundation/db/dialects/__init__.py (lazy entry points of the GaussDB dialect module).
- `GaussdbAsyncgaussdb`: Port of foundation/db/dialects/gaussdb_asyncgaussdb.py.

## com.openjiuwen.runtime.foundation.log

- `CompressedRotatingFileHandler`: Port of foundation/log/handler.py {@code CompressedRotatingFileHandler}.
- `Config`: Port of foundation/log/config.py (runtime SDK logging setup).
- `Utils`: Port of foundation/log/utils.py (log masking helpers).

## com.openjiuwen.runtime.foundation.security

- `AuthMode`: Port of foundation/security/link_auth.py {@code AuthMode}.
- `Claims`: Port of foundation/security/link_auth.py {@code Claims}: issuer identity, type, issue time, nonce
- `Ed25519Signer`: Port of foundation/security/signing.py {@code Ed25519Signer}: holds the local Ed25519 private
- `Ed25519Verifier`: Port of foundation/security/signing.py {@code Ed25519Verifier}: holds a peer Ed25519 public key and
- `EncAlgorithm`: Port of foundation/security/models.py {@code EncAlgorithm}.
- `EnvelopeCryptoProvider`: Port of foundation/security/crypto.py {@code EnvelopeCryptoProvider}.
- `ICertificateManager`: Port of foundation/security/interfaces.py {@code ICertificateManager}: entry, storage, lookup and
- `ICryptoProvider`: Port of foundation/security/interfaces.py {@code ICryptoProvider}: symmetric AEAD plus
- `IPinStore`: Port of foundation/security/link_auth.py {@code IPinStore}: synchronous fingerprint pin store
- `ISigner`: Port of foundation/security/interfaces.py {@code ISigner}: signs arbitrary bytes with the local
- `IVerifier`: Port of foundation/security/interfaces.py {@code IVerifier}: verifies signatures with a peer public key.
- `InMemoryPinStore`: Port of foundation/security/link_auth.py {@code InMemoryPinStore}: in-process TOFU pin table.
- `KeyPair`: Port of foundation/security/models.py {@code KeyPair}: the local key pair (the private key never
- `KeyPurpose`: Port of foundation/security/models.py {@code KeyPurpose}.
- `LinkAuth`: Port of the module-level functions of foundation/security/link_auth.py.
- `LinkAuthError`: Port of foundation/security/link_auth.py {@code LinkAuthError}: malformed token, bad signature or
- `LinkBindingColumn`: One column of the deployment projection of {@code link_binding_state}; Java replacement for the
- `LinkBindingMiddleware`: Port of foundation/security/link_stream_guard.py {@code LinkBindingMiddleware}.
- `LinkCertificateBundle`: Port of foundation/security/link_certificate_bundle.py.
- `LinkMTLSMode`: Port of foundation/security/link_mtls_config.py {@code LinkMTLSMode}.
- `LinkMaterialDeploy`: Port of foundation/security/link_material_deploy.py.
- `LinkMaterialStore`: Port of foundation/security/link_material_store.py.
- `LinkMaterialSync`: Port of foundation/security/link_material_sync.py.
- `LinkMtlsConfig`: Port of the module-level constants of foundation/security/link_mtls_config.py.
- `LinkProfile`: Port of foundation/security/link_profile.py {@code LinkProfile}.
- `LinkProfileError`: Port of foundation/security/link_profile.py {@code LinkProfileError}.
- `LinkProfileModule`: Port of the module-level constants and functions of foundation/security/link_profile.py.
- `MTLSDeploymentIdentity`: Port of foundation/security/link_mtls_config.py {@code MTLSDeploymentIdentity}.
- `Models`: Port of the module-level constants of foundation/security/models.py.
- `NonceCache`: Port of foundation/security/link_auth.py {@code NonceCache}: in-process nonce cache with TTL for
- `PeerCertificateH11Protocol`: Port of foundation/security/link_transport.py {@code PeerCertificateH11Protocol}.
- `PeerKey`: Port of foundation/security/models.py {@code PeerKey}: a peer public key recorded during the
- `PinnedAsyncTransport`: Port of foundation/security/link_transport.py {@code PinnedAsyncTransport}.
- `SealedMessage`: Port of foundation/security/models.py {@code SealedMessage}: envelope encryption result
- `SignAlgorithm`: Port of foundation/security/models.py {@code SignAlgorithm}.
- `Signing`: Port of the module-level functions of foundation/security/signing.py.
- `VerifyResult`: Port of foundation/security/link_auth.py {@code VerifyResult}.

## com.openjiuwen.runtime.service

- `Bootstrap`: Port of the Redis/config parts of service/bootstrap.py (service resource construction). The
- `CacheUnavailable`: Port of service/errors.py (CacheUnavailable): The cache is absent, closed, unreachable, or contains invalid data.
- `DatabaseUnavailable`: Port of service/errors.py (DatabaseUnavailable): The request requires a database handler that is not configured.
- `DeadlineExceeded`: Port of service/errors.py (DeadlineExceeded): The absolute request deadline has elapsed.
- `Envelope`: Port of service/envelope.py (Envelope): the single entry message of the framework (design
- `ErrorCode`: Port of service/errors.py (ErrorCode): error code constants (strings, serialized into
- `Errors`: Port of the module-level functions of service/errors.py (design section 12): error code
- `ExternalIdentity`: Port of service/auth/federation/domain.py (ExternalIdentity): the normalized identity returned
- `FederatedIdentityStore`: Port of service/auth/federation/identity_store.py (FederatedIdentityStore): persistence contract
- `FederationAuthenticationResult`: Port of service/auth/federation/provider.py (FederationAuthenticationResult): a validated
- `FederationBindingError`: Port of service/auth/federation/errors.py (FederationBindingError): raised when an external
- `FederationConnection`: Port of service/auth/federation/domain.py (FederationConnection): a trusted external identity
- `FederationCoordinator`: Port of service/auth/federation/coordinator.py (FederationCoordinator): coordinates trusted
- `FederationError`: Port of service/auth/federation/errors.py (FederationError): base error for invalid federation
- `FederationProvider`: Port of service/auth/federation/provider.py (FederationProvider): the boundary around an
- `FrameworkError`: Port of service/errors.py (FrameworkError): base exception of the framework. {@link #code()} is
- `FrameworkTimeout`: Port of service/errors.py (FrameworkTimeout): Handler timeout.
- `IdempotentConflict`: Port of service/errors.py (IdempotentConflict): Idempotency conflict: duplicate request_id with mode=reject.
- `Interrupted`: Port of service/errors.py (Interrupted): Request processing was interrupted explicitly.
- `InvalidLockLease`: Port of service/errors.py (InvalidLockLease): The lease has expired or been released, or the credential does
- `KubernetesUnavailable`: Port of service/errors.py (KubernetesUnavailable): Kubernetes operations are absent, closed, or unreachable.
- `LocalPrincipal`: Port of service/auth/federation/domain.py (LocalPrincipal): the stable local identity consumed
- `LockAcquireTimeout`: Port of service/errors.py (LockAcquireTimeout): Waiting for the lock reached {@code wait_timeout}.
- `LockBackendUnavailable`: Port of service/errors.py (LockBackendUnavailable): The lock backend is not configured or lacks a capability
- `LockLost`: Port of service/errors.py (LockLost): The lock was lost while renewing (taken over by someone else or expired).
- `LockNotAcquired`: Port of service/errors.py (LockNotAcquired): Non-blocking lock acquisition failed (timeout=0) or waiting timed
- `Metadata`: Port of service/envelope.py (Metadata): request metadata. {@code request_id} is required (the
- `NotFoundError`: Port of service/errors.py (NotFoundError): Resource or route not found.
- `PermissionDenied`: Port of service/errors.py (PermissionDenied): The caller or service identity lacks permission for an operation.
- `RedisUnavailable`: Port of service/errors.py (RedisUnavailable): The request requires a Redis client that is not configured.
- `ResponseEnvelope`: Port of service/envelope.py (ResponseEnvelope): unified non-streaming response envelope. Every
- `ServiceConfig`: Port of service/config.py (ServiceConfig): deployment configuration driven by environment
- `StreamChunk`: Port of service/envelope.py (StreamChunk): one chunk of a streaming response, sent as an SSE
- `UnknownFederationConnection`: Port of service/auth/federation/errors.py (UnknownFederationConnection): raised when a request
- `ValidationError`: Port of service/errors.py (ValidationError): Request validation failed.

## com.openjiuwen.runtime.service.context

- `RedisCompat`: Port of service/context/redis_compat.py: compatibility primitives for Redis deployments where
