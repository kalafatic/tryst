package eu.kalafatic.tryst.evo.integration.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.SecretKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

/**
 * TRYST-side TEIP-SEC primitives: fail-closed configuration, automatic identity creation
 * and encrypted storage, pinned-root enforcement and envelope tamper detection.
 *
 * <p>Cross-product handshake interoperability is asserted by the EVO TEIP-SEC transport
 * tests (the EVO bundle is the authoritative responder and is not an OSGi dependency of
 * TRYST by design).</p>
 */
class TeipSecureTransportTest {

    @TempDir
    Path home;

    @AfterEach
    void clear() {
        System.clearProperty(TeipSecureTransport.MODE_PROPERTY);
    }

    @Test
    void standardModeIsTheDefaultAndDevelopmentIsExplicit() {
        System.clearProperty(TeipSecureTransport.MODE_PROPERTY);
        assertTrue(TeipSecureTransport.enabled(),
                "TEIP-SEC must be the default; plaintext is never implicit");
        System.setProperty(TeipSecureTransport.MODE_PROPERTY, "development");
        assertFalse(TeipSecureTransport.enabled());
        System.setProperty(TeipSecureTransport.MODE_PROPERTY, "standard");
        assertTrue(TeipSecureTransport.enabled());
        System.setProperty(TeipSecureTransport.MODE_PROPERTY, "high-security");
        assertTrue(TeipSecureTransport.enabled());
    }

    @Test
    void identityIsGeneratedEncryptedAndReused() throws Exception {
        TeipCryptoSupport.Identity first = TeipCryptoSupport.loadOrCreateIdentity(
                home, "tryst-client");
        assertNotNull(first.id);
        assertTrue(first.id.startsWith("tryst-client-"));
        TeipCryptoSupport.Identity second = TeipCryptoSupport.loadOrCreateIdentity(
                home, "tryst-client");
        assertEquals(first.id, second.id);
        assertEquals(first.signingPublicKey, second.signingPublicKey);

        Path signing = home.resolve("identity/tryst-client/signing.key");
        String content = Files.readString(signing, StandardCharsets.UTF_8);
        assertTrue(content.contains("\"ct\""));
        assertFalse(content.contains(TeipCryptoSupport.b64(
                first.signingPrivate.getEncoded())),
                "private keys must never be stored in plaintext");
        if ("/".equals(java.io.File.separator)) {
            assertEquals(TeipCryptoSupport.ownerOnlyFilePermissions(),
                    Files.getPosixFilePermissions(signing));
        }
    }

    @Test
    void handshakeFailsClosedWithoutAPinnedRoot() {
        TeipSecureTransport transport = new TeipSecureTransport(
                "http://127.0.0.1:1", Duration.ofSeconds(2), home, "tryst-client");
        TeipSecurityException failure = assertThrows(TeipSecurityException.class,
                () -> transport.send("GET", "/teip/v1/health", null, "token", null));
        assertEquals(TeipSecurityException.SECURITY_UNTRUSTED_SERVER, failure.code());
    }

    @Test
    void responderAndClientCompleteASecureMcpRoundTrip() throws Exception {
        TeipCryptoSupport.Identity root = TeipCryptoSupport.loadOrCreateIdentity(
                home, "installation-root");
        String unsigned = TeipCryptoSupport.identityJson(root,
                "installation-root", "");
        String signedRoot = TeipCryptoSupport.identityJson(root,
                "installation-root", TeipCryptoSupport.b64(
                        TeipCryptoSupport.sign(root.signingPrivate,
                                TeipCryptoSupport.identityPayload(unsigned))));
        Files.createDirectories(home.resolve("trust"));
        Files.writeString(home.resolve("trust").resolve("installation-root.json"),
                signedRoot, StandardCharsets.UTF_8);
        Files.writeString(home.resolve("trust").resolve("local-enrollment.token"),
                "local-test-enrollment-token", StandardCharsets.UTF_8);

        TeipSecureMcpResponder responder = new TeipSecureMcpResponder(home);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        server.createContext("/teip/v1", exchange -> {
            try {
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8);
                if (path.endsWith("/secure/handshake")) {
                    byte[] reply = responder.handleHandshake(body, "127.0.0.1")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, reply.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(reply);
                    }
                } else if (path.endsWith("/secure/request")) {
                    TeipSecureMcpResponder.Opened opened = responder.openRequest(
                            exchange.getRequestHeaders().getFirst(
                                    TeipSecureTransport.SESSION_HEADER),
                            exchange.getRequestHeaders().getFirst(
                                    TeipSecureTransport.TIMESTAMP_HEADER),
                            body);
                    String rpc = "{\"jsonrpc\":\"2.0\",\"id\":1,"
                            + "\"result\":{\"ok\":true}}";
                    String sealed = responder.sealResponse(opened.sessionId(),
                            opened.nonce(), 200, rpc);
                    byte[] reply = sealed.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, reply.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(reply);
                    }
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            } catch (TeipSecurityException se) {
                byte[] reply = ("{\"protocol\":\"TEIP-SEC\",\"code\":\""
                        + se.code() + "\",\"message\":\""
                        + TeipCryptoSupport.escape(se.getMessage()) + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(400, reply.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(reply);
                }
            } catch (Throwable t) {
                failure.set(t);
                t.printStackTrace();
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        try {
            TeipSecureTransport client = new TeipSecureTransport(
                    "http://127.0.0.1:" + port, Duration.ofSeconds(10), home,
                    "evo-mcp-client", "mcp");
            TeipSecureTransport.Response response = client.send("POST", "/api/mcp",
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}",
                    "local-test-enrollment-token", null);
            assertEquals(200, response.status());
            assertTrue(response.body().contains("\"ok\":true"), response.body());

            String clientDocument = Files.readString(
                    home.resolve("identity/evo-mcp-client/identity.json"),
                    StandardCharsets.UTF_8);
            String serverDocument = Files.readString(
                    home.resolve("identity/tryst-mcp-server/identity.json"),
                    StandardCharsets.UTF_8);
            assertFalse(TeipCryptoSupport.jsonString(clientDocument,
                    "signingPublicKey").equals(TeipCryptoSupport.jsonString(
                            serverDocument, "signingPublicKey")),
                    "independent products must use independent private identities");

            if (failure.get() != null) {
                throw new AssertionError(failure.get());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void envelopeTamperIsDetected() throws Exception {
        SecretKey key = TeipCryptoSupport.aesKey(TeipCryptoSupport.randomBytes(32));
        byte[] aad = TeipCryptoSupport.utf8("aad");
        byte[] plaintext = "tryst secure payload".getBytes(StandardCharsets.UTF_8);
        byte[] envelope = TeipCryptoSupport.seal(key, aad, plaintext);
        org.junit.jupiter.api.Assertions.assertArrayEquals(plaintext,
                TeipCryptoSupport.open(key, aad, envelope));
        byte[] tampered = envelope.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertThrows(Exception.class, () -> TeipCryptoSupport.open(key, aad, tampered));
    }
}
