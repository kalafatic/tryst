package eu.kalafatic.tryst.evo.integration.security;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.PublicKey;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.SecretKey;

import eu.kalafatic.tryst.core.log.TrystLog;

/**
 * TEIP-SEC 1.1 responder for the TRYST MCP service.
 *
 * <p>Identical protocol to the EVO responder (same transcripts, key schedule, envelope and
 * service binding), sharing {@link TeipCryptoSupport} instead of a parallel cryptographic
 * implementation. The responder is bound to the {@code mcp} service; a session cannot be
 * reused for TEIP execution calls.</p>
 *
 * <p>The responder signs its own identity document with the installation root when the
 * root private identity is available (the normal same-installation case). A remote TRYST
 * installation must have a pre-issued document under
 * {@code trust/issued/tryst-mcp-server.json}; otherwise the MCP surface fails closed with a
 * clear error instead of serving plaintext.</p>
 */
public final class TeipSecureMcpResponder {

    public static final String COMPONENT = "tryst-mcp-server";
    private static final String SERVICE = TeipCryptoSupport.SERVICE_MCP;
    private static final String ROOT_COMPONENT = "installation-root";

    private final Path home;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Trusted> trusted = new ConcurrentHashMap<>();
    private final Map<String, Deque<Long>> failureWindows = new ConcurrentHashMap<>();

    private volatile TeipCryptoSupport.Identity server;
    private volatile String serverDocument;
    private volatile String serverId;
    private volatile boolean initialized;
    private volatile long lastHandshakeAt;

    /** A verified, decrypted MCP request. */
    public TeipSecureMcpResponder() {
        this(TeipSecureTransport.home());
    }

    public TeipSecureMcpResponder(Path home) {
        this.home = home;
    }

    public record Opened(String sessionId, String nonce, String service, String method,
            String path, String body, String executionId, String correlationId,
            String authorization, long timestamp) {
    }

    private static final class Session {
        final String id;
        final String peerId;
        final SecretKey c2s;
        final SecretKey s2c;
        final long expiresAt;
        final AtomicLong messages = new AtomicLong();
        final Map<String, Long> seen = new ConcurrentHashMap<>();

        Session(String id, String peerId, SecretKey c2s, SecretKey s2c, long expiresAt) {
            this.id = id;
            this.peerId = peerId;
            this.c2s = c2s;
            this.s2c = s2c;
            this.expiresAt = expiresAt;
        }
    }

    private record Trusted(String id, String signingKey, String exchangeKey,
            long notAfter) {
    }

    public synchronized void ensureInitialized() throws TeipSecurityException {
        if (initialized) {
            return;
        }
        TeipCryptoSupport.Root root = TeipCryptoSupport.readRoot(home);
        if (root == null) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "TEIP installation root is not pinned in " + home.resolve("trust"));
        }
        TeipCryptoSupport.Identity current;
        try {
            current = TeipCryptoSupport.loadOrCreateIdentity(home, COMPONENT);
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "Cannot load or create the TRYST MCP identity: " + e.getMessage(), e);
        }
        TeipCryptoSupport.Identity rootIdentity = TeipCryptoSupport.loadIdentity(home,
                ROOT_COMPONENT);
        String document;
        if (rootIdentity != null && rootIdentity.signingPrivate != null) {
            try {
                String unsigned = TeipCryptoSupport.identityJson(current,
                        ROOT_COMPONENT, "");
                byte[] signature = TeipCryptoSupport.sign(rootIdentity.signingPrivate,
                        TeipCryptoSupport.identityPayload(unsigned));
                document = TeipCryptoSupport.identityJson(current, ROOT_COMPONENT,
                        TeipCryptoSupport.b64(signature));
            } catch (Exception e) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_IDENTITY_ERROR,
                        "Cannot sign the TRYST MCP identity: " + e.getMessage(), e);
            }
        } else {
            document = readIssuedDocument();
            if (document == null || !TeipCryptoSupport.verifyIssuedByRoot(root, document)) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_IDENTITY_ERROR,
                        "Remote TRYST MCP identity is not provisioned: place a root-signed"
                                + " document at " + issuedDocumentPath());
            }
            if (!TeipCryptoSupport.constantTimeEquals(
                    TeipCryptoSupport.jsonString(document, "id"), current.id)
                    || !TeipCryptoSupport.constantTimeEquals(
                            TeipCryptoSupport.jsonString(document, "signingPublicKey"),
                            current.signingPublicKey)
                    || !TeipCryptoSupport.constantTimeEquals(
                            TeipCryptoSupport.jsonString(document, "exchangePublicKey"),
                            current.exchangePublicKey)) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_IDENTITY_ERROR,
                        "The issued TRYST MCP identity does not match the local private keys");
            }
        }
        this.server = current;
        this.serverDocument = document;
        this.serverId = current.id;
        loadTrustIndex();
        this.initialized = true;
        TrystLog.info(TeipSecureMcpResponder.class,
                "TEIP-SEC MCP responder ready: " + serverId + " service=" + SERVICE
                        + " mode=" + mode());
    }

    /** Handles one secure handshake and returns the signed response JSON. */
    public String handleHandshake(String body, String remoteAddress)
            throws TeipSecurityException {
        ensureInitialized();
        prune();
        String json = body == null ? "{}" : body;
        String service = TeipCryptoSupport.jsonTopLevelString(json, "service");
        if (!SERVICE.equals(service)) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The TRYST MCP listener only accepts the 'mcp' service context");
        }
        String clientId = TeipCryptoSupport.jsonTopLevelString(json, "clientId");
        String clientComponent = TeipCryptoSupport.jsonTopLevelString(json,
                "component");
        if (!TeipCryptoSupport.validId(clientId)
                || !TeipCryptoSupport.validId(clientComponent)) {
            throw invalid("Invalid client identity in the handshake");
        }
        String signingKey = required(json, "signingPublicKey");
        String exchangeKey = required(json, "exchangePublicKey");
        String kemPublic = required(json, "kemPublic");
        String dhPublic = required(json, "dhPublic");
        String clientNonce = required(json, "nonce");
        long timestamp = TeipCryptoSupport.jsonTopLevelLong(json, "timestamp", 0L);
        String signature = required(json, "signature");
        long now = System.currentTimeMillis();
        enforceClockSkew(timestamp, now, "handshake");

        Trusted trust = trusted.get(clientId);
        if (trust == null) {
            rateLimit(remoteAddress);
            String token = TeipCryptoSupport.jsonTopLevelString(json,
                    "enrollmentToken");
            String localToken = TeipCryptoSupport.localEnrollmentToken(home);
            String configured = configuredToken();
            boolean localMatch = TeipCryptoSupport.constantTimeEquals(token, localToken);
            boolean configuredMatch = configured != null
                    && TeipCryptoSupport.constantTimeEquals(token, configured);
            if (!localMatch && !configuredMatch) {
                failure(remoteAddress);
                TrystLog.warn(TeipSecureMcpResponder.class,
                        "TEIP-SEC MCP handshake rejected: unknown peer " + clientId);
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_UNTRUSTED_PEER,
                        "Peer '" + clientId + "' is not trusted by the TRYST MCP listener");
            }
            trust = new Trusted(clientId, signingKey, exchangeKey, Long.MAX_VALUE);
            trusted.put(clientId, trust);
            persistTrust(trust);
        }
        if (trust.notAfter() <= now) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_PEER,
                    "Peer identity '" + clientId + "' is expired");
        }
        if (!TeipCryptoSupport.constantTimeEquals(trust.signingKey(), signingKey)
                || !TeipCryptoSupport.constantTimeEquals(trust.exchangeKey(),
                        exchangeKey)) {
            failure(remoteAddress);
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_PEER,
                    "Peer '" + clientId + "' presented a key that is not trusted");
        }
        byte[] transcript = TeipCryptoSupport.utf8(
                TeipCryptoSupport.handshakeRequestTranscript(SERVICE, clientId,
                        clientComponent, signingKey, exchangeKey, kemPublic, dhPublic,
                        clientNonce, timestamp));
        boolean verified;
        try {
            PublicKey publicKey = TeipCryptoSupport.decodePublic(
                    TeipCryptoSupport.SIG, TeipCryptoSupport.unb64(signingKey));
            verified = TeipCryptoSupport.verify(publicKey, transcript,
                    TeipCryptoSupport.unb64(signature));
        } catch (Exception e) {
            verified = false;
        }
        if (!verified) {
            failure(remoteAddress);
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                    "The handshake signature is invalid");
        }

        try {
            var serverDh = TeipCryptoSupport.generateDhKeyPair();
            var encapsulated = TeipCryptoSupport.encapsulate(
                    TeipCryptoSupport.decodePublic(TeipCryptoSupport.KEM_ALGORITHM,
                            TeipCryptoSupport.unb64(kemPublic)));
            byte[] dhSecret = TeipCryptoSupport.agree(serverDh.getPrivate(),
                    TeipCryptoSupport.decodePublic(TeipCryptoSupport.DH,
                            TeipCryptoSupport.unb64(dhPublic)));
            byte[] serverNonceBytes = TeipCryptoSupport.randomBytes(32);
            String serverNonce = TeipCryptoSupport.b64(serverNonceBytes);
            String sessionId = TeipCryptoSupport.opaqueId(24);
            long expiresAt = now + ttlSeconds() * 1000L;
            byte[] salt = TeipCryptoSupport.sessionSalt(SERVICE,
                    TeipCryptoSupport.unb64(clientNonce), serverNonceBytes, sessionId);
            byte[] ikm = TeipCryptoSupport.concat(
                    encapsulated.key().getEncoded(), dhSecret);
            SecretKey c2s = TeipCryptoSupport.aesKey(TeipCryptoSupport.hkdf(ikm, salt,
                    TeipCryptoSupport.keyLabel(SERVICE, "c2s"),
                    TeipCryptoSupport.KEY_LENGTH));
            SecretKey s2c = TeipCryptoSupport.aesKey(TeipCryptoSupport.hkdf(ikm, salt,
                    TeipCryptoSupport.keyLabel(SERVICE, "s2c"),
                    TeipCryptoSupport.KEY_LENGTH));
            String kemCiphertext = TeipCryptoSupport.b64(
                    encapsulated.encapsulation());
            String serverDhPublic = TeipCryptoSupport.b64(
                    serverDh.getPublic().getEncoded());
            byte[] responseTranscript = TeipCryptoSupport.utf8(
                    TeipCryptoSupport.handshakeResponseTranscript(SERVICE, clientId,
                            serverId, sessionId, clientNonce, kemPublic, dhPublic,
                            kemCiphertext, serverDhPublic, serverNonce, expiresAt));
            byte[] responseSignature = TeipCryptoSupport.sign(server.signingPrivate,
                    responseTranscript);
            sessions.put(sessionId, new Session(sessionId, clientId, c2s, s2c,
                    expiresAt));
            lastHandshakeAt = now;
            StringBuilder response = new StringBuilder("{");
            response.append(field("protocol", TeipCryptoSupport.PROTOCOL)).append(',');
            response.append(field("version", TeipCryptoSupport.VERSION)).append(',');
            response.append(field("service", SERVICE)).append(',');
            response.append(field("sessionId", sessionId)).append(',');
            response.append(field("serverId", serverId)).append(',');
            response.append(field("kemCiphertext", kemCiphertext)).append(',');
            response.append(field("dhPublic", serverDhPublic)).append(',');
            response.append(field("nonce", serverNonce)).append(',');
            response.append(field("mode",
                    mode().toUpperCase(java.util.Locale.ROOT))).append(',');
            response.append("\"timestamp\":").append(now).append(',');
            response.append("\"expiresAt\":").append(expiresAt).append(',');
            response.append(field("signature",
                    TeipCryptoSupport.b64(responseSignature))).append(',');
            response.append("\"serverIdentity\":").append(serverDocument).append(',');
            String rootDocument = readTrustDocument("installation-root.json");
            if (rootDocument != null) {
                response.append("\"rootIdentity\":").append(rootDocument).append(',');
            }
            String previousRoot = readTrustDocument(
                    "installation-root.previous.json");
            if (previousRoot != null) {
                response.append("\"previousRoot\":").append(previousRoot).append(',');
            }
            response.append(field("algorithmSuite",
                    TeipCryptoSupport.ALGORITHM_SUITE));
            response.append('}');
            return response.toString();
        } catch (TeipSecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                    "TEIP-SEC MCP session derivation failed: " + e.getMessage(), e);
        }
    }

    /** Opens and authenticates one encrypted request. */
    public Opened openRequest(String sessionId, String timestampHeader, String body)
            throws TeipSecurityException {
        ensureInitialized();
        Session session = sessionId == null ? null : sessions.get(sessionId);
        long now = System.currentTimeMillis();
        if (session == null) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNKNOWN_SESSION,
                    "Unknown TEIP-SEC MCP session; establish a new handshake");
        }
        if (now >= session.expiresAt) {
            sessions.remove(sessionId);
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_SESSION_EXPIRED,
                    "The TEIP-SEC MCP session has expired");
        }
        if (session.messages.get() >= maxMessages()) {
            sessions.remove(sessionId);
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_SESSION_EXPIRED,
                    "The TEIP-SEC MCP session requires rekeying");
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader == null ? ""
                    : timestampHeader.trim());
        } catch (NumberFormatException e) {
            throw invalid("Missing or invalid TEIP request timestamp");
        }
        enforceClockSkew(timestamp, now, "request");
        byte[] envelope;
        try {
            envelope = TeipCryptoSupport.unb64(body);
        } catch (RuntimeException e) {
            throw invalid("The TEIP secure envelope is not valid base64url");
        }
        if (envelope.length == 0 || envelope.length > 8L * 1024 * 1024) {
            throw invalid("The TEIP secure envelope has an invalid size");
        }
        String nonce = TeipCryptoSupport.b64(
                TeipCryptoSupport.envelopeNonce(envelope));
        byte[] plaintext;
        try {
            plaintext = TeipCryptoSupport.open(session.c2s,
                    TeipCryptoSupport.utf8(TeipCryptoSupport.requestAad(SERVICE,
                            sessionId, nonce, timestamp)), envelope);
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DECRYPTION_FAILED,
                    "The TEIP-SEC MCP request could not be authenticated", e);
        }
        long ttl = Math.max(1000L, session.expiresAt - now);
        if (session.seen.putIfAbsent(nonce, now + ttl) != null) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_REPLAY,
                    "The TEIP-SEC MCP request was already processed (replay)");
        }
        session.messages.incrementAndGet();
        String inner = new String(plaintext, StandardCharsets.UTF_8);
        if (!SERVICE.equals(TeipCryptoSupport.jsonTopLevelString(inner, "service"))) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The request service/context does not match the MCP session");
        }
        long innerTimestamp = TeipCryptoSupport.jsonTopLevelLong(inner, "timestamp",
                timestamp);
        enforceClockSkew(innerTimestamp, now, "inner request");
        return new Opened(sessionId, nonce, SERVICE,
                TeipCryptoSupport.jsonTopLevelString(inner, "method"),
                TeipCryptoSupport.jsonTopLevelString(inner, "path"),
                TeipCryptoSupport.jsonTopLevelString(inner, "body"),
                TeipCryptoSupport.jsonTopLevelString(inner, "executionId"),
                TeipCryptoSupport.jsonTopLevelString(inner, "correlationId"),
                TeipCryptoSupport.jsonTopLevelString(inner, "authorization"),
                innerTimestamp);
    }

    /** Seals a plaintext MCP response for the peer. */
    public String sealResponse(String sessionId, String requestNonce, int status,
            String body) throws TeipSecurityException {
        Session session = sessions.get(sessionId);
        if (session == null) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNKNOWN_SESSION,
                    "The TEIP-SEC MCP session is no longer available");
        }
        String outer = "{\"status\":" + status + ",\"body\":\""
                + TeipCryptoSupport.escape(body == null ? "" : body) + "\"}";
        byte[] nonce = TeipCryptoSupport.randomBytes(
                TeipCryptoSupport.NONCE_LENGTH);
        String nonceB64 = TeipCryptoSupport.b64(nonce);
        try {
            byte[] ciphertext = TeipCryptoSupport.encrypt(session.s2c, nonce,
                    TeipCryptoSupport.utf8(TeipCryptoSupport.responseAad(SERVICE,
                            sessionId, requestNonce, nonceB64)),
                    outer.getBytes(StandardCharsets.UTF_8));
            return TeipCryptoSupport.b64(TeipCryptoSupport.concat(nonce, ciphertext));
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DECRYPTION_FAILED,
                    "Cannot seal the TEIP-SEC MCP response: " + e.getMessage(), e);
        }
    }

    /** The authenticated peer id of a live session (null when unknown). */
    public String peerId(String sessionId) {
        Session session = sessionId == null ? null : sessions.get(sessionId);
        return session == null ? null : session.peerId;
    }

    public String status() {
        long now = System.currentTimeMillis();
        long active = sessions.values().stream().filter(s -> s.expiresAt > now).count();
        StringBuilder json = new StringBuilder("{");
        json.append(field("protocol", TeipCryptoSupport.PROTOCOL)).append(',');
        json.append(field("version", TeipCryptoSupport.VERSION)).append(',');
        json.append(field("service", SERVICE)).append(',');
        json.append(field("mode", mode())).append(',');
        json.append(field("component", COMPONENT)).append(',');
        json.append(field("identity", serverId == null ? "" : serverId)).append(',');
        json.append("\"trustedPeers\":").append(trusted.size()).append(',');
        json.append("\"activeSessions\":").append(active).append(',');
        json.append("\"lastHandshakeAt\":").append(lastHandshakeAt).append(',');
        json.append(field("algorithmSuite", TeipCryptoSupport.ALGORITHM_SUITE));
        json.append('}');
        return json.toString();
    }

    // ------------------------------------------------------------------
    // Trust index / tokens
    // ------------------------------------------------------------------

    private void loadTrustIndex() {
        loadIndex(home.resolve("trust").resolve("nodes.idx"));
        loadIndex(home.resolve("trust").resolve("clients.idx"));
    }

    private void loadIndex(Path file) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\t", -1);
                if (parts.length < 4 || parts[0].isBlank()) {
                    continue;
                }
                long notAfter;
                try {
                    notAfter = Long.parseLong(parts[3].trim());
                } catch (NumberFormatException e) {
                    notAfter = Long.MAX_VALUE;
                }
                trusted.putIfAbsent(parts[0].trim(), new Trusted(parts[0].trim(),
                        parts[1].trim(), parts[2].trim(), notAfter));
            }
        } catch (Exception e) {
            TrystLog.warn(TeipSecureMcpResponder.class,
                    "Cannot read trust index " + file + ": " + e.getMessage());
        }
    }

    private void persistTrust(Trusted trust) {
        Path file = home.resolve("trust").resolve("clients.idx");
        String line = trust.id() + "\t" + trust.signingKey() + "\t"
                + trust.exchangeKey() + "\t" + trust.notAfter() + "\t"
                + ROOT_COMPONENT + "\tENROLLED" + System.lineSeparator();
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            TeipCryptoSupport.restrict(file, false);
        } catch (Exception e) {
            TrystLog.warn(TeipSecureMcpResponder.class,
                    "Cannot persist the enrolled MCP peer: " + e.getMessage());
        }
    }

    private String readTrustDocument(String name) {
        Path file = home.resolve("trust").resolve(name);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return null;
        }
    }

    private String readIssuedDocument() {
        Path file = issuedDocumentPath();
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private Path issuedDocumentPath() {
        return home.resolve("trust").resolve("issued").resolve(COMPONENT + ".json");
    }

    private static String configuredToken() {
        String value = System.getProperty(TeipSecureTransport.TOKEN_PROPERTY);
        if (value == null || value.isBlank()) {
            value = System.getenv(TeipSecureTransport.TOKEN_ENV);
        }
        return value == null || value.isBlank() ? null : value.trim();
    }

    // ------------------------------------------------------------------
    // Policy / helpers
    // ------------------------------------------------------------------

    private String mode() {
        return TeipSecureTransport.mode();
    }

    private int ttlSeconds() {
        String mode = mode();
        if ("high-security".equals(mode) || "high_security".equals(mode)) {
            return 60;
        }
        if ("development".equals(mode)) {
            return 900;
        }
        return 300;
    }

    private int maxMessages() {
        return ("high-security".equals(mode()) || "high_security".equals(mode()))
                ? 100 : 1000;
    }

    private int skewSeconds() {
        if ("high-security".equals(mode()) || "high_security".equals(mode())) {
            return 30;
        }
        return "development".equals(mode()) ? 300 : 120;
    }

    private void prune() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
    }

    private void enforceClockSkew(long timestamp, long now, String context)
            throws TeipSecurityException {
        if (timestamp <= 0
                || Math.abs(now - timestamp) > skewSeconds() * 1000L) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                    "The " + context + " timestamp is outside the allowed clock skew");
        }
    }

    private void rateLimit(String remoteAddress) throws TeipSecurityException {
        if (remoteAddress == null) {
            return;
        }
        Deque<Long> window = failureWindows.computeIfAbsent(remoteAddress,
                key -> new ArrayDeque<>());
        long cutoff = System.currentTimeMillis() - 60_000L;
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() < cutoff) {
                window.pollFirst();
            }
            if (window.size() >= 20) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_UNTRUSTED_PEER,
                        "Too many failed TEIP-SEC enrollments from this peer; retry later");
            }
        }
    }

    private void failure(String remoteAddress) {
        if (remoteAddress == null) {
            return;
        }
        Deque<Long> window = failureWindows.computeIfAbsent(remoteAddress,
                key -> new ArrayDeque<>());
        synchronized (window) {
            window.addLast(System.currentTimeMillis());
        }
    }

    private static String required(String json, String field)
            throws TeipSecurityException {
        String value = TeipCryptoSupport.jsonTopLevelString(json, field);
        if (value.isBlank()) {
            throw invalid("Missing handshake field '" + field + "'");
        }
        return value;
    }

    private static String field(String name, String value) {
        return "\"" + TeipCryptoSupport.escape(name) + "\":\""
                + TeipCryptoSupport.escape(value) + "\"";
    }

    private static TeipSecurityException invalid(String message) {
        return new TeipSecurityException(
                TeipSecurityException.SECURITY_INVALID_HANDSHAKE, message);
    }
}
