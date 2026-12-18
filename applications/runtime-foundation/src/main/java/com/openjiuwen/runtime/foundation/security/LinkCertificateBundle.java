/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.RSAKeyGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Port of foundation/security/link_certificate_bundle.py.
 *
 * <p>Deployment-only certificate material. Never log/serialize this into an API. The database is a
 * trusted secret custodian, not an encryption boundary. There is deliberately no code-derived key,
 * stored CA private key or renewal worker.
 *
 * <p>Bundles are dict-shaped ({@code Map<String, Object>}) exactly like the Python dicts, with
 * integers as {@link Long}, so a bundle read back from JSON compares equal to a freshly issued one.
 *
 * @since 2026-12-18
 */
public final class LinkCertificateBundle {
    /** Bundle schema version. */
    public static final long SCHEMA_VERSION = 1L;

    /** Files of every role. */
    public static final Set<String> FILES = Set.of("ca.crt", "tls.crt", "tls.key", "profile.json");

    private static final String SERVER_AUTH = KeyPurposeId.id_kp_serverAuth.getId();
    private static final String CLIENT_AUTH = KeyPurposeId.id_kp_clientAuth.getId();
    private static final String BASIC_CONSTRAINTS_OID = Extension.basicConstraints.getId();
    private static final int RSA_BITS = 2048;
    private static final int SERIAL_BITS = 159;
    private static final Duration BACKDATE = Duration.ofMinutes(5);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx");
    private static final SecureRandom RANDOM = new SecureRandom();

    private LinkCertificateBundle() {
    }

    /**
     * Ten calendar years later; February 29 maps to February 28.
     *
     * @param now start time
     * @return expiry
     */
    public static OffsetDateTime tenYearExpiry(OffsetDateTime now) {
        int year = now.getYear() + 10;
        int day = Math.min(now.getDayOfMonth(), YearMonth.of(year, now.getMonthValue()).lengthOfMonth());
        return now.withDayOfMonth(1).withYear(year).withDayOfMonth(day);
    }

    /**
     * Random first issuance with default SANs, epoch 1 and the current time.
     *
     * @param mtlsDeploymentId deployment id (1..64 characters)
     * @param endpoints managed endpoints by role
     * @param sans extra SANs by role, or {@code null}
     * @return new bundle
     */
    public static Map<String, Object> issueBundle(String mtlsDeploymentId, Map<String, String> endpoints,
            Map<String, List<String>> sans) {
        return issueBundle(mtlsDeploymentId, endpoints, sans, 1, null);
    }

    /**
     * Random first issuance: all roles, ten calendar years, CA key discarded.
     *
     * @param mtlsDeploymentId deployment id (1..64 characters)
     * @param endpoints managed endpoints by role
     * @param sans extra SANs by role, or {@code null}
     * @param mtlsBindingEpoch binding epoch (>= 1)
     * @param now issuance time, or {@code null} for now
     * @return new bundle
     * @throws LinkProfileError for invalid input
     */
    public static Map<String, Object> issueBundle(String mtlsDeploymentId, Map<String, String> endpoints,
            Map<String, List<String>> sans, int mtlsBindingEpoch, OffsetDateTime now) {
        if (mtlsDeploymentId == null || mtlsDeploymentId.isEmpty()
                || mtlsDeploymentId.codePointCount(0, mtlsDeploymentId.length()) > 64 || mtlsBindingEpoch < 1) {
            throw new LinkProfileError("invalid mTLS deployment ID or binding epoch");
        }
        Map<String, List<String>> extra = sans != null ? sans : Map.of();
        if (!LinkProfileModule.ROLES.containsAll(endpoints.keySet())
                || !LinkProfileModule.ROLES.containsAll(extra.keySet())) {
            throw new LinkProfileError("unknown certificate role");
        }
        Map<String, Object> canonicalEndpoints = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : endpoints.entrySet()) {
            canonicalEndpoints.put(entry.getKey(), LinkProfileModule.authority(entry.getValue()));
        }
        OffsetDateTime issued = (now != null ? now : OffsetDateTime.now(ZoneOffset.UTC)).truncatedTo(ChronoUnit.SECONDS)
                .withNano(0);
        try {
            return issue(mtlsDeploymentId, canonicalEndpoints, extra, mtlsBindingEpoch, issued);
        } catch (GeneralSecurityException | OperatorCreationException | IOException exc) {
            throw new IllegalStateException("certificate issuance failed", exc);
        }
    }

    private static Map<String, Object> issue(String deploymentId, Map<String, Object> endpoints,
            Map<String, List<String>> sans, int epoch, OffsetDateTime now)
            throws GeneralSecurityException, OperatorCreationException, IOException {
        OffsetDateTime expiry = tenYearExpiry(now);
        Date notBefore = Date.from(now.toInstant().minus(BACKDATE));
        Date notAfter = Date.from(expiry.toInstant());
        KeyPair issuerKey = rsa();
        X500Name subject = commonName("JiuwenSwarm binding issuer");
        X509v3CertificateBuilder issuerBuilder = new JcaX509v3CertificateBuilder(subject, serial(), notBefore,
                notAfter, subject, issuerKey.getPublic());
        issuerBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
        issuerBuilder.addExtension(Extension.keyUsage, true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyCertSign | KeyUsage.cRLSign));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(issuerKey.getPrivate());
        X509Certificate issuer = convert(issuerBuilder.build(signer));
        String caPem = TlsMaterial.pem("CERTIFICATE", issuer.getEncoded());
        Map<String, Object> materials = new LinkedHashMap<>();
        Map<String, Object> pins = new LinkedHashMap<>();
        for (String role : new TreeSet<>(LinkProfileModule.ROLES)) {
            KeyPair key = rsa();
            Set<String> hosts = new TreeSet<>(sans.getOrDefault(role, List.of()));
            if (endpoints.containsKey(role)) {
                UrlSplit.split(UrlSplit.unsplit("", (String) endpoints.get(role), "", "", "")).hostname()
                        .ifPresent(hosts::add);
            }
            List<GeneralName> names = new ArrayList<>();
            for (String host : hosts) {
                Optional<byte[]> ip = IpAddressText.parse(host);
                if (ip.isPresent()) {
                    names.add(new GeneralName(GeneralName.iPAddress, new DEROctetString(ip.get())));
                } else {
                    names.add(new GeneralName(GeneralName.dNSName, host));
                }
            }
            List<KeyPurposeId> usages = new ArrayList<>();
            if (!"manager".equals(role) && !"web-server".equals(role)) {
                usages.add(KeyPurposeId.id_kp_serverAuth);
            }
            if (!"agentserver".equals(role)) {
                usages.add(KeyPurposeId.id_kp_clientAuth);
            }
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject, serial(), notBefore, notAfter,
                    commonName(role), key.getPublic());
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            builder.addExtension(Extension.extendedKeyUsage, false,
                    new ExtendedKeyUsage(usages.toArray(new KeyPurposeId[0])));
            if (!names.isEmpty()) {
                builder.addExtension(Extension.subjectAlternativeName, false,
                        new GeneralNames(names.toArray(new GeneralName[0])));
            }
            X509Certificate cert = convert(builder.build(signer));
            pins.put(role, new ArrayList<>(List.of(LinkProfileModule.fingerprint(cert.getEncoded()))));
            Map<String, Object> files = new LinkedHashMap<>();
            files.put("ca.crt", caPem);
            files.put("tls.crt", TlsMaterial.pem("CERTIFICATE", cert.getEncoded()));
            files.put("tls.key", TlsMaterial.pem("PRIVATE KEY", key.getPrivate().getEncoded()));
            materials.put(role, files);
        }
        String bindingId = UUID.randomUUID().toString();
        for (String role : new TreeSet<>(LinkProfileModule.ROLES)) {
            Map<String, Object> tls = new LinkedHashMap<>();
            tls.put("ca_file", "ca.crt");
            tls.put("cert_file", "tls.crt");
            tls.put("key_file", "tls.key");
            Map<String, Object> profile = new LinkedHashMap<>();
            profile.put("version", 1L);
            profile.put("status", "active");
            profile.put("persistence", "database");
            profile.put("mtls_deployment_id", deploymentId);
            profile.put("mtls_binding_id", bindingId);
            profile.put("mtls_binding_epoch", (long) epoch);
            profile.put("role", role);
            profile.put("tls", tls);
            profile.put("peers", pins);
            profile.put("endpoints", endpoints);
            PyCompat.asMap(materials.get(role)).put("profile.json", PyJson.dumps(profile, true));
        }
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("schema_version", SCHEMA_VERSION);
        bundle.put("mtls_deployment_id", deploymentId);
        bundle.put("mtls_binding_id", bindingId);
        bundle.put("mtls_binding_epoch", (long) epoch);
        bundle.put("materials", materials);
        validateBundle(bundle, now, null, null);
        return bundle;
    }

    private static KeyPair rsa() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(new RSAKeyGenParameterSpec(RSA_BITS, RSAKeyGenParameterSpec.F4), RANDOM);
        return generator.generateKeyPair();
    }

    private static BigInteger serial() {
        // x509.random_serial_number(): 20 random bytes shifted right by one (159 bits, positive).
        BigInteger value = new BigInteger(SERIAL_BITS, RANDOM);
        return value.signum() == 0 ? BigInteger.ONE : value;
    }

    private static X500Name commonName(String value) {
        return new X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, value).build();
    }

    private static X509Certificate convert(X509CertificateHolder holder) throws GeneralSecurityException {
        return new JcaX509CertificateConverter().getCertificate(holder);
    }

    /**
     * Validates a complete stored bundle at the current time.
     *
     * @param bundle bundle
     * @return safe public summary
     * @throws LinkProfileError when the bundle is invalid
     */
    public static Map<String, Object> validateBundle(Map<String, Object> bundle) {
        return validateBundle(bundle, null, null, null);
    }

    /**
     * Validates a complete stored bundle. Returns only a safe public summary.
     *
     * @param bundle bundle
     * @param now validation time, or {@code null} for now
     * @param endpoints required endpoints, or {@code null} to accept the stored ones
     * @param sans required SANs by role, or {@code null}
     * @return public summary ({@code mtls_*} fields and per-role fingerprint, SANs and expiry)
     * @throws LinkProfileError when the bundle is invalid; crypto/JSON errors never echo the payload
     */
    public static Map<String, Object> validateBundle(Map<String, Object> bundle, OffsetDateTime now,
            Map<String, ?> endpoints, Map<String, ? extends Collection<String>> sans) {
        try {
            return validate(bundle, now != null ? now.toInstant() : Instant.now(), endpoints, sans);
        } catch (LinkProfileError exc) {
            throw exc;
        } catch (GeneralSecurityException | IOException | RuntimeException exc) {
            // Mirrors Python's "except Exception": crypto/JSON/shape errors must not echo the private
            // payload, so the original exception is deliberately not attached.
            throw new LinkProfileError("invalid or incomplete persisted certificate material");
        }
    }

    private static Map<String, Object> validate(Map<String, Object> bundle, Instant now, Map<String, ?> endpoints,
            Map<String, ? extends Collection<String>> sans) throws GeneralSecurityException, IOException {
        if (!PyCompat.eq(PyCompat.item(bundle, "schema_version"), SCHEMA_VERSION)
                || !PyCompat.asMap(PyCompat.item(bundle, "materials")).keySet().equals(LinkProfileModule.ROLES)) {
            throw new LinkProfileError("unsupported or incomplete certificate bundle");
        }
        Map<String, Object> materials = PyCompat.asMap(bundle.get("materials"));
        Object epoch = PyCompat.item(bundle, "mtls_binding_epoch");
        if (!PyCompat.truthy(PyCompat.item(bundle, "mtls_deployment_id"))
                || !PyCompat.truthy(PyCompat.item(bundle, "mtls_binding_id"))
                || ((Number) epoch).doubleValue() < 1) {
            throw new LinkProfileError("invalid stored binding");
        }
        Map<String, Object> summaries = new LinkedHashMap<>();
        Map<String, Object> pins = new LinkedHashMap<>();
        Set<String> caValues = new HashSet<>();
        List<Map<String, Object>> profiles = new ArrayList<>();
        Set<ByteBuffer> publicKeys = new HashSet<>();
        for (Map.Entry<String, Object> entry : materials.entrySet()) {
            String role = entry.getKey();
            Map<String, Object> files = PyCompat.asMap(entry.getValue());
            if (!files.keySet().equals(FILES)) {
                throw new LinkProfileError("certificate bundle has missing or unexpected files");
            }
            X509Certificate ca = TlsMaterial.loadPemCertificate(utf8(files.get("ca.crt")));
            X509Certificate cert = TlsMaterial.loadPemCertificate(utf8(files.get("tls.crt")));
            PrivateKeyInfo key = TlsMaterial.loadPemPrivateKeyInfo((String) files.get("tls.key"));
            verifyDirectlyIssuedBy(ca, ca);
            verifyDirectlyIssuedBy(cert, ca);
            if (!isCa(ca)) {
                throw new LinkProfileError("issuer is not a CA");
            }
            if (isCa(cert)) {
                throw new LinkProfileError("role certificate must not be a CA");
            }
            for (X509Certificate candidate : new X509Certificate[] {ca, cert}) {
                if (!TlsMaterial.isCurrentlyValid(candidate, now)) {
                    throw new LinkProfileError(
                            "persisted link certificate is not currently valid; explicit rotation required");
                }
            }
            if (cert.getNotAfter().after(ca.getNotAfter())) {
                throw new LinkProfileError("role certificate outlives its issuer");
            }
            byte[] certSpki = TlsMaterial.publicKeyInfoOf(cert);
            if (!java.util.Arrays.equals(TlsMaterial.publicKeyInfoOf(key), certSpki)) {
                throw new LinkProfileError("persisted certificate and private key do not match");
            }
            publicKeys.add(ByteBuffer.wrap(certSpki));
            if (!role.equals(commonNameOf(cert))) {
                throw new LinkProfileError("incorrect role certificate subject");
            }
            List<String> usageList = cert.getExtendedKeyUsage();
            if (usageList == null) {
                throw new IllegalStateException("extended key usage extension not found");
            }
            Set<String> expected = new HashSet<>();
            if (!"manager".equals(role) && !"web-server".equals(role)) {
                expected.add(SERVER_AUTH);
            }
            if (!"agentserver".equals(role)) {
                expected.add(CLIENT_AUTH);
            }
            if (!new HashSet<>(usageList).equals(expected)) {
                throw new LinkProfileError("incorrect role certificate usage");
            }
            Map<String, Object> profile = PyCompat.asMap(PyCompat.loads((String) files.get("profile.json")));
            checkProfileBinding(profile, bundle, role);
            Object stored = PyCompat.item(profile, "endpoints");
            Object desiredEndpoints = endpoints != null ? endpoints : stored;
            if (!PyCompat.eq(stored, desiredEndpoints)) {
                throw new LinkProfileError("managed endpoints changed; explicit rotation required");
            }
            Set<String> actual = subjectAlternativeNames(cert);
            Set<String> required = new HashSet<>();
            if (sans != null && sans.get(role) != null) {
                required.addAll(sans.get(role));
            }
            Map<String, Object> desired = PyCompat.asMap(desiredEndpoints);
            if (desired.containsKey(role)) {
                UrlSplit.split(UrlSplit.unsplit("", LinkProfileModule.authority(desired.get(role)), "", "", ""))
                        .hostname().ifPresent(required::add);
            }
            if (!actual.containsAll(required)) {
                throw new LinkProfileError("required certificate SAN changed; explicit rotation required");
            }
            pins.put(role, new ArrayList<>(List.of(LinkProfileModule.fingerprint(cert.getEncoded()))));
            caValues.add(LinkProfileModule.fingerprint(ca.getEncoded()));
            profiles.add(profile);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("fingerprint", ((List<?>) pins.get(role)).get(0));
            summary.put("sans", new ArrayList<>(new TreeSet<>(actual)));
            summary.put("not_after", ISO.format(cert.getNotAfter().toInstant().atOffset(ZoneOffset.UTC)));
            summaries.put(role, summary);
        }
        Set<Object> distinctPins = new HashSet<>();
        for (Object value : pins.values()) {
            distinctPins.add(((List<?>) value).get(0));
        }
        if (caValues.size() != 1 || distinctPins.size() != LinkProfileModule.ROLES.size()) {
            throw new LinkProfileError("roles require distinct keys and a consistent issuer");
        }
        if (publicKeys.size() != LinkProfileModule.ROLES.size()) {
            throw new LinkProfileError("roles require distinct private keys");
        }
        for (Map<String, Object> profile : profiles) {
            if (!PyCompat.eq(PyCompat.item(profile, "endpoints"), PyCompat.item(profiles.get(0), "endpoints"))) {
                throw new LinkProfileError("role profiles disagree about managed endpoints");
            }
        }
        for (Map<String, Object> profile : profiles) {
            if (!PyCompat.eq(PyCompat.item(profile, "peers"), pins)) {
                throw new LinkProfileError("persisted peer trust differs from certificate material");
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mtls_deployment_id", bundle.get("mtls_deployment_id"));
        result.put("mtls_binding_id", bundle.get("mtls_binding_id"));
        result.put("mtls_binding_epoch", bundle.get("mtls_binding_epoch"));
        result.put("roles", summaries);
        return result;
    }

    private static void checkProfileBinding(Map<String, Object> profile, Map<String, Object> bundle, String role) {
        Map<String, Object> tls = new LinkedHashMap<>();
        tls.put("ca_file", "ca.crt");
        tls.put("cert_file", "tls.crt");
        tls.put("key_file", "tls.key");
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("version", 1L);
        expected.put("status", "active");
        expected.put("role", role);
        expected.put("mtls_deployment_id", bundle.get("mtls_deployment_id"));
        expected.put("mtls_binding_id", bundle.get("mtls_binding_id"));
        expected.put("mtls_binding_epoch", bundle.get("mtls_binding_epoch"));
        expected.put("tls", tls);
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            if (!PyCompat.eq(profile.get(entry.getKey()), entry.getValue())) {
                throw new LinkProfileError("persisted role profile does not match binding");
            }
        }
    }

    private static byte[] utf8(Object value) {
        return ((String) value).getBytes(StandardCharsets.UTF_8);
    }

    private static void verifyDirectlyIssuedBy(X509Certificate subject, X509Certificate issuer)
            throws GeneralSecurityException {
        if (!subject.getIssuerX500Principal().equals(issuer.getSubjectX500Principal())) {
            throw new GeneralSecurityException("issuer name does not match");
        }
        subject.verify(issuer.getPublicKey());
    }

    private static boolean isCa(X509Certificate certificate) {
        if (certificate.getExtensionValue(BASIC_CONSTRAINTS_OID) == null) {
            throw new IllegalStateException("basic constraints extension not found");
        }
        return certificate.getBasicConstraints() >= 0;
    }

    private static String commonNameOf(X509Certificate certificate) {
        X500Name name = X500Name.getInstance(certificate.getSubjectX500Principal().getEncoded());
        RDN[] rdns = name.getRDNs(BCStyle.CN);
        if (rdns.length == 0) {
            throw new IllegalStateException("subject has no common name");
        }
        ASN1Encodable value = rdns[0].getFirst().getValue();
        return value instanceof ASN1String ? ((ASN1String) value).getString() : value.toString();
    }

    private static Set<String> subjectAlternativeNames(X509Certificate certificate) throws IOException {
        Set<String> out = new HashSet<>();
        byte[] raw = certificate.getExtensionValue(Extension.subjectAlternativeName.getId());
        if (raw == null) {
            return out;
        }
        GeneralNames names = GeneralNames.getInstance(ASN1OctetString.getInstance(raw).getOctets());
        for (GeneralName name : names.getNames()) {
            if (name.getTagNo() == GeneralName.iPAddress) {
                out.add(IpAddressText.format(ASN1OctetString.getInstance(name.getName()).getOctets()));
            } else if (name.getName() instanceof ASN1String) {
                out.add(((ASN1String) name.getName()).getString());
            } else {
                out.add(name.getName().toString());
            }
        }
        return out;
    }

    /**
     * Writes one role into a NEW private directory (mode 0700, files 0600), never overwriting.
     *
     * @param bundle validated bundle
     * @param role role to materialize
     * @param directory directory to create (must not exist)
     * @return path of the written {@code profile.json}
     * @throws LinkProfileError when the bundle or role is invalid
     * @throws IOException when the directory exists or a file cannot be written
     */
    public static Path materializeRole(Map<String, Object> bundle, String role, Path directory) throws IOException {
        validateBundle(bundle);
        if (!LinkProfileModule.ROLES.contains(role)) {
            throw new LinkProfileError("unknown role");
        }
        createPrivateDirectory(directory);
        Map<String, Object> files = PyCompat.asMap(PyCompat.asMap(bundle.get("materials")).get(role));
        for (Map.Entry<String, Object> entry : files.entrySet()) {
            byte[] content = ((String) entry.getValue()).getBytes(StandardCharsets.UTF_8);
            writeExclusive(directory.resolve(entry.getKey()), content, "rw-------");
        }
        return directory.resolve("profile.json");
    }

    /**
     * {@code Path.mkdir(mode=0o700)}.
     *
     * @param directory directory to create
     * @throws IOException when it exists or cannot be created
     */
    static void createPrivateDirectory(Path directory) throws IOException {
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
        } catch (UnsupportedOperationException exc) {
            Files.createDirectory(directory);
        }
    }

    /**
     * {@code os.open(path, O_WRONLY | O_CREAT | O_EXCL, mode)} followed by a full write and fsync.
     *
     * @param path file to create
     * @param data content
     * @param permissions POSIX permission string, e.g. {@code rw-------}
     * @throws IOException when the file exists or cannot be written
     */
    static void writeExclusive(Path path, byte[] data, String permissions) throws IOException {
        Set<StandardOpenOption> options = Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
        FileAttribute<?> attribute = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions));
        SeekableByteChannel channel;
        try {
            channel = Files.newByteChannel(path, options, attribute);
        } catch (UnsupportedOperationException exc) {
            channel = Files.newByteChannel(path, options);
        }
        try (SeekableByteChannel open = channel) {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                open.write(buffer);
            }
            if (open instanceof java.nio.channels.FileChannel) {
                ((java.nio.channels.FileChannel) open).force(true);
            }
        }
    }
}
