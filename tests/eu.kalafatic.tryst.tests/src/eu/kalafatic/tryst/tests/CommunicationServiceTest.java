package eu.kalafatic.tryst.tests;

import eu.kalafatic.tryst.application.lifecycle.ApplicationLifecycleCoordinator;
import eu.kalafatic.tryst.core.lifecycle.ApplicationLifecycleStage;
import eu.kalafatic.tryst.domain.model.Project;
import eu.kalafatic.tryst.domain.model.AgentTask;
import eu.kalafatic.tryst.domain.service.WorkspaceService;
import eu.kalafatic.tryst.infrastructure.server.TrystHttpServer;
import eu.kalafatic.tryst.infrastructure.server.TrystTcpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class CommunicationServiceTest {

    @TempDir
    Path tempDir;

    private TrystTcpServer tcpServer;
    private TrystHttpServer httpServer;

    @BeforeEach
    void setUp() {
        System.setProperty("user.home", tempDir.toAbsolutePath().toString());
    }

    @AfterEach
    void tearDown() {
        if (tcpServer != null && tcpServer.isRunning()) {
            tcpServer.stop();
        }
        if (httpServer != null && httpServer.isRunning()) {
            httpServer.stop();
        }
    }

    @Test
    void testTcpServerCommands() throws Exception {
        // Bind to port 0 for dynamic ephemeral port allocation
        tcpServer = new TrystTcpServer("127.0.0.1", 0, null);
        tcpServer.start();

        assertTrue(tcpServer.isRunning());
        int port = tcpServer.getPort();
        assertTrue(port > 0);

        try (Socket socket = new Socket("127.0.0.1", port);
             BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {

            String banner = reader.readLine();
            assertEquals("TRYST-TCP/1.0 READY", banner);

            // Test PING
            writer.write("PING\n");
            writer.flush();
            assertEquals("PONG", reader.readLine());

            // Test STATUS
            writer.write("STATUS\n");
            writer.flush();
            String statusResp = reader.readLine();
            assertTrue(statusResp.startsWith("OK status=RUNNING"));

            // Test QUIT
            writer.write("QUIT\n");
            writer.flush();
            assertEquals("BYE", reader.readLine());
        }

        tcpServer.stop();
        assertFalse(tcpServer.isRunning());
    }

    @Test
    void testHttpServerEndpointsAndStaticAssets() throws Exception {
        httpServer = new TrystHttpServer("127.0.0.1", 0, null);
        httpServer.start();

        assertTrue(httpServer.isRunning());
        int port = httpServer.getPort();
        assertTrue(port > 0);

        // 1. Test /api/status
        HttpURLConnection conn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/api/status").toURL().openConnection();
        conn.setRequestMethod("GET");
        assertEquals(200, conn.getResponseCode());
        assertEquals("application/json; charset=UTF-8", conn.getContentType());
        String body = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(body.contains("\"status\": \"UP\""));
        assertTrue(body.contains("\"server\": \"TRYST\""));

        // 2. Test /api/projects
        HttpURLConnection projConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/api/projects").toURL().openConnection();
        projConn.setRequestMethod("GET");
        assertEquals(200, projConn.getResponseCode());
        String projs = new String(projConn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(projs.contains("\"projects\": ["));

        // 3. Test static index html
        HttpURLConnection staticConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/").toURL().openConnection();
        staticConn.setRequestMethod("GET");
        assertEquals(200, staticConn.getResponseCode());
        assertEquals("text/html; charset=UTF-8", staticConn.getContentType());
        String html = new String(staticConn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(html.contains("TRYST"));

        // 4. Test OPTIONS preflight request
        HttpURLConnection optionsConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/api/status").toURL().openConnection();
        optionsConn.setRequestMethod("OPTIONS");
        assertEquals(204, optionsConn.getResponseCode());
        // No wildcard CORS by default; a browser UI is served same-origin.
        assertNotEquals("*", optionsConn.getHeaderField("Access-Control-Allow-Origin"));

        httpServer.stop();
        assertFalse(httpServer.isRunning());
    }

    @Test
    void testConcurrentHttpRequests() throws Exception {
        httpServer = new TrystHttpServer("127.0.0.1", 0, null);
        httpServer.start();
        int port = httpServer.getPort();

        int clientCount = 20;
        ExecutorService executor = Executors.newFixedThreadPool(10);
        List<Callable<Integer>> tasks = new ArrayList<>();

        for (int i = 0; i < clientCount; i++) {
            tasks.add(() -> {
                HttpURLConnection conn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/api/status").toURL().openConnection();
                conn.setRequestMethod("GET");
                return conn.getResponseCode();
            });
        }

        List<Future<Integer>> futures = executor.invokeAll(tasks);
        for (Future<Integer> f : futures) {
            assertEquals(200, f.get());
        }

        executor.shutdown();
        httpServer.stop();
    }

    @Test
    void testApplicationLifecycleCoordinatorStartsAndStopsCommunicationServices() {
        ApplicationLifecycleCoordinator coordinator = new ApplicationLifecycleCoordinator();

        coordinator.transitionTo(ApplicationLifecycleStage.PLATFORM_INITIALIZATION);
        coordinator.transitionTo(ApplicationLifecycleStage.CONFIGURATION_INITIALIZATION);
        coordinator.transitionTo(ApplicationLifecycleStage.CORE_SERVICE_INITIALIZATION);
        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_READY);

        assertNotNull(coordinator.getTcpService());
        assertNotNull(coordinator.getHttpService());
        assertTrue(coordinator.getTcpService().isRunning());
        assertTrue(coordinator.getHttpService().isRunning());

        coordinator.transitionTo(ApplicationLifecycleStage.WORKBENCH_RUNNING);
        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_SHUTDOWN);
        coordinator.transitionTo(ApplicationLifecycleStage.SERVICE_DISPOSAL);

        assertNull(coordinator.getTcpService());
        assertNull(coordinator.getHttpService());

        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_TERMINATED);
        assertEquals(ApplicationLifecycleStage.APPLICATION_TERMINATED, coordinator.getCurrentStage());
    }

    @Test
    void testCanonicalCoreHttpServiceRegistrationAndInterface() {
        ApplicationLifecycleCoordinator coordinator = new ApplicationLifecycleCoordinator();
        coordinator.transitionTo(ApplicationLifecycleStage.PLATFORM_INITIALIZATION);
        coordinator.transitionTo(ApplicationLifecycleStage.CONFIGURATION_INITIALIZATION);
        coordinator.transitionTo(ApplicationLifecycleStage.CORE_SERVICE_INITIALIZATION);

        eu.kalafatic.tryst.core.server.TrystHttpService http = coordinator.getHttpService();
        assertNotNull(http, "HTTP service must be initialized and available as core TrystHttpService");
        assertTrue(http.isRunning(), "HTTP service must be in running state");
        assertTrue(http.getPort() > 0, "HTTP service must be bound to a valid port");
        assertNotNull(http.getHost(), "HTTP service host must not be null");

        // Clean up
        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_READY);
        coordinator.transitionTo(ApplicationLifecycleStage.WORKBENCH_RUNNING);
        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_SHUTDOWN);
        coordinator.transitionTo(ApplicationLifecycleStage.SERVICE_DISPOSAL);
        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_TERMINATED);
    }

    @Test
    void testStartupFailureReportingWhenHttpPortOccupiedAndFallbackDisabled() throws Exception {
        int occupiedPort = 39876;
        java.net.ServerSocket ss = new java.net.ServerSocket(occupiedPort);
        try {
            eu.kalafatic.tryst.core.lifecycle.ServerReadinessService readiness = new eu.kalafatic.tryst.core.lifecycle.ServerReadinessService();
            readiness.registerComponent("HttpServer", true);

            TrystHttpServer server = new TrystHttpServer("127.0.0.1", occupiedPort, null);
            server.setDynamicPortConfiguration(false, occupiedPort, occupiedPort);

            assertThrows(Exception.class, server::start, "Server start must fail when port is bound and fallback is disabled");

            readiness.markFailed("HttpServer", "Address already in use", java.util.Map.of("port", String.valueOf(occupiedPort)));

            var report = readiness.evaluateReadiness(ApplicationLifecycleStage.APPLICATION_READY);
            assertFalse(report.ready(), "Platform readiness must not report ready when mandatory HttpServer fails");
            assertEquals(eu.kalafatic.tryst.core.lifecycle.ServerReadinessService.ComponentState.FAILED,
                    report.components().get("HttpServer").state());
            assertNotNull(report.components().get("HttpServer").lastError());
        } finally {
            ss.close();
        }
    }

    @Test
    void testCommunicationServicesLifecycleIdempotency() throws Exception {
        TrystHttpServer http = new TrystHttpServer("127.0.0.1", 0, null);
        TrystTcpServer tcp = new TrystTcpServer("127.0.0.1", 0, null);

        // Repeated starts
        http.start();
        assertTrue(http.isRunning());
        int httpPort = http.getPort();
        http.start(); // idempotent second start
        assertTrue(http.isRunning());
        assertEquals(httpPort, http.getPort());

        tcp.start();
        assertTrue(tcp.isRunning());
        int tcpPort = tcp.getPort();
        tcp.start(); // idempotent second start
        assertTrue(tcp.isRunning());
        assertEquals(tcpPort, tcp.getPort());

        // Repeated stops
        http.stop();
        assertFalse(http.isRunning());
        http.stop(); // idempotent second stop
        assertFalse(http.isRunning());

        tcp.stop();
        assertFalse(tcp.isRunning());
        tcp.stop(); // idempotent second stop
        assertFalse(tcp.isRunning());

        // Restart after stop
        http.start();
        assertTrue(http.isRunning());
        http.stop();
        assertFalse(http.isRunning());

        tcp.start();
        assertTrue(tcp.isRunning());
        tcp.stop();
        assertFalse(tcp.isRunning());
    }

    @Test
    void testCoordinatorLifecycleOperationsStartStopRestart() throws Exception {
        ApplicationLifecycleCoordinator coordinator = new ApplicationLifecycleCoordinator();

        // 1. Start from cold
        eu.kalafatic.tryst.core.server.TrystHttpService http1 = coordinator.startHttpService();
        assertNotNull(http1);
        assertTrue(http1.isRunning());
        int port = http1.getPort();
        assertTrue(port > 0);

        // 2. Start when already running (idempotent)
        eu.kalafatic.tryst.core.server.TrystHttpService http2 = coordinator.startHttpService();
        assertSame(http1, http2);
        assertTrue(http2.isRunning());
        assertEquals(port, http2.getPort());

        // 3. Verify /api/status responds 200
        HttpURLConnection conn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/api/status").toURL().openConnection();
        conn.setRequestMethod("GET");
        assertEquals(200, conn.getResponseCode());

        // 4. Stop
        coordinator.stopHttpService();
        assertFalse(http1.isRunning());

        // 5. Restart
        eu.kalafatic.tryst.core.server.TrystHttpService http3 = coordinator.restartHttpService();
        assertNotNull(http3);
        assertTrue(http3.isRunning());

        // Clean up
        coordinator.stopHttpService();
        assertFalse(http3.isRunning());
        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_READY);
        coordinator.transitionTo(ApplicationLifecycleStage.WORKBENCH_RUNNING);
        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_SHUTDOWN);
        coordinator.transitionTo(ApplicationLifecycleStage.SERVICE_DISPOSAL);
        coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_TERMINATED);
    }
}
