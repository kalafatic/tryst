package eu.kalafatic.tryst.evo.integration.security;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

import javax.crypto.SecretKey;

import eu.kalafatic.tryst.core.log.TrystLog;

/**
 * TEIP-SEC 1.0 client transport used by the TRYST → EVO integration.
 *
 * <p>It establishes the hybrid ML-KEM-768 + X25519 session automatically, authenticates
 * the EVO responder against the pinned installation root, encrypts every TEIP operation
 * and decrypts every response. Sessions are rekeyed automatically; nothing ever downgrades
 * to plaintext silently.</p>
 *
 * <p>Configuration (system property first, environment second):</p>
 * <ul>
 *   <li>{@code tryst.teip.security.mode} / {@code TEIP_SECURITY_MODE} — default
 *       {@code standard}. Set {@code development} only for migration.</li>
 *   <li>{@code tryst.teip.identity.home} / {@code TEIP_IDENTITY_HOME} — default
 *       {@code ~/.evo/teip} (shared with the local EVO installation).</li>
 *   <li>{@code tryst.teip.enrollment.token} / {@code TEIP_ENROLLMENT_TOKEN} — optional;
 *       when absent the local (0600) enrollment token of the shared installation is used.</li>
 * </ul>
 */
public final class TeipSecureTransport {

    public static final String PROTOCOL = TeipCryptoSupport.PROTOCOL;
    public static final String VERSION = TeipCryptoSupport.VERSION;
    public static final String HANDSHAKE_PATH = "/teip/v1/secure/handshake";
    public static final String REQUEST_PATH = "/teip/v1/secure/request";
    public static final String SESSION_HEADER = "teip-session";
    public static final String TIMESTAMP_HEADER = "teip-timestamp";

    public static final String MODE_PROPERTY = "tryst.teip.security.mode";
    public static final String MODE_ENV = "TEIP_SECURITY_MODE";
    public static final String HOME_PROPERTY = "tryst.teip.identity.home";
    public static final String HOME_ENV = "TEIP_IDENTITY_HOME";
    public static final String TOKEN_PROPERTY = "tryst.teip.enrollment.token";
    public static final String TOKEN_ENV = "TEIP_ENROLLMENT_TOKEN";

    public record Response(int status, String body) {
    }

    private static final class Session {
        final String sessionId;
        final String service;
        final SecretKey clientToServer;
        final SecretKey serverToClient;
        final long expiresAt;

        Session(String sessionId, String service, SecretKey clientToServer,
                SecretKey serverToClient, long expiresAt) {
            this.sessionId = sessionId;
            this.service = service;
            this.clientToServer = clientToServer;
            this.serverToClient = serverToClient;
            this.expiresAt = expiresAt;
        }

        boolean isExpired(long now) {
            return now >= expiresAt;
        }
    }

    private final String endpoint;
    private final Duration timeout;
    private final HttpClient httpClient;
    private final Path home;
    private final String component;
    private final String service;

    private volatile TeipCryptoSupport.Identity identity;
    private volatile Session session;

    public TeipSecureTransport(String endpoint, Duration timeout) {
        this(endpoint, timeout, home(), component(), TeipCryptoSupport.SERVICE_TEIP);
    }

    public TeipSecureTransport(String endpoint, Duration timeout, Path home,
            String component) {
        this(endpoint, timeout, home, component, TeipCryptoSupport.SERVICE_TEIP);
    }

    /**
     * @param service the single protected service/context this transport is bound to
     *                ({@code teip}, {@code mcp}, …). Cross-service session reuse is
     *                impossible by construction.
     */
    public TeipSecureTransport(String endpoint, Duration timeout, Path home,
            String component, String service) {
        this.endpoint = endpoint.endsWith("/")
                ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.timeout = timeout == null ? Duration.ofSeconds(60) : timeout;
        this.home = home;
        this.component = component == null || component.isBlank()
                ? "tryst-client" : component;
        this.service = service == null || service.isBlank()
                ? TeipCryptoSupport.SERVICE_TEIP : service;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** The protected service this transport is bound to. */
    public String service() {
        return service;
    }

    /** True when the configured mode requires the secure envelope. */
    public static boolean enabled() {
        return !"development".equals(mode());
    }

    public static String mode() {
        String value = firstNonBlank(System.getProperty(MODE_PROPERTY),
                System.getenv(MODE_ENV));
        return value == null ? "standard" : value.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public static Path home() {
        String value = firstNonBlank(System.getProperty(HOME_PROPERTY),
                System.getenv(HOME_ENV));
        return value != null ? Path.of(value)
                : Path.of(System.getProperty("user.home"), ".evo", "teip");
    }

    private static String component() {
        return "tryst-client";
    }

    /**
     * Sends one TEIP operation through the secure envelope.
     */
    public Response send(String method, String path, String body, String bearerToken,
            String idempotencyKey) throws IOException, InterruptedException,
            TeipSecurityException {
        // Fail closed before any network activity when the responder cannot be verified.
        if (TeipCryptoSupport.readRoot(home) == null) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "No TEIP installation root is pinned in " + home.resolve("trust")
                            + "; the EVO installation must be reachable and its root"
                            + " public identity provisioned before a secure connection"
                            + " can be established");
        }
        try {
            return sendOnce(method, path, body, bearerToken, idempotencyKey);
        } catch (SessionExpired e) {
            synchronized (this) {
                session = null;
            }
            return sendOnce(method, path, body, bearerToken, idempotencyKey);
        }
    }

    public synchronized void invalidateSession() {
        session = null;
    }

    private Response sendOnce(String method, String path, String body, String bearerToken,
            String idempotencyKey) throws IOException, InterruptedException,
            TeipSecurityException {
        Session active = ensureSession(bearerToken);
        long timestamp = System.currentTimeMillis();
        String inner = "{" + field("service", service) + ","
                + field("method", method) + ","
                + field("path", path) + ","
                + field("body", body == null ? "" : body) + ","
                + field("nonce", TeipCryptoSupport.opaqueId(16)) + ","
                + "\"timestamp\":" + timestamp
                + (idempotencyKey == null || idempotencyKey.isBlank() ? ""
                        : "," + field("idempotencyKey", idempotencyKey))
                + "}";
        byte[] nonce = TeipCryptoSupport.randomBytes(TeipCryptoSupport.NONCE_LENGTH);
        String nonceB64 = TeipCryptoSupport.b64(nonce);
        byte[] envelope;
        try {
            envelope = TeipCryptoSupport.concat(nonce, TeipCryptoSupport.encrypt(
                    active.clientToServer, nonce,
                    TeipCryptoSupport.utf8(TeipCryptoSupport.requestAad(service,
                            active.sessionId, nonceB64, timestamp)),
                    inner.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "TEIP request encryption failed: " + e.getMessage(), e);
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint + REQUEST_PATH))
                .timeout(timeout)
                .header("Content-Type", "text/plain")
                .header(SESSION_HEADER, active.sessionId)
                .header(TIMESTAMP_HEADER, Long.toString(timestamp))
                .POST(HttpRequest.BodyPublishers.ofString(
                        TeipCryptoSupport.b64(envelope)));
        if (bearerToken != null && !bearerToken.isBlank()) {
            builder.header("Authorization", "Bearer " + bearerToken.trim());
        }
        HttpResponse<String> response = httpClient.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            TeipSecurityException failure = error(response);
            if (failure != null
                    && (TeipSecurityException.SECURITY_SESSION_EXPIRED
                            .equals(failure.code())
                            || TeipSecurityException.SECURITY_UNKNOWN_SESSION
                                    .equals(failure.code()))) {
                throw new SessionExpired();
            }
            throw failure != null ? failure
                    : new TeipSecurityException(
                            TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                            "TEIP secure transport rejected the request: HTTP "
                                    + response.statusCode() + " " + response.body());
        }
        byte[] sealed;
        try {
            sealed = TeipCryptoSupport.unb64(response.body());
        } catch (RuntimeException e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DECRYPTION_FAILED,
                    "The TEIP secure response is not valid base64url");
        }
        String responseNonce = TeipCryptoSupport.b64(
                TeipCryptoSupport.envelopeNonce(sealed));
        String outer;
        try {
            outer = new String(TeipCryptoSupport.open(active.serverToClient,
                    TeipCryptoSupport.utf8(TeipCryptoSupport.responseAad(service,
                            active.sessionId, nonceB64, responseNonce)), sealed),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DECRYPTION_FAILED,
                    "The TEIP secure response failed authentication", e);
        }
        return new Response((int) TeipCryptoSupport.jsonTopLevelLong(outer, "status", 500),
                TeipCryptoSupport.jsonTopLevelString(outer, "body"));
    }

    private Session ensureSession(String bearerToken) throws IOException,
            InterruptedException, TeipSecurityException {
        Session active = session;
        if (active != null && !active.isExpired(System.currentTimeMillis())) {
            return active;
        }
        synchronized (this) {
            active = session;
            if (active != null && !active.isExpired(System.currentTimeMillis())) {
                return active;
            }
            session = handshake(bearerToken);
            return session;
        }
    }

    private Session handshake(String bearerToken) throws IOException, InterruptedException,
            TeipSecurityException {
        TeipCryptoSupport.Identity material = identity();
        TeipCryptoSupport.Root root = TeipCryptoSupport.readRoot(home);
        if (root == null) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "No TEIP installation root is pinned in " + home.resolve("trust"));
        }
        var kem = generateKem();
        var dh = generateDh();
        byte[] clientNonceBytes = TeipCryptoSupport.randomBytes(32);
        String clientNonce = TeipCryptoSupport.b64(clientNonceBytes);
        long timestamp = System.currentTimeMillis();
        String kemPublic = TeipCryptoSupport.b64(kem.getPublic().getEncoded());
        String dhPublic = TeipCryptoSupport.b64(dh.getPublic().getEncoded());
        byte[] transcript = TeipCryptoSupport.utf8(
                TeipCryptoSupport.handshakeRequestTranscript(service, material.id,
                        material.component, material.signingPublicKey,
                        material.exchangePublicKey, kemPublic, dhPublic, clientNonce,
                        timestamp));
        byte[] signature;
        try {
            signature = TeipCryptoSupport.sign(material.signingPrivate, transcript);
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "TEIP client signature failed: " + e.getMessage(), e);
        }
        String token = configuredToken();
        if (token == null) {
            token = TeipCryptoSupport.localEnrollmentToken(home);
        }
        String request = "{" + field("protocol", PROTOCOL) + ","
                + field("version", VERSION) + ","
                + field("service", service) + ","
                + field("clientId", material.id) + ","
                + field("component", material.component) + ","
                + field("signingPublicKey", material.signingPublicKey) + ","
                + field("exchangePublicKey", material.exchangePublicKey) + ","
                + field("kemPublic", kemPublic) + ","
                + field("dhPublic", dhPublic) + ","
                + field("nonce", clientNonce) + ","
                + "\"timestamp\":" + timestamp + ","
                + field("signature", TeipCryptoSupport.b64(signature))
                + (token == null ? "" : "," + field("enrollmentToken", token))
                + "}";

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint + HANDSHAKE_PATH))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request));
        if (bearerToken != null && !bearerToken.isBlank()) {
            builder.header("Authorization", "Bearer " + bearerToken.trim());
        }
        HttpResponse<String> response = httpClient.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            TeipSecurityException failure = error(response);
            TrystLog.warn(TeipSecureTransport.class,
                    "TEIP-SEC handshake rejected (HTTP " + response.statusCode()
                            + (failure == null ? "" : ", " + failure.code()) + ")");
            throw failure != null ? failure
                    : new TeipSecurityException(
                            TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                            "TEIP-SEC handshake failed: HTTP " + response.statusCode()
                                    + " " + response.body());
        }
        String answer = response.body();
        if (!PROTOCOL.equals(TeipCryptoSupport.jsonTopLevelString(answer, "protocol"))
                || !VERSION.equals(TeipCryptoSupport.jsonTopLevelString(answer, "version"))) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The responder did not negotiate TEIP-SEC " + VERSION);
        }
        if (!service.equals(TeipCryptoSupport.jsonTopLevelString(answer, "service"))) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The responder did not confirm the requested service context");
        }
        String serverMode = TeipCryptoSupport.jsonTopLevelString(answer, "mode");
        if (modeRank(serverMode) < modeRank(mode())) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The responder security mode '" + serverMode
                            + "' is weaker than the required mode '" + mode() + "'");
        }
        String serverDocument = TeipCryptoSupport.jsonTopLevelObject(answer,
                "serverIdentity");
        String presentedRoot = TeipCryptoSupport.jsonTopLevelObject(answer,
                "rootIdentity");
        String presentedPrevious = TeipCryptoSupport.jsonTopLevelObject(answer,
                "previousRoot");
        if (serverDocument == null || !TeipCryptoSupport.verifyResponder(root,
                serverDocument, presentedRoot, presentedPrevious)) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "The responder identity is not issued by the pinned installation root"
                            + " (or an authorized rollover chain)");
        }
        String serverId = TeipCryptoSupport.jsonString(serverDocument, "id");
        if (!TeipCryptoSupport.constantTimeEquals(serverId,
                TeipCryptoSupport.jsonTopLevelString(answer, "serverId"))) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "The responder identity does not match the signed server id");
        }
        String sessionId = TeipCryptoSupport.jsonTopLevelString(answer, "sessionId");
        String serverKemCiphertext = TeipCryptoSupport.jsonTopLevelString(answer,
                "kemCiphertext");
        String serverDhPublic = TeipCryptoSupport.jsonTopLevelString(answer, "dhPublic");
        String serverNonce = TeipCryptoSupport.jsonTopLevelString(answer, "nonce");
        long expiresAt = TeipCryptoSupport.jsonTopLevelLong(answer, "expiresAt", 0L);
        if (sessionId.isBlank() || serverKemCiphertext.isBlank()
                || serverDhPublic.isBlank() || serverNonce.isBlank()
                || expiresAt <= System.currentTimeMillis()) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                    "The TEIP-SEC handshake response is incomplete or expired");
        }
        byte[] responseTranscript = TeipCryptoSupport.utf8(
                TeipCryptoSupport.handshakeResponseTranscript(service, material.id,
                        serverId, sessionId, clientNonce, kemPublic, dhPublic,
                        serverKemCiphertext, serverDhPublic, serverNonce, expiresAt));
        try {
            if (!TeipCryptoSupport.verify(
                    TeipCryptoSupport.decodePublic(TeipCryptoSupport.SIG,
                            TeipCryptoSupport.unb64(TeipCryptoSupport.jsonString(
                                    serverDocument, "signingPublicKey"))),
                    responseTranscript,
                    TeipCryptoSupport.unb64(TeipCryptoSupport.jsonTopLevelString(answer,
                            "signature")))) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                        "The TEIP-SEC responder signature is invalid");
            }
            byte[] kemSecret = TeipCryptoSupport.decapsulate(kem.getPrivate(),
                    TeipCryptoSupport.unb64(serverKemCiphertext));
            byte[] dhSecret = TeipCryptoSupport.agree(dh.getPrivate(),
                    TeipCryptoSupport.decodePublic(TeipCryptoSupport.DH,
                            TeipCryptoSupport.unb64(serverDhPublic)));
            byte[] salt = TeipCryptoSupport.sessionSalt(service, clientNonceBytes,
                    TeipCryptoSupport.unb64(serverNonce), sessionId);
            byte[] ikm = TeipCryptoSupport.concat(kemSecret, dhSecret);
            SecretKey c2s = TeipCryptoSupport.aesKey(TeipCryptoSupport.hkdf(ikm, salt,
                    TeipCryptoSupport.keyLabel(service, "c2s"),
                    TeipCryptoSupport.KEY_LENGTH));
            SecretKey s2c = TeipCryptoSupport.aesKey(TeipCryptoSupport.hkdf(ikm, salt,
                    TeipCryptoSupport.keyLabel(service, "s2c"),
                    TeipCryptoSupport.KEY_LENGTH));
            TrystLog.info(TeipSecureTransport.class,
                    "TEIP-SEC session established with " + serverId);
            return new Session(sessionId, service, c2s, s2c, expiresAt);
        } catch (TeipSecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                    "TEIP-SEC session derivation failed: " + e.getMessage(), e);
        }
    }

    private TeipCryptoSupport.Identity identity() throws TeipSecurityException {
        TeipCryptoSupport.Identity current = identity;
        if (current == null) {
            synchronized (this) {
                current = identity;
                if (current == null) {
                    try {
                        current = TeipCryptoSupport.loadOrCreateIdentity(home, component);
                    } catch (Exception e) {
                        throw new TeipSecurityException(
                                TeipSecurityException.SECURITY_IDENTITY_ERROR,
                                "Cannot load or create the TRYST TEIP identity: "
                                        + e.getMessage(), e);
                    }
                    identity = current;
                }
            }
        }
        return current;
    }

    private java.security.KeyPair generateKem() throws TeipSecurityException {
        try {
            return TeipCryptoSupport.generateKemKeyPair();
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "ML-KEM key generation failed: " + e.getMessage(), e);
        }
    }

    private java.security.KeyPair generateDh() throws TeipSecurityException {
        try {
            return TeipCryptoSupport.generateDhKeyPair();
        } catch (Exception e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "X25519 key generation failed: " + e.getMessage(), e);
        }
    }

    private static int modeRank(String mode) {
        if (mode == null) {
            return 0;
        }
        switch (mode.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "development":
                return 1;
            case "standard":
                return 2;
            case "high-security":
            case "high_security":
                return 3;
            default:
                return 0;
        }
    }

    private static String configuredToken() {
        return firstNonBlank(System.getProperty(TOKEN_PROPERTY),
                System.getenv(TOKEN_ENV));
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return null;
    }

    private static String field(String name, String value) {
        return "\"" + TeipCryptoSupport.escape(name) + "\":\""
                + TeipCryptoSupport.escape(value) + "\"";
    }

    private static TeipSecurityException error(HttpResponse<String> response) {
        String body = response.body();
        if (body == null || body.isBlank()) {
            return null;
        }
        String code = TeipCryptoSupport.jsonTopLevelString(body, "code");
        if (code.isBlank()) {
            return null;
        }
        String message = TeipCryptoSupport.jsonTopLevelString(body, "message").isEmpty()
                ? code : TeipCryptoSupport.jsonTopLevelString(body, "message");
        return new TeipSecurityException(code, message);
    }

    private static final class SessionExpired extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
