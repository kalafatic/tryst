package eu.kalafatic.tryst.evo.integration.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KEM;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * TEIP-SEC cryptographic support for the TRYST client: standardized JDK 25 JCA primitives
 * (ML-KEM-768, X25519, ML-DSA-65, AES-256-GCM, HKDF-SHA-384 over HmacSHA384), the
 * compatible identity store and the pinned installation-root trust.
 *
 * <p>This is a protocol implementation, not a second identity authority: each TRYST
 * installation manages only its own component identity, while the EVO installation root
 * remains the single issuer of trust documents.</p>
 */
public final class TeipCryptoSupport {

    static final String PROTOCOL = "TEIP-SEC";
    static final String VERSION = "1.1";
    static final String SERVICE_TEIP = "teip";
    static final String SERVICE_MCP = "mcp";
    static final String ALGORITHM_SUITE =
            "ML-KEM-768|X25519|ML-DSA-65|AES-256-GCM|HKDF-SHA-384";
    static final String KEM_ALGORITHM = "ML-KEM-768";
    static final String DH = "X25519";
    static final String SIG = "ML-DSA-65";
    static final String AEAD = "AES/GCM/NoPadding";
    static final int NONCE_LENGTH = 12;
    static final int KEY_LENGTH = 32;
    static final long IDENTITY_LIFETIME_MILLIS = 365L * 24 * 60 * 60 * 1000;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER =
            Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    private TeipCryptoSupport() {
    }

    // ---- encodings ---------------------------------------------------------

    public static String b64(byte[] value) {
        return value == null ? "" : URL_ENCODER.encodeToString(value);
    }

    static byte[] unb64(String value) {
        if (value == null || value.isBlank()) {
            return new byte[0];
        }
        return URL_DECODER.decode(value.trim());
    }

    public static byte[] utf8(String value) {
        return value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] randomBytes(int length) {
        byte[] buffer = new byte[length];
        RANDOM.nextBytes(buffer);
        return buffer;
    }

    static String opaqueId(int bytes) {
        return b64(randomBytes(bytes));
    }

    static byte[] sha384(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-384");
            for (byte[] part : parts) {
                if (part != null) {
                    digest.update(part);
                }
            }
            return digest.digest();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-384 unavailable: " + e.getMessage(), e);
        }
    }

    static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) {
            total += part == null ? 0 : part.length;
        }
        byte[] result = new byte[total];
        int offset = 0;
        for (byte[] part : parts) {
            if (part != null) {
                System.arraycopy(part, 0, result, offset, part.length);
                offset += part.length;
            }
        }
        return result;
    }

    static String canonical(String... lines) {
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            if (line != null && line.indexOf('\n') >= 0) {
                throw new IllegalArgumentException("Canonical value contains a newline");
            }
            builder.append(line == null ? "" : line).append('\n');
        }
        return builder.toString();
    }

    static boolean validId(String value) {
        return value != null && value.matches("[A-Za-z0-9._:-]{1,128}");
    }

    static boolean validService(String service) {
        return service != null && service.matches("[a-z0-9:_-]{1,32}");
    }

    static String requestAad(String service, String sessionId, String nonceB64,
            long timestamp) {
        return canonical("TEIP-SEC/1.1", "request", service, sessionId, nonceB64,
                Long.toString(timestamp));
    }

    static String responseAad(String service, String sessionId, String requestNonceB64,
            String responseNonceB64) {
        return canonical("TEIP-SEC/1.1", "response", service, sessionId,
                requestNonceB64, responseNonceB64);
    }

    static String handshakeRequestTranscript(String service, String clientId,
            String component, String signingPublicKey, String exchangePublicKey,
            String kemPublic, String dhPublic, String clientNonce, long timestamp) {
        return canonical("TEIP-SEC/1.1", "handshake-request", service, clientId,
                component, signingPublicKey, exchangePublicKey, kemPublic, dhPublic,
                clientNonce, Long.toString(timestamp), ALGORITHM_SUITE);
    }

    static String handshakeResponseTranscript(String service, String clientId,
            String serverId, String sessionId, String clientNonce, String kemPublic,
            String dhPublic, String serverKemCiphertext, String serverDhPublic,
            String serverNonce, long expiresAt) {
        return canonical("TEIP-SEC/1.1", "handshake-response", service, clientId,
                serverId, sessionId, clientNonce, kemPublic, dhPublic,
                serverKemCiphertext, serverDhPublic, serverNonce,
                Long.toString(expiresAt), ALGORITHM_SUITE);
    }

    static String keyLabel(String service, String direction) {
        return "TEIP-SEC/1.1 " + service + " " + direction + " key";
    }

    static byte[] sessionSalt(String service, byte[] clientNonce, byte[] serverNonce,
            String sessionId) {
        return sha384(utf8("TEIP-SEC/1.1 salt"), utf8(service), clientNonce,
                serverNonce, utf8(sessionId), utf8(ALGORITHM_SUITE));
    }

    static boolean constantTimeEquals(String first, String second) {
        if (first == null || second == null) {
            return false;
        }
        return MessageDigest.isEqual(first.getBytes(StandardCharsets.UTF_8),
                second.getBytes(StandardCharsets.UTF_8));
    }

    // ---- key exchange / signatures ----------------------------------------

    static KeyPair generateKemKeyPair() throws Exception {
        return KeyPairGenerator.getInstance(KEM_ALGORITHM).generateKeyPair();
    }

    static KeyPair generateDhKeyPair() throws Exception {
        return KeyPairGenerator.getInstance(DH).generateKeyPair();
    }

    static KeyPair generateSigningKeyPair() throws Exception {
        return KeyPairGenerator.getInstance(SIG).generateKeyPair();
    }

    static KEM.Encapsulated encapsulate(PublicKey publicKey) throws Exception {
        return javax.crypto.KEM.getInstance(KEM_ALGORITHM).newEncapsulator(publicKey).encapsulate();
    }

    static byte[] decapsulate(PrivateKey privateKey, byte[] ciphertext) throws Exception {
        return javax.crypto.KEM.getInstance(KEM_ALGORITHM).newDecapsulator(privateKey)
                .decapsulate(ciphertext).getEncoded();
    }

    static byte[] agree(PrivateKey privateKey, PublicKey peer) throws Exception {
        KeyAgreement agreement = KeyAgreement.getInstance(DH);
        agreement.init(privateKey);
        agreement.doPhase(peer, true);
        byte[] secret = agreement.generateSecret();
        if (secret == null || secret.length != 32) {
            throw new IllegalStateException("Invalid X25519 shared secret length");
        }
        boolean allZero = true;
        for (byte b : secret) {
            if (b != 0) {
                allZero = false;
                break;
            }
        }
        if (allZero) {
            throw new IllegalStateException(
                    "X25519 key agreement produced an all-zero shared secret");
        }
        return secret;
    }

    static byte[] hkdf(byte[] ikm, byte[] salt, String info, int length) {
        try {
            Mac mac = Mac.getInstance("HmacSHA384");
            byte[] effectiveSalt = salt == null || salt.length == 0 ? new byte[48] : salt;
            mac.init(new SecretKeySpec(effectiveSalt, "HmacSHA384"));
            byte[] prk = mac.doFinal(ikm == null ? new byte[0] : ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA384"));
            byte[] infoBytes = utf8(info);
            byte[] output = new byte[length];
            byte[] previous = new byte[0];
            int offset = 0;
            int counter = 1;
            while (offset < length) {
                mac.update(previous);
                mac.update(infoBytes);
                mac.update((byte) counter);
                previous = mac.doFinal();
                int chunk = Math.min(previous.length, length - offset);
                System.arraycopy(previous, 0, output, offset, chunk);
                offset += chunk;
                counter++;
            }
            return output;
        } catch (Exception e) {
            throw new IllegalStateException("HKDF-SHA-384 failed: " + e.getMessage(), e);
        }
    }

    public static byte[] sign(PrivateKey key, byte[] data) throws Exception {
        Signature signature = Signature.getInstance(SIG);
        signature.initSign(key);
        signature.update(data);
        return signature.sign();
    }

    static boolean verify(PublicKey key, byte[] data, byte[] signatureBytes) {
        try {
            Signature signature = Signature.getInstance(SIG);
            signature.initVerify(key);
            signature.update(data);
            return signature.verify(signatureBytes);
        } catch (Exception e) {
            return false;
        }
    }

    static PublicKey decodePublic(String algorithm, byte[] encoded) throws Exception {
        return KeyFactory.getInstance(algorithm)
                .generatePublic(new X509EncodedKeySpec(encoded));
    }

    static PrivateKey decodePrivate(String algorithm, byte[] encoded) throws Exception {
        return KeyFactory.getInstance(algorithm)
                .generatePrivate(new PKCS8EncodedKeySpec(encoded));
    }

    // ---- AEAD --------------------------------------------------------------

    public static SecretKey aesKey(byte[] raw) {
        return new SecretKeySpec(raw, "AES");
    }

    static byte[] encrypt(SecretKey key, byte[] nonce, byte[] aad, byte[] plaintext)
            throws Exception {
        Cipher cipher = Cipher.getInstance(AEAD);
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(plaintext);
    }

    static byte[] decrypt(SecretKey key, byte[] nonce, byte[] aad, byte[] ciphertext)
            throws Exception {
        Cipher cipher = Cipher.getInstance(AEAD);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(ciphertext);
    }

    public static byte[] seal(SecretKey key, byte[] aad, byte[] plaintext) throws Exception {
        byte[] nonce = randomBytes(NONCE_LENGTH);
        return concat(nonce, encrypt(key, nonce, aad, plaintext));
    }

    static byte[] envelopeNonce(byte[] envelope) {
        if (envelope == null || envelope.length <= NONCE_LENGTH) {
            throw new IllegalArgumentException("TEIP envelope is too short");
        }
        byte[] nonce = new byte[NONCE_LENGTH];
        System.arraycopy(envelope, 0, nonce, 0, NONCE_LENGTH);
        return nonce;
    }

    public static byte[] open(SecretKey key, byte[] aad, byte[] envelope) throws Exception {
        byte[] nonce = envelopeNonce(envelope);
        byte[] ciphertext = new byte[envelope.length - NONCE_LENGTH];
        System.arraycopy(envelope, NONCE_LENGTH, ciphertext, 0, ciphertext.length);
        return decrypt(key, nonce, aad, ciphertext);
    }

    // ---- identity ----------------------------------------------------------

    /** A component identity with its in-memory private keys. */
    public static final class Identity {
        public String id;
        public String component;
        long serial;
        long createdAt;
        long notBefore;
        long notAfter;
        public String signingPublicKey;
        public String exchangePublicKey;
        public PrivateKey signingPrivate;
        public PrivateKey exchangePrivate;

        PublicKey signingPublic() throws Exception {
            return decodePublic(SIG, unb64(signingPublicKey));
        }
    }

    /** Loads or creates the component identity, encrypting private keys at rest. */
    public static Identity loadOrCreateIdentity(Path home, String component) throws Exception {
        Path directory = home.resolve("identity").resolve(component);
        Files.createDirectories(directory);
        restrict(directory, true);
        Path metadata = directory.resolve("identity.json");
        Identity identity = new Identity();
        identity.component = component;
        long now = System.currentTimeMillis();
        if (Files.isRegularFile(metadata)) {
            String json = Files.readString(metadata, StandardCharsets.UTF_8);
            identity.id = jsonString(json, "id");
            identity.component = jsonString(json, "component");
            identity.signingPublicKey = jsonString(json, "signingPublicKey");
            identity.exchangePublicKey = jsonString(json, "exchangePublicKey");
            identity.serial = jsonLong(json, "serial", 1L);
            identity.createdAt = jsonLong(json, "createdAt", now);
            identity.notBefore = jsonLong(json, "notBefore", now);
            identity.notAfter = jsonLong(json, "notAfter", now + IDENTITY_LIFETIME_MILLIS);
            byte[] signing = readEncrypted(directory, "signing.key", home,
                    component + "|signing");
            byte[] exchange = readEncrypted(directory, "exchange.key", home,
                    component + "|exchange");
            identity.signingPrivate = decodePrivate(SIG, signing);
            identity.exchangePrivate = decodePrivate(DH, exchange);
            if (identity.notAfter > 0 && now >= identity.notAfter) {
                return createIdentity(home, directory, component, identity.id,
                        identity.serial + 1);
            }
            return identity;
        }
        return createIdentity(home, directory, component, null, 1L);
    }

    /** Loads an existing component identity without creating one, or returns null. */
    public static Identity loadIdentity(Path home, String component) {
        Path directory = home.resolve("identity").resolve(component);
        Path metadata = directory.resolve("identity.json");
        if (!Files.isRegularFile(metadata)) {
            return null;
        }
        try {
            String json = Files.readString(metadata, StandardCharsets.UTF_8);
            Identity identity = new Identity();
            identity.id = jsonString(json, "id");
            identity.component = jsonStringOr(json, "component", component);
            identity.signingPublicKey = jsonString(json, "signingPublicKey");
            identity.exchangePublicKey = jsonString(json, "exchangePublicKey");
            identity.serial = jsonLong(json, "serial", 1L);
            identity.createdAt = jsonLong(json, "createdAt", 0L);
            identity.notBefore = jsonLong(json, "notBefore", 0L);
            identity.notAfter = jsonLong(json, "notAfter", Long.MAX_VALUE);
            identity.signingPrivate = decodePrivate(SIG, readEncrypted(directory,
                    "signing.key", home, component + "|signing"));
            identity.exchangePrivate = decodePrivate(DH, readEncrypted(directory,
                    "exchange.key", home, component + "|exchange"));
            return identity;
        } catch (Exception e) {
            return null;
        }
    }

    /** Serializes a public identity document (the signed form used on the wire). */
    public static String identityJson(Identity identity, String issuer, String signature) {
        StringBuilder json = new StringBuilder("{");
        append(json, "id", identity.id);
        append(json, "component", identity.component);
        append(json, "signingPublicKey", identity.signingPublicKey);
        append(json, "exchangePublicKey", identity.exchangePublicKey);
        number(json, "serial", identity.serial);
        number(json, "createdAt", identity.createdAt);
        number(json, "notBefore", identity.notBefore);
        number(json, "notAfter", identity.notAfter);
        append(json, "roles", "teip-node");
        append(json, "issuer", issuer == null ? "" : issuer);
        append(json, "signature", signature == null ? "" : signature);
        json.setLength(json.length() - 1);
        json.append('}');
        return json.toString();
    }

    private static Identity createIdentity(Path home, Path directory, String component,
            String existingId, long serial) throws Exception {
        KeyPair signing = generateSigningKeyPair();
        KeyPair exchange = generateDhKeyPair();
        long now = System.currentTimeMillis();
        Identity identity = new Identity();
        identity.id = existingId == null || existingId.isBlank()
                ? component + "-" + opaqueId(12) : existingId;
        identity.component = component;
        identity.serial = serial;
        identity.createdAt = now;
        identity.notBefore = now;
        identity.notAfter = now + IDENTITY_LIFETIME_MILLIS;
        identity.signingPublicKey = b64(signing.getPublic().getEncoded());
        identity.exchangePublicKey = b64(exchange.getPublic().getEncoded());
        identity.signingPrivate = signing.getPrivate();
        identity.exchangePrivate = exchange.getPrivate();

        writeEncrypted(directory, "signing.key", home, component + "|signing",
                signing.getPrivate().getEncoded());
        writeEncrypted(directory, "exchange.key", home, component + "|exchange",
                exchange.getPrivate().getEncoded());
        StringBuilder json = new StringBuilder("{");
        append(json, "id", identity.id);
        append(json, "component", identity.component);
        append(json, "signingPublicKey", identity.signingPublicKey);
        append(json, "exchangePublicKey", identity.exchangePublicKey);
        number(json, "serial", identity.serial);
        number(json, "createdAt", identity.createdAt);
        number(json, "notBefore", identity.notBefore);
        number(json, "notAfter", identity.notAfter);
        append(json, "roles", "teip-node");
        json.setLength(json.length() - 1);
        json.append('}');
        Path metadata = directory.resolve("identity.json");
        Files.writeString(metadata, json.toString(), StandardCharsets.UTF_8);
        restrict(metadata, false);
        return identity;
    }

    private static void writeEncrypted(Path directory, String fileName, Path home,
            String aad, byte[] cleartext) throws Exception {
        byte[] nonce = randomBytes(NONCE_LENGTH);
        byte[] ciphertext = encrypt(storageKey(home), nonce, utf8(aad), cleartext);
        StringBuilder json = new StringBuilder("{");
        append(json, "v", "1");
        append(json, "iv", b64(nonce));
        append(json, "ct", b64(ciphertext));
        json.setLength(json.length() - 1);
        json.append('}');
        Path file = directory.resolve(fileName);
        Files.writeString(file, json.toString(), StandardCharsets.UTF_8);
        restrict(file, false);
    }

    private static byte[] readEncrypted(Path directory, String fileName, Path home,
            String aad) throws Exception {
        String json = Files.readString(directory.resolve(fileName),
                StandardCharsets.UTF_8);
        return decrypt(storageKey(home), unb64(jsonString(json, "iv")), utf8(aad),
                unb64(jsonString(json, "ct")));
    }

    private static SecretKey storageKey(Path home) throws Exception {
        Path secretFile = home.resolve("secret.key");
        byte[] secret;
        if (Files.isRegularFile(secretFile)) {
            secret = unb64(Files.readString(secretFile, StandardCharsets.UTF_8).trim());
        } else {
            Files.createDirectories(home);
            secret = randomBytes(32);
            Files.writeString(secretFile, b64(secret), StandardCharsets.UTF_8);
            restrict(secretFile, false);
        }
        byte[] derived = hkdf(secret,
                sha384(utf8("TEIP-SEC/1.0 at-rest salt")),
                "TEIP-SEC/1.0 identity at-rest key", KEY_LENGTH);
        return aesKey(derived);
    }

    // ---- trust -------------------------------------------------------------

    /** The pinned installation root document (public only). */
    static final class Root {
        public String id;
        public String signingPublicKey;
        public String exchangePublicKey;
        long serial;
        long createdAt;
        long notBefore;
        long notAfter;
        String roles;
        String issuer;
        String signature;
    }

    static Root readRoot(Path home) {
        Path file = home.resolve("trust").resolve("installation-root.json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return parseRoot(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    static Root parseRoot(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            Root root = new Root();
            root.id = jsonString(json, "id");
            root.signingPublicKey = jsonString(json, "signingPublicKey");
            root.exchangePublicKey = jsonString(json, "exchangePublicKey");
            root.serial = jsonLong(json, "serial", 1L);
            root.createdAt = jsonLong(json, "createdAt", 0L);
            root.notBefore = jsonLong(json, "notBefore", 0L);
            root.notAfter = jsonLong(json, "notAfter", Long.MAX_VALUE);
            root.roles = jsonStringOr(json, "roles", "teip-node");
            root.issuer = jsonStringOr(json, "issuer", "");
            root.signature = jsonStringOr(json, "signature", "");
            return root;
        } catch (Exception e) {
            return null;
        }
    }

    /** True when the two root documents share the same signing key. */
    static boolean sameRootKey(Root first, Root second) {
        return first != null && second != null
                && constantTimeEquals(first.signingPublicKey, second.signingPublicKey);
    }

    /**
     * Verifies a responder identity against the pinned root, accepting exactly one
     * authorized root rollover: the presented root must be signed by the pinned root and
     * the server identity must be signed by the presented root.
     */
    static boolean verifyResponder(Root pinned, String serverDocument,
            String presentedRootJson, String previousRootJson) {
        if (pinned == null || serverDocument == null) {
            return false;
        }
        Root effective;
        if (presentedRootJson == null || presentedRootJson.isBlank()) {
            effective = pinned;
        } else {
            Root presented = parseRoot(presentedRootJson);
            if (presented == null) {
                return false;
            }
            if (sameRootKey(presented, pinned)) {
                effective = presented;
            } else {
                Root previous = parseRoot(previousRootJson);
                if (previous == null || !sameRootKey(previous, pinned)) {
                    return false;
                }
                if (!issuedBy(previous, presentedRootJson)) {
                    return false;
                }
                effective = presented;
            }
        }
        return issuedBy(effective, serverDocument) && validAt(serverDocument);
    }

    private static boolean issuedBy(Root root, String documentJson) {
        if (root == null || documentJson == null) {
            return false;
        }
        long notBefore = jsonLong(documentJson, "notBefore", 0L);
        long notAfter = jsonLong(documentJson, "notAfter", Long.MAX_VALUE);
        long now = System.currentTimeMillis();
        if (notBefore > now || now >= notAfter) {
            return false;
        }
        String issuer = jsonStringOr(documentJson, "issuer", "");
        String id = jsonString(documentJson, "id");
        if (!"installation-root".equals(id) && !"installation-root".equals(issuer)) {
            return false;
        }
        try {
            PublicKey key = decodePublic(SIG, unb64(root.signingPublicKey));
            return verify(key, identityPayload(documentJson),
                    unb64(jsonStringOr(documentJson, "signature", "")));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean validAt(String documentJson) {
        long now = System.currentTimeMillis();
        return jsonLong(documentJson, "notBefore", 0L) <= now
                && now < jsonLong(documentJson, "notAfter", Long.MAX_VALUE);
    }

    /** Verifies that {@code documentJson} is issued by the pinned root. */
    static boolean verifyIssuedByRoot(Root root, String documentJson) {
        return issuedBy(root, documentJson);
    }

    public static byte[] identityPayload(String documentJson) {
        return utf8(canonical("TEIP-SEC/1.0", "identity",
                jsonString(documentJson, "id"),
                jsonStringOr(documentJson, "component", ""),
                jsonString(documentJson, "signingPublicKey"),
                jsonString(documentJson, "exchangePublicKey"),
                Long.toString(jsonLong(documentJson, "serial", 1L)),
                Long.toString(jsonLong(documentJson, "createdAt", 0L)),
                Long.toString(jsonLong(documentJson, "notBefore", 0L)),
                Long.toString(jsonLong(documentJson, "notAfter", Long.MAX_VALUE)),
                jsonStringOr(documentJson, "roles", "teip-node"),
                jsonStringOr(documentJson, "issuer", "")));
    }

    /** Reads the local (same installation) enrollment token without creating one. */
    static String localEnrollmentToken(Path home) {
        Path file = home.resolve("trust").resolve("local-enrollment.token");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            String token = Files.readString(file, StandardCharsets.UTF_8).trim();
            return token.isBlank() ? null : token;
        } catch (IOException e) {
            return null;
        }
    }

    // ---- minimal JSON helpers (no external dependency in this bundle) -----

    public static String jsonString(String json, String field) {
        return jsonStringOr(json, field, "");
    }

    static String jsonStringOr(String json, String field, String fallback) {
        if (json == null) {
            return fallback;
        }
        String key = "\"" + field + "\"";
        int index = json.indexOf(key);
        if (index < 0) {
            return fallback;
        }
        int colon = json.indexOf(':', index + key.length());
        if (colon < 0) {
            return fallback;
        }
        int start = json.indexOf('"', colon + 1);
        if (start < 0) {
            return fallback;
        }
        StringBuilder value = new StringBuilder();
        boolean escaped = false;
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaped) {
                switch (c) {
                    case 'n' -> value.append('\n');
                    case 't' -> value.append('\t');
                    case 'r' -> value.append('\r');
                    default -> value.append(c);
                }
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                return value.toString();
            } else {
                value.append(c);
            }
        }
        return fallback;
    }

    static long jsonLong(String json, String field, long fallback) {
        if (json == null) {
            return fallback;
        }
        String key = "\"" + field + "\"";
        int index = json.indexOf(key);
        if (index < 0) {
            return fallback;
        }
        int colon = json.indexOf(':', index + key.length());
        if (colon < 0) {
            return fallback;
        }
        int start = colon + 1;
        while (start < json.length() && Character.isWhitespace(json.charAt(start))) {
            start++;
        }
        int end = start;
        while (end < json.length()
                && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
            end++;
        }
        try {
            return Long.parseLong(json.substring(start, end));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Extracts a nested JSON object value by field name (balanced braces). */
    static String jsonObject(String json, String field) {
        if (json == null) {
            return null;
        }
        String key = "\"" + field + "\"";
        int index = json.indexOf(key);
        if (index < 0) {
            return null;
        }
        int brace = json.indexOf('{', index + key.length());
        if (brace < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = brace; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return json.substring(brace, i + 1);
                }
            }
        }
        return null;
    }

    /**
     * Returns the string value of a field that is a direct member of the top-level object.
     * Nested objects (for example {@code algorithms.signature}) are ignored, which matters
     * because JSON object member order is not stable across implementations.
     */
    static String jsonTopLevelString(String json, String field) {
        Object value = topLevelValue(json, field, true);
        return value instanceof String string ? string : "";
    }

    /** Returns the numeric value of a direct top-level field, or the fallback. */
    static long jsonTopLevelLong(String json, String field, long fallback) {
        Object value = topLevelValue(json, field, false);
        return value instanceof Number number ? number.longValue() : fallback;
    }

    /** Returns the object value of a direct top-level field, or null. */
    static String jsonTopLevelObject(String json, String field) {
        if (json == null) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        String key = null;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                StringBuilder builder = new StringBuilder();
                int j = i + 1;
                boolean escape = false;
                for (; j < json.length(); j++) {
                    char d = json.charAt(j);
                    if (escape) {
                        builder.append(d);
                        escape = false;
                    } else if (d == '\\') {
                        escape = true;
                    } else if (d == '"') {
                        break;
                    } else {
                        builder.append(d);
                    }
                }
                i = j;
                if (depth == 1) {
                    int k = j + 1;
                    while (k < json.length() && Character.isWhitespace(json.charAt(k))) {
                        k++;
                    }
                    if (k < json.length() && json.charAt(k) == ':') {
                        key = builder.toString();
                        continue;
                    }
                    if (field.equals(key)) {
                        return null;
                    }
                }
                continue;
            }
            if (c == '{' || c == '[') {
                if (depth == 1 && field.equals(key) && c == '{') {
                    int end = matchingBrace(json, i);
                    return end > i ? json.substring(i, end + 1) : null;
                }
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
                key = null;
            }
        }
        return null;
    }

    private static int matchingBrace(String json, int open) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = open; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static Object topLevelValue(String json, String field, boolean string) {
        if (json == null) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        String key = null;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                StringBuilder builder = new StringBuilder();
                int j = i + 1;
                boolean escape = false;
                for (; j < json.length(); j++) {
                    char d = json.charAt(j);
                    if (escape) {
                        builder.append(d);
                        escape = false;
                    } else if (d == '\\') {
                        escape = true;
                    } else if (d == '"') {
                        break;
                    } else {
                        builder.append(d);
                    }
                }
                i = j;
                if (depth == 1) {
                    int k = j + 1;
                    while (k < json.length() && Character.isWhitespace(json.charAt(k))) {
                        k++;
                    }
                    if (k < json.length() && json.charAt(k) == ':') {
                        key = builder.toString();
                        continue;
                    }
                    if (field.equals(key)) {
                        return builder.toString();
                    }
                }
                continue;
            }
            if (c == '{' || c == '[') {
                depth++;
                continue;
            }
            if (c == '}' || c == ']') {
                depth--;
                key = null;
                continue;
            }
            if (!string && depth == 1 && field.equals(key)
                    && (Character.isDigit(c) || c == '-')) {
                int end = i;
                while (end < json.length()
                        && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
                    end++;
                }
                try {
                    return Long.parseLong(json.substring(i, end));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
        }
        return null;
    }

    static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static void append(StringBuilder json, String key, String value) {
        json.append('"').append(escape(key)).append("\":\"")
                .append(escape(value)).append("\",");
    }

    private static void number(StringBuilder json, String key, long value) {
        json.append('"').append(escape(key)).append("\":").append(value).append(',');
    }

    static void restrict(Path path, boolean directory) {
        try {
            Set<PosixFilePermission> permissions = directory
                    ? EnumSet.of(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE)
                    : EnumSet.of(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(path, permissions);
        } catch (UnsupportedOperationException | IOException e) {
            java.io.File file = path.toFile();
            file.setReadable(false, false);
            file.setWritable(false, false);
            file.setReadable(true, true);
            file.setWritable(true, true);
            if (directory) {
                file.setExecutable(false, false);
                file.setExecutable(true, true);
            }
        }
    }

    /** Exposed for the diagnostics test: expected owner-only file permissions. */
    public static Set<PosixFilePermission> ownerOnlyFilePermissions() {
        return PosixFilePermissions.fromString("rw-------");
    }
}
