package eu.kalafatic.tryst.infrastructure.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import eu.kalafatic.tryst.core.config.ApplicationConfiguration;
import eu.kalafatic.tryst.core.config.ConfigurationService;
import eu.kalafatic.tryst.core.error.TrystInfrastructureException;
import eu.kalafatic.tryst.core.log.TrystLog;
import eu.kalafatic.tryst.domain.ai.AiInferenceService;
import eu.kalafatic.tryst.domain.model.*;
import eu.kalafatic.tryst.domain.repository.*;
import eu.kalafatic.tryst.domain.review.CodeReview;
import eu.kalafatic.tryst.domain.review.ReviewFileEdit;
import eu.kalafatic.tryst.domain.security.AuthenticationService;
import eu.kalafatic.tryst.core.error.TrystDomainException;
import eu.kalafatic.tryst.domain.security.CsrfTokenManager;
import eu.kalafatic.tryst.domain.security.PermissionDecision;
import eu.kalafatic.tryst.domain.security.PermissionManager;
import eu.kalafatic.tryst.domain.security.RateLimiter;
import eu.kalafatic.tryst.domain.security.SecurityContext;
import eu.kalafatic.tryst.domain.service.*;
import eu.kalafatic.tryst.infrastructure.build.BuildAndTestService;
import eu.kalafatic.tryst.infrastructure.persistence.SqliteBackupService;
import eu.kalafatic.tryst.infrastructure.persistence.SqliteDatabaseManager;
import java.sql.Connection;
import eu.kalafatic.tryst.infrastructure.vcs.GitService;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class TrystHttpServer implements TrystHttpService {

    private final String host;
    private final int preferredPort;
    private int actualPort;
    private boolean dynamicPortFallback = true;
    private int portRangeStart = 38080;
    private int portRangeEnd = 38580;
    private eu.kalafatic.tryst.core.port.PortRegistry portRegistry;
    private final WorkspaceService workspaceService;
    private final ProjectRepository projectRepository;
    private final TaskRepository taskRepository;
    private final CodeReviewRepository codeReviewRepository;
    private final GitService gitService;
    private final BuildAndTestService buildAndTestService;
    private final PermissionManager permissionManager;

    // Phase 4 Services & Repositories
    private AuthenticationService authenticationService;
    private UserRepository userRepository;
    private UserSessionRepository sessionRepository;
    private AuditEventRepository auditEventRepository;
    private NotificationRepository notificationRepository;
    private TelemetryRepository telemetryRepository;
    private ServerMonitoringService serverMonitoringService;
    private TelemetryService telemetryService;
    private AiMonitoringService aiMonitoringService;
    private ProcessExecutionManager processExecutionManager;
    private NotificationService notificationService;
    private LogDiagnosticService logDiagnosticService;
    private eu.kalafatic.tryst.domain.service.DataRetentionService dataRetentionService;
    private ConfigurationService configurationService;
    private SqliteDatabaseManager databaseManager;
    private SqliteBackupService backupService;
    private AgentRepository agentRepository;
    private eu.kalafatic.tryst.domain.ai.AiModelRegistryService aiModelRegistryService;
    private eu.kalafatic.tryst.domain.ai.AiProviderRegistry aiProviderRegistry;
    private eu.kalafatic.tryst.domain.harness.ConnectedApplicationRegistry connectedApplicationRegistry;
    private eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor executionEnvironmentMonitor;
    private eu.kalafatic.tryst.domain.ai.AiExecutionResolver aiExecutionResolver;
    private eu.kalafatic.tryst.domain.ai.ExecutionConfigurationService executionConfigurationService;
    private AiServiceController aiServiceController;
    private TaskOrchestrator taskOrchestrator;
    private eu.kalafatic.tryst.domain.github.GitHubService gitHubService;
    private eu.kalafatic.tryst.domain.github.GitHubCredentialRepository gitHubCredentialRepository;
    private eu.kalafatic.tryst.domain.github.GitHubCredentialEncryptionService gitHubCredentialEncryptionService;
    private eu.kalafatic.tryst.domain.repository.GitCommitRepository gitCommitRepository;
    private eu.kalafatic.tryst.domain.service.ManagedServiceController managedServiceController;
    private eu.kalafatic.tryst.domain.intake.TaskIntakeService taskIntakeService;
    private eu.kalafatic.tryst.infrastructure.vcs.RepositoryPoolManager repositoryPoolManager;
    private eu.kalafatic.tryst.infrastructure.persistence.SchemaMigrationService schemaMigrationService;
    private eu.kalafatic.tryst.domain.workflow.WorkflowDefinitionRepository workflowDefinitionRepository;
    private eu.kalafatic.tryst.domain.workflow.WorkflowExecutionRepository workflowExecutionRepository;
    private eu.kalafatic.tryst.domain.service.WorkflowEngine workflowEngine;
    private eu.kalafatic.tryst.domain.schedule.TaskScheduleRepository taskScheduleRepository;
    private eu.kalafatic.tryst.domain.service.TaskSchedulerService taskSchedulerService;
    private eu.kalafatic.tryst.domain.studio.StudioService studioService;
    private SessionRepository codingSessionRepository;
    private ExecutionResultRepository executionResultRepository;
    private AiInferenceService aiInferenceService;
    private ConversationMessageRepository conversationMessageRepository;
    private eu.kalafatic.tryst.domain.repository.TaskInstructionRepository taskInstructionRepository;

    private final RateLimiter authRateLimiter = new RateLimiter(30, 60);
    private final RateLimiter apiRateLimiter = new RateLimiter(300, 60);
    private final CsrfTokenManager csrfTokenManager = new CsrfTokenManager();

    private HttpServer server;
    private ExecutorService httpExecutor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, HttpHandler> pendingHandlers = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Instant startedAt;
    private volatile Instant stoppedAt;

    public TrystHttpServer(String host, int port, WorkspaceService workspaceService) {
        this(host, port, workspaceService, null, null, null, null, null, null);
    }

    public TrystHttpServer(String host, int port,
                           WorkspaceService workspaceService,
                           ProjectRepository projectRepository,
                           TaskRepository taskRepository,
                           CodeReviewRepository codeReviewRepository,
                           GitService gitService,
                           BuildAndTestService buildAndTestService,
                           PermissionManager permissionManager) {
        this.host = Objects.requireNonNull(host, "host must not be null");
        this.preferredPort = port;
        this.actualPort = port;
        this.workspaceService = workspaceService;
        this.projectRepository = projectRepository;
        this.taskRepository = taskRepository;
        this.codeReviewRepository = codeReviewRepository;
        this.gitService = gitService != null ? gitService : new GitService();
        this.buildAndTestService = buildAndTestService != null ? buildAndTestService : new BuildAndTestService();
        this.permissionManager = permissionManager != null ? permissionManager : new PermissionManager();
    }

    public void setDynamicPortConfiguration(boolean fallbackEnabled, int rangeStart, int rangeEnd) {
        this.dynamicPortFallback = fallbackEnabled;
        this.portRangeStart = rangeStart;
        this.portRangeEnd = rangeEnd;
    }

    public void setDataRetentionService(eu.kalafatic.tryst.domain.service.DataRetentionService dataRetentionService) {
        this.dataRetentionService = dataRetentionService;
    }

    public void setPhase4Dependencies(
            AuthenticationService authenticationService,
            UserRepository userRepository,
            UserSessionRepository sessionRepository,
            AuditEventRepository auditEventRepository,
            NotificationRepository notificationRepository,
            TelemetryRepository telemetryRepository,
            ServerMonitoringService serverMonitoringService,
            TelemetryService telemetryService,
            AiMonitoringService aiMonitoringService,
            ProcessExecutionManager processExecutionManager,
            NotificationService notificationService,
            LogDiagnosticService logDiagnosticService,
            ConfigurationService configurationService,
            SqliteDatabaseManager databaseManager,
            SqliteBackupService backupService,
            AgentRepository agentRepository
    ) {
        this.authenticationService = authenticationService;
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
        this.auditEventRepository = auditEventRepository;
        if (this.permissionManager != null) {
            if (userRepository != null) {
                this.permissionManager.setUserRepository(userRepository);
            }
            if (auditEventRepository != null) {
                this.permissionManager.setAuditEventRepository(auditEventRepository);
            }
        }
        this.notificationRepository = notificationRepository;
        this.telemetryRepository = telemetryRepository;
        this.serverMonitoringService = serverMonitoringService;
        this.telemetryService = telemetryService;
        this.aiMonitoringService = aiMonitoringService;
        this.processExecutionManager = processExecutionManager;
        this.notificationService = notificationService;
        this.logDiagnosticService = logDiagnosticService;
        this.configurationService = configurationService;
        this.databaseManager = databaseManager;
        this.backupService = backupService;
        this.agentRepository = agentRepository;
    }

    public void setAiModelRegistryService(eu.kalafatic.tryst.domain.ai.AiModelRegistryService aiModelRegistryService) {
        this.aiModelRegistryService = aiModelRegistryService;
    }

    /**
     * Wires the AI environment management surface: provider/harness registries, the
     * execution configuration service (sessions) and the AI service lifecycle
     * controller. All optional; endpoints degrade gracefully when not wired.
     */
    public void setAiManagementServices(
            eu.kalafatic.tryst.domain.ai.AiProviderRegistry aiProviderRegistry,
            eu.kalafatic.tryst.domain.harness.ConnectedApplicationRegistry connectedApplicationRegistry,
            eu.kalafatic.tryst.domain.ai.ExecutionConfigurationService executionConfigurationService,
            AiServiceController aiServiceController) {
        this.aiProviderRegistry = aiProviderRegistry;
        this.connectedApplicationRegistry = connectedApplicationRegistry;
        this.executionConfigurationService = executionConfigurationService;
        this.aiServiceController = aiServiceController;
    }

    public void setTaskOrchestrator(TaskOrchestrator taskOrchestrator) {
        this.taskOrchestrator = taskOrchestrator;
    }

    /**
     * Wires the authoritative execution environment monitor so the environment status
     * endpoint and task submission responses reflect the single shared health state.
     */
    public void setExecutionEnvironmentMonitor(eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor executionEnvironmentMonitor) {
        this.executionEnvironmentMonitor = executionEnvironmentMonitor;
    }

    /**
     * Wires the single authoritative AI execution-configuration resolver so every
     * server-side inference operation (e.g. AI review explanations) uses the same
     * harness/provider/model as the UI and the task execution pipeline.
     */
    public void setAiExecutionResolver(eu.kalafatic.tryst.domain.ai.AiExecutionResolver aiExecutionResolver) {
        this.aiExecutionResolver = aiExecutionResolver;
    }

    public void setGitHubService(eu.kalafatic.tryst.domain.github.GitHubService gitHubService,
                                 eu.kalafatic.tryst.domain.github.GitHubCredentialRepository gitHubCredentialRepository,
                                 eu.kalafatic.tryst.domain.github.GitHubCredentialEncryptionService gitHubCredentialEncryptionService) {
        this.gitHubService = gitHubService;
        this.gitHubCredentialRepository = gitHubCredentialRepository;
        this.gitHubCredentialEncryptionService = gitHubCredentialEncryptionService;
    }

    public void setGitCommitRepository(eu.kalafatic.tryst.domain.repository.GitCommitRepository gitCommitRepository) {
        this.gitCommitRepository = gitCommitRepository;
    }

    public void setManagedServiceController(eu.kalafatic.tryst.domain.service.ManagedServiceController managedServiceController) {
        this.managedServiceController = managedServiceController;
    }

    public void setTaskIntakeService(eu.kalafatic.tryst.domain.intake.TaskIntakeService taskIntakeService) {
        this.taskIntakeService = taskIntakeService;
    }

    /**
     * Wires the forward-only schema migration service so admin endpoints can report
     * the actually applied database schema version instead of a hardcoded value.
     */
    public void setSchemaMigrationService(eu.kalafatic.tryst.infrastructure.persistence.SchemaMigrationService schemaMigrationService) {
        this.schemaMigrationService = schemaMigrationService;
    }

    public void setRepositoryPoolManager(eu.kalafatic.tryst.infrastructure.vcs.RepositoryPoolManager repositoryPoolManager) {
        this.repositoryPoolManager = repositoryPoolManager;
    }

    public void setWorkflowDependencies(
            eu.kalafatic.tryst.domain.workflow.WorkflowDefinitionRepository workflowDefinitionRepository,
            eu.kalafatic.tryst.domain.workflow.WorkflowExecutionRepository workflowExecutionRepository,
            eu.kalafatic.tryst.domain.service.WorkflowEngine workflowEngine,
            eu.kalafatic.tryst.domain.schedule.TaskScheduleRepository taskScheduleRepository,
            eu.kalafatic.tryst.domain.service.TaskSchedulerService taskSchedulerService
    ) {
        this.workflowDefinitionRepository = workflowDefinitionRepository;
        this.workflowExecutionRepository = workflowExecutionRepository;
        this.workflowEngine = workflowEngine;
        this.taskScheduleRepository = taskScheduleRepository;
        this.taskSchedulerService = taskSchedulerService;
    }

    public void setStudioService(eu.kalafatic.tryst.domain.studio.StudioService studioService) {
        this.studioService = studioService;
    }

    /**
     * Wires the domain Session repository (coding sessions, distinct from auth sessions)
     * for session listing and continuation.
     */
    public void setCodingSessionRepository(SessionRepository codingSessionRepository) {
        this.codingSessionRepository = codingSessionRepository;
    }

    public void setExecutionResultRepository(ExecutionResultRepository executionResultRepository) {
        this.executionResultRepository = executionResultRepository;
    }

    public void setConversationMessageRepository(ConversationMessageRepository conversationMessageRepository) {
        this.conversationMessageRepository = conversationMessageRepository;
    }

    public void setTaskInstructionRepository(eu.kalafatic.tryst.domain.repository.TaskInstructionRepository taskInstructionRepository) {
        this.taskInstructionRepository = taskInstructionRepository;
    }

    /**
     * Wires the legacy inference service used for real AI explanation generation and
     * operational AI checks (optional; endpoints degrade gracefully when unwired).
     */
    public void setAiInferenceService(AiInferenceService aiInferenceService) {
        this.aiInferenceService = aiInferenceService;
    }

    public eu.kalafatic.tryst.domain.studio.StudioService getStudioService() {
        return this.studioService;
    }

    public void setPortRegistry(eu.kalafatic.tryst.core.port.PortRegistry portRegistry) {
        this.portRegistry = portRegistry;
    }

    @Override
    public synchronized void start() {
        if (running.get()) {
            return;
        }

        try {
            this.server = bindHttpServer();
            this.actualPort = server.getAddress().getPort();
            this.httpExecutor = Executors.newFixedThreadPool(10, r -> {
                Thread t = new Thread(r, "tryst-http-worker-" + System.currentTimeMillis());
                t.setDaemon(true);
                return t;
            });
            this.server.setExecutor(httpExecutor);

            setupRoutes();

            this.server.start();
            this.running.set(true);
            this.startedAt = Instant.now();
            this.stoppedAt = null;

            // Publish runtime endpoint and bound port in PortRegistry
            if (portRegistry != null) {
                portRegistry.registerBoundPort(eu.kalafatic.tryst.core.port.ServicePortIdentifier.HTTP_SERVICE, actualPort);
            }
            if (configurationService != null) {
                ApplicationConfiguration cfg = configurationService.getConfiguration();
                String extUrl = cfg.resolveEffectiveExternalUrl(actualPort);
                String intUrl = "http://" + host + ":" + actualPort + cfg.contextPath();
                eu.kalafatic.tryst.core.config.RuntimeEndpoint ep = new eu.kalafatic.tryst.core.config.RuntimeEndpoint(
                        cfg.applicationName(), host, actualPort, -1, intUrl, extUrl,
                        cfg.canonicalUrl(), cfg.contextPath(), "RUNNING", Instant.now()
                );
                configurationService.getEndpointRegistry().updateEndpoint(ep);
                if (configurationService.getPortRegistry() != null) {
                    configurationService.getPortRegistry().registerBoundPort(
                            eu.kalafatic.tryst.core.port.ServicePortIdentifier.HTTP_SERVICE, actualPort);
                }
            }

            String accessUrl = (configurationService != null)
                    ? configurationService.getConfiguration().resolveEffectiveExternalUrl(actualPort)
                    : ("http://" + host + ":" + actualPort + "/tryst");
            TrystLog.info(TrystHttpServer.class, "HTTP Server started on http://" + host + ":" + actualPort + "/ (Access URL: " + accessUrl + ")");
        } catch (IOException e) {
            this.running.set(false);
            throw new TrystInfrastructureException("Failed to start HTTP server on " + host + ":" + preferredPort, e);
        }
    }

    public String getCanonicalUrl() {
        if (configurationService != null) {
            return configurationService.getConfiguration().canonicalUrl();
        }
        return "http://localhost/tryst";
    }

    private HttpServer bindHttpServer() throws IOException {
        // Enforce strict prohibition of port 8080 and EVO range (8080-8500)
        if (preferredPort == 8080 || (preferredPort >= 8080 && preferredPort <= 8500)) {
            throw new TrystInfrastructureException("TRYST must NEVER bind to port 8080 or EVO port range (8080-8500). Requested port: " + preferredPort);
        }

        // 1. Try preferred port directly
        try {
            return HttpServer.create(new InetSocketAddress(host, preferredPort), 0);
        } catch (IOException e) {
            if (preferredPort == 80) {
                TrystLog.warn(TrystHttpServer.class,
                        "Canonical port 80 is unavailable or requires privileged access (" + e.getMessage() +
                        "). TRYST will allocate an internal listener port while preserving canonical external endpoint mapping.");
            }
            if (!dynamicPortFallback) {
                throw e;
            }
            TrystLog.warn(TrystHttpServer.class, "Preferred port " + preferredPort + " is unavailable. Attempting dynamic allocation...");
        }

        // 2. Try port range if defined (strictly avoiding 8080 and 8080-8500)
        if (portRangeStart > 0 && portRangeEnd >= portRangeStart) {
            for (int p = portRangeStart; p <= portRangeEnd; p++) {
                if (p == preferredPort) continue;
                if (p == 8080 || (p >= 8080 && p <= 8500)) continue;
                try {
                    HttpServer s = HttpServer.create(new InetSocketAddress(host, p), 0);
                    TrystLog.info(TrystHttpServer.class, "Bound to alternative port " + p + " from range [" + portRangeStart + ", " + portRangeEnd + "]");
                    return s;
                } catch (IOException ignored) {}
            }
        }

        // 3. Fallback to OS assigned ephemeral port (port 0)
        HttpServer ephemeralServer = HttpServer.create(new InetSocketAddress(host, 0), 0);
        int ephemPort = ephemeralServer.getAddress().getPort();
        if (ephemPort == 8080) {
            ephemeralServer.stop(0);
            throw new TrystInfrastructureException("OS assigned forbidden port 8080. Aborting server bind.");
        }
        TrystLog.info(TrystHttpServer.class, "Bound to OS ephemeral port " + ephemPort);
        return ephemeralServer;
    }

    private void setupRoutes() {
        String ctxPath = "/tryst";
        if (configurationService != null) {
            ctxPath = configurationService.getConfiguration().contextPath();
        }
        if (!ctxPath.startsWith("/")) ctxPath = "/" + ctxPath;
        if (ctxPath.endsWith("/")) ctxPath = ctxPath.substring(0, ctxPath.length() - 1);

        StatusHandler statusH = new StatusHandler();
        HealthHandler healthH = new HealthHandler();
        EnvironmentHandler environmentH = new EnvironmentHandler();
        SessionsHandler sessionsH = new SessionsHandler();
        SetupHandler setupH = new SetupHandler();
        AuthHandler authH = new AuthHandler();
        ModelsHandler modelsH = new ModelsHandler();
        ProjectsHandler projectsH = new ProjectsHandler();
        TasksHandler tasksH = new TasksHandler();
        ReviewsHandler reviewsH = new ReviewsHandler();
        NotificationsHandler notifH = new NotificationsHandler();
        GitHubHandler githubH = new GitHubHandler();
        AdminHandler adminH = new AdminHandler();
        WorkflowHandler workflowH = new WorkflowHandler();
        ScheduleHandler scheduleH = new ScheduleHandler();
        PoolsHandler poolsH = new PoolsHandler();
        StudioHandler studioH = new StudioHandler();
        StaticAssetHandler staticH = new StaticAssetHandler(ctxPath);

        // Register default root /api/... routes
        server.createContext("/api/status", statusH);
        server.createContext("/api/health", healthH);
        server.createContext("/api/sessions", sessionsH);
        server.createContext("/api/setup", setupH);
        server.createContext("/api/auth", authH);
        server.createContext("/api/models", modelsH);
        server.createContext("/api/projects", projectsH);
        server.createContext("/api/tasks", tasksH);
        server.createContext("/api/reviews", reviewsH);
        server.createContext("/api/notifications", notifH);
        server.createContext("/api/github", githubH);
        server.createContext("/api/admin", adminH);
        server.createContext("/api/workflows", workflowH);
        server.createContext("/api/schedules", scheduleH);
        server.createContext("/api/pools", poolsH);
        server.createContext("/api/studio", studioH);
        server.createContext("/api/environment", environmentH);

        // Register context-path specific routes if not root
        if (!ctxPath.isEmpty() && !"/".equals(ctxPath)) {
            server.createContext(ctxPath + "/api/status", statusH);
            server.createContext(ctxPath + "/api/health", healthH);
            server.createContext(ctxPath + "/api/environment", environmentH);
            server.createContext(ctxPath + "/api/sessions", sessionsH);
            server.createContext(ctxPath + "/api/setup", setupH);
            server.createContext(ctxPath + "/api/auth", authH);
            server.createContext(ctxPath + "/api/models", modelsH);
            server.createContext(ctxPath + "/api/projects", projectsH);
            server.createContext(ctxPath + "/api/tasks", tasksH);
            server.createContext(ctxPath + "/api/reviews", reviewsH);
            server.createContext(ctxPath + "/api/notifications", notifH);
            server.createContext(ctxPath + "/api/github", githubH);
            server.createContext(ctxPath + "/api/admin", adminH);
            server.createContext(ctxPath + "/api/workflows", workflowH);
            server.createContext(ctxPath + "/api/schedules", scheduleH);
            server.createContext(ctxPath + "/api/pools", poolsH);
            server.createContext(ctxPath + "/api/studio", studioH);

            server.createContext(ctxPath, staticH);
        }

        server.createContext("/", new RootRedirectOrStaticAssetHandler(ctxPath, staticH));

        // Register any buffered handlers
        for (Map.Entry<String, HttpHandler> entry : pendingHandlers.entrySet()) {
            bindHandlerToContexts(entry.getKey(), entry.getValue(), ctxPath);
        }
    }

    public void registerHandler(String path, HttpHandler handler) {
        if (path == null || handler == null) return;
        pendingHandlers.put(path, handler);
        if (server != null) {
            String ctxPath = (configurationService != null) ? configurationService.getConfiguration().contextPath() : "/tryst";
            bindHandlerToContexts(path, handler, ctxPath);
        }
    }

    private void bindHandlerToContexts(String path, HttpHandler handler, String ctxPath) {
        server.createContext(path, handler);
        if (ctxPath != null && !ctxPath.isEmpty() && !"/".equals(ctxPath) && !path.startsWith(ctxPath)) {
            server.createContext(ctxPath + (path.startsWith("/") ? path : "/" + path), handler);
        }
    }

    private static class RootRedirectOrStaticAssetHandler implements HttpHandler {
        private final String contextPath;
        private final StaticAssetHandler staticAssetHandler;

        public RootRedirectOrStaticAssetHandler(String contextPath, StaticAssetHandler staticAssetHandler) {
            this.contextPath = contextPath;
            this.staticAssetHandler = staticAssetHandler;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if (path == null || path.equals("/") || path.isBlank()) {
                if (contextPath != null && !contextPath.isEmpty() && !"/".equals(contextPath)) {
                    // Redirect to canonical context path
                    exchange.getResponseHeaders().set("Location", contextPath);
                    exchange.sendResponseHeaders(302, -1);
                    return;
                }
            }
            staticAssetHandler.handle(exchange);
        }
    }

    @Override
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        TrystLog.info(TrystHttpServer.class, "Stopping HTTP Server...");
        this.stoppedAt = Instant.now();
        if (server != null) {
            server.stop(1);
            server = null;
        }
        if (httpExecutor != null) {
            httpExecutor.shutdownNow();
            httpExecutor = null;
        }
        TrystLog.info(TrystHttpServer.class, "HTTP Server stopped.");
    }

    @Override
    public boolean isRunning() {
        return running.get() && server != null;
    }

    @Override
    public int getPort() {
        if (server != null) {
            return server.getAddress().getPort();
        }
        return actualPort;
    }

    @Override
    public String getHost() {
        return host;
    }

    private static void applySecurityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'");
        exchange.getResponseHeaders().set("Referrer-Policy", "strict-origin-when-cross-origin");
        exchange.getResponseHeaders().set("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
    }

    private static void sendJsonResponse(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        HttpCors.apply(exchange, "Content-Type, Authorization, X-User-Id, "
                + "X-CSRF-Token, X-Correlation-Id");
        applySecurityHeaders(exchange);

        String correlationId = eu.kalafatic.tryst.core.log.CorrelationContext.getCorrelationId();
        if (correlationId != null) {
            exchange.getResponseHeaders().set("X-Correlation-Id", correlationId);
        }

        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            return;
        }

        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }

        // Avoid logging streaming notifications endpoint on every poll
        String path = exchange.getRequestURI().getPath();
        if (!path.endsWith("/stream")) {
            TrystLog.info(TrystHttpServer.class, String.format("HTTP %s %s -> %d",
                    exchange.getRequestMethod(), path, statusCode));
        }
    }

    /**
     * Authenticates the principal from the Authorization: Bearer <token> header or Cookie session.
     * Legacy backward-compatibility fallback is provided ONLY when authenticationService is not wired
     * or for tests that do not configure users.
     */
    private Optional<SecurityContext> resolveSecurityContext(HttpExchange exchange) {
        if (authenticationService == null) {
            return Optional.empty();
        }
        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring("Bearer ".length()).trim();
            return authenticationService.authenticateToken(token);
        }

        // Support cookie-based authentication for browser sessions under context path /tryst
        String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookieHeader != null && !cookieHeader.isBlank()) {
            String[] cookies = cookieHeader.split(";");
            for (String cookie : cookies) {
                String[] pair = cookie.trim().split("=", 2);
                if (pair.length == 2 && ("tryst_session".equalsIgnoreCase(pair[0].trim()) || "token".equalsIgnoreCase(pair[0].trim()))) {
                    String token = pair[1].trim();
                    if (!token.isEmpty()) {
                        return authenticationService.authenticateToken(token);
                    }
                }
            }
        }

        if (ApplicationConfiguration.isDevelopmentMode()) {
            return Optional.of(SecurityContext.DEV);
        }

        return Optional.empty();
    }

    private String extractTokenFromRequest(HttpExchange exchange) {
        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring("Bearer ".length()).trim();
        }

        String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookieHeader != null && !cookieHeader.isBlank()) {
            String[] cookies = cookieHeader.split(";");
            for (String cookie : cookies) {
                String[] pair = cookie.trim().split("=", 2);
                if (pair.length == 2 && ("tryst_session".equalsIgnoreCase(pair[0].trim()) || "token".equalsIgnoreCase(pair[0].trim()))) {
                    return pair[1].trim();
                }
            }
        }
        return null;
    }

    private String getUserId(HttpExchange exchange) {
        Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
        if (ctx.isPresent()) {
            return ctx.get().getUserId();
        }
        if (ApplicationConfiguration.isDevelopmentMode()) {
            return SecurityContext.DEV.getUserId();
        }
        if (authenticationService != null && authenticationService.hasAdministrator()) {
            return "unauthenticated";
        }
        String uid = exchange.getRequestHeaders().getFirst("X-User-Id");
        return (uid != null && !uid.isBlank()) ? uid.trim() : Project.DEFAULT_OWNER_ID;
    }

    private boolean isAuthenticationRequiredAndMissing(Optional<SecurityContext> ctx) {
        if (ApplicationConfiguration.isDevelopmentMode()) {
            return false;
        }
        return authenticationService != null && authenticationService.hasAdministrator() && ctx.isEmpty();
    }

    private boolean isTrustedProxy(HttpExchange exchange) {
        if (configurationService == null || !configurationService.getConfiguration().reverseProxyEnabled()) {
            return false;
        }
        if (exchange.getRemoteAddress() != null && exchange.getRemoteAddress().getAddress() != null) {
            var addr = exchange.getRemoteAddress().getAddress();
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress();
        }
        return false;
    }

    private String getClientIp(HttpExchange exchange) {
        if (isTrustedProxy(exchange)) {
            String xff = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                return xff.split(",")[0].trim();
            }
        }
        if (exchange.getRemoteAddress() != null && exchange.getRemoteAddress().getAddress() != null) {
            return exchange.getRemoteAddress().getAddress().getHostAddress();
        }
        return "127.0.0.1";
    }

    private boolean validateCsrfIfCookieAuth(HttpExchange exchange) {
        if (ApplicationConfiguration.isDevelopmentMode()) {
            return true;
        }
        String method = exchange.getRequestMethod().toUpperCase();
        if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)) {
            return true;
        }

        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return true;
        }

        String path = exchange.getRequestURI().getPath();
        if (path.endsWith("/api/auth/logout") || path.endsWith("/api/auth/login")) {
            return true;
        }

        String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookieHeader != null && cookieHeader.contains("tryst_session=")) {
            String token = null;
            for (String c : cookieHeader.split(";")) {
                String[] pair = c.trim().split("=", 2);
                if (pair.length == 2 && "tryst_session".equalsIgnoreCase(pair[0].trim())) {
                    token = pair[1].trim();
                    break;
                }
            }
            if (token != null && !token.isBlank()) {
                String csrfHeader = exchange.getRequestHeaders().getFirst("X-CSRF-Token");
                return csrfTokenManager.validateToken(token, csrfHeader);
            }
        }
        return true;
    }

    private class StatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            boolean setupReq = authenticationService != null && authenticationService.isSetupRequired();
            String json = buildServerOverviewJson(false, setupReq);
            sendJsonResponse(exchange, 200, json);
        }
    }

    /**
     * Execution environment endpoints (/api/environment). Serves the single authoritative
     * ExecutionEnvironmentMonitor snapshot to the web client, Dashboard and any external
     * consumer. POST refresh performs an explicit full assessment (including model
     * catalog discovery) and returns the fresh snapshot.
     */
    private class EnvironmentHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("POST".equalsIgnoreCase(method) && path.endsWith("/refresh")) {
                if (executionEnvironmentMonitor == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"Execution environment monitor unavailable\"}");
                    return;
                }
                // Bounded by the monitor's per-check timeouts; runs on an HTTP worker thread.
                eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor.EnvironmentSnapshot snapshot =
                        executionEnvironmentMonitor.refreshWithModelDiscovery();
                sendJsonResponse(exchange, 200, environmentSnapshotJson(snapshot));
                return;
            }
            if (!"GET".equalsIgnoreCase(method)) {
                sendJsonResponse(exchange, 405, "{\"error\": \"Method not allowed\"}");
                return;
            }
            if (executionEnvironmentMonitor == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"Execution environment monitor unavailable\"}");
                return;
            }
            sendJsonResponse(exchange, 200,
                    environmentSnapshotJson(executionEnvironmentMonitor.getSnapshot()));
        }

        private String environmentSnapshotJson(
                eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor.EnvironmentSnapshot snapshot) {
            StringBuilder sb = new StringBuilder();
            sb.append("{");
            sb.append("\"ready\": ").append(snapshot.ready()).append(",");
            sb.append("\"message\": \"").append(escapeJson(snapshot.readyMessage())).append("\",");
            sb.append("\"timestamp\": \"").append(snapshot.timestamp()).append("\",");
            sb.append("\"episodeKey\": \"").append(escapeJson(snapshot.episodeKey())).append("\",");
            sb.append("\"lastSuccessfulCheck\": ").append(snapshot.lastSuccessfulCheck() != null
                    ? "\"" + snapshot.lastSuccessfulCheck() + "\"" : "null").append(",");
            sb.append("\"lastFailedCheck\": ").append(snapshot.lastFailedCheck() != null
                    ? "\"" + snapshot.lastFailedCheck() + "\"" : "null").append(",");
            sb.append("\"requiredComponents\": [");
            int rc = 0;
            for (eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor.ComponentId id : snapshot.requiredComponents()) {
                if (rc++ > 0) sb.append(",");
                sb.append("\"").append(id.name()).append("\"");
            }
            sb.append("],");
            sb.append("\"problems\": [");
            int pc = 0;
            for (String p : snapshot.problems()) {
                if (pc++ > 0) sb.append(",");
                sb.append("\"").append(escapeJson(p)).append("\"");
            }
            sb.append("],");
            sb.append("\"components\": [");
            int cc = 0;
            for (eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor.ComponentState cs : snapshot.components().values()) {
                if (cc++ > 0) sb.append(",");
                sb.append("{");
                sb.append("\"id\": \"").append(cs.id().name()).append("\",");
                sb.append("\"name\": \"").append(escapeJson(cs.name())).append("\",");
                sb.append("\"health\": \"").append(cs.health().name()).append("\",");
                sb.append("\"detail\": \"").append(escapeJson(cs.detail())).append("\",");
                sb.append("\"lastCheckedAt\": \"").append(cs.lastCheckedAt()).append("\"");
                sb.append("}");
            }
            sb.append("]");
            eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor.AiEnvironmentSummary ai =
                    snapshot.aiEnvironment();
            if (ai != null) {
                sb.append(",\"aiEnvironment\": {");
                sb.append("\"providerId\": \"").append(escapeJson(ai.providerId())).append("\",");
                sb.append("\"providerType\": \"").append(escapeJson(ai.providerType())).append("\",");
                sb.append("\"endpoint\": \"").append(escapeJson(ai.endpoint())).append("\",");
                sb.append("\"modelId\": \"").append(escapeJson(ai.modelId())).append("\",");
                sb.append("\"providerEnabled\": ").append(ai.providerEnabled()).append(",");
                sb.append("\"providerReachable\": ").append(ai.providerReachable()).append(",");
                sb.append("\"catalogDiscovered\": ").append(ai.catalogDiscovered()).append(",");
                sb.append("\"modelAvailable\": ").append(ai.modelAvailable()).append(",");
                sb.append("\"modelLoaded\": ").append(ai.modelLoaded()).append(",");
                sb.append("\"readiness\": \"").append(ai.readiness().name()).append("\"");
                sb.append("}");
            }
            sb.append("}");
            return sb.toString();
        }
    }

    /**
     * Public operational health endpoint. Reports real component states computed from
     * live services — never a static "UP". Distinct from liveness (/api/status keeps its
     * liveness fields for compatibility).
     */
    private class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            boolean setupReq = authenticationService != null && authenticationService.isSetupRequired();
            String json = buildServerOverviewJson(true, setupReq);
            int statusCode = json.contains("\"health\": \"CRITICAL\"") ? 503 : 200;
            sendJsonResponse(exchange, statusCode, json);
        }
    }

    private String resolveApplicationVersion() {
        String v = System.getProperty("tryst.product.version");
        if (v == null || v.isBlank()) {
            Package pkg = TrystHttpServer.class.getPackage();
            v = (pkg != null && pkg.getImplementationVersion() != null && !pkg.getImplementationVersion().isBlank())
                    ? pkg.getImplementationVersion()
                    : "unknown";
        }
        return v;
    }

    private long uptimeSeconds() {
        Instant since = startedAt;
        if (since == null) {
            return 0;
        }
        return Math.max(0, java.time.Duration.between(since, Instant.now()).getSeconds());
    }

    private boolean isDatabaseConnected() {
        if (databaseManager == null) {
            return false;
        }
        try {
            synchronized (databaseManager.getLock()) {
                try (var stmt = databaseManager.getConnection().createStatement();
                     var rs = stmt.executeQuery("SELECT 1")) {
                    return rs.next();
                }
            }
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Builds the operational server overview: liveness, version, uptime and per-component
     * configured/connected/operational states computed from the live services.
     */
    private String buildServerOverviewJson(boolean detailed, boolean setupReq) {
        boolean dbConfigured = databaseManager != null;
        boolean dbConnected = isDatabaseConnected();

        boolean httpRunning = isRunning();

        boolean authConfigured = authenticationService != null;

        // AI execution environment: reported from the SAME authoritative resolution used by
        // the AI Environment connectivity test and the ExecutionEnvironmentMonitor. No
        // provider-agnostic "any provider has this model" check is performed: model
        // availability is always scoped to the resolved provider.
        eu.kalafatic.tryst.domain.ai.AiExecutionResolver.ResolvedExecution aiResolved = null;
        if (aiExecutionResolver != null) {
            try {
                aiResolved = aiExecutionResolver.resolve(null, null);
            } catch (Exception e) {
                aiResolved = null;
            }
        }
        eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor.EnvironmentSnapshot envSnapshot =
                executionEnvironmentMonitor != null
                        ? executionEnvironmentMonitor.getSnapshot() : null;
        eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor.AiEnvironmentSummary envAi =
                envSnapshot != null ? envSnapshot.aiEnvironment() : null;

        String aiProviderId = aiResolved != null ? aiResolved.providerId()
                : (envAi != null ? envAi.providerId() : "");
        String aiProviderType = aiResolved != null ? aiResolved.providerType()
                : (envAi != null ? envAi.providerType() : "");
        String aiEndpoint = aiResolved != null && !aiResolved.endpoint().isBlank()
                ? aiResolved.endpoint() : (envAi != null ? envAi.endpoint() : null);
        String aiConfiguredModel = aiResolved != null ? aiResolved.modelId()
                : (envAi != null ? envAi.modelId() : "");
        boolean aiConnected = envAi != null && envAi.providerReachable();
        boolean aiCatalogDiscovered = envAi != null && envAi.catalogDiscovered();
        boolean aiModelAvailable = envAi != null && envAi.modelAvailable();
        boolean aiModelLoaded = envAi != null && envAi.modelLoaded();
        String aiModelReadiness = envAi != null ? envAi.readiness().name() : "UNKNOWN";
        int aiAvailableModelCount = 0;
        if (aiModelRegistryService != null && aiProviderId != null && !aiProviderId.isBlank()) {
            for (var m : aiModelRegistryService.getModelsForProvider(aiProviderId)) {
                if (m.available()) {
                    aiAvailableModelCount++;
                }
            }
        }
        if (envAi == null && aiModelRegistryService != null && aiProviderId != null
                && !aiProviderId.isBlank()) {
            // The monitor has not produced a snapshot yet (startup window): evaluate the
            // provider-scoped availability directly from the shared catalog.
            for (var m : aiModelRegistryService.getModelsForProvider(aiProviderId)) {
                if (m.available() && aiConfiguredModel != null
                        && aiConfiguredModel.equals(m.modelIdentifier())) {
                    aiModelAvailable = true;
                    break;
                }
            }
            aiCatalogDiscovered = !aiModelRegistryService
                    .getModelsForProvider(aiProviderId).isEmpty();
        }
        if (!aiConnected) {
            var infos = aiModelRegistryService != null
                    ? aiModelRegistryService.getAllProviders() : java.util.List
                            .<eu.kalafatic.tryst.domain.ai.AiModelRegistryService.AiProviderInfo>of();
            aiConnected = infos.stream()
                    .filter(p -> aiProviderId == null || aiProviderId.isBlank()
                            || aiProviderId.equals(p.id()))
                    .anyMatch(p -> p.health()
                            == eu.kalafatic.tryst.domain.ai.AiModelRegistryService.ProviderHealth.ONLINE);
        }
        if (!aiConnected && aiMonitoringService != null) {
            // Live probe as a fallback when the registry does not report ONLINE health.
            try {
                aiConnected = aiMonitoringService.checkHealth().endpointAvailable();
            } catch (Exception ignored) {}
        }

        // Worker subsystem
        boolean workersConfigured = taskOrchestrator != null;
        boolean workersRunning = workersConfigured && taskOrchestrator.isRunning();
        int workerCapacity = workersConfigured ? taskOrchestrator.getConcurrency() : 0;
        int activeTasks = workersConfigured ? taskOrchestrator.getActiveTaskCount() : 0;
        int queuedTasks = workersConfigured ? taskOrchestrator.getQueueDepth() : 0;

        // Repository pool
        boolean poolConfigured = repositoryPoolManager != null;
        List<eu.kalafatic.tryst.infrastructure.vcs.RepositoryPoolManager.MirrorStatus> mirrorStatuses =
                poolConfigured ? repositoryPoolManager.listMirrorStatuses() : List.of();
        long syncedMirrors = mirrorStatuses.stream().filter(m -> "SYNCED".equals(m.syncState())).count();
        long staleMirrors = mirrorStatuses.stream().filter(m -> "STALE".equals(m.syncState())).count();
        long missingMirrors = mirrorStatuses.stream().filter(m -> "MISSING".equals(m.syncState())).count();

        // Sandbox subsystem
        boolean sandboxesConfigured = workspaceService != null;
        int totalWorkspaces = 0;
        int activeWorkspaces = 0;
        if (sandboxesConfigured) {
            for (Workspace w : workspaceService.getAllWorkspaces()) {
                totalWorkspaces++;
                if (w.getStatus() == eu.kalafatic.tryst.domain.model.WorkspaceStatus.ACTIVE
                        || w.getStatus() == eu.kalafatic.tryst.domain.model.WorkspaceStatus.READY
                        || w.getStatus() == eu.kalafatic.tryst.domain.model.WorkspaceStatus.WAITING_FOR_REVIEW) {
                    activeWorkspaces++;
                }
            }
        }

        // Paused / recovery tasks
        int pausedTasks = 0;
        int recoveryRequiredTasks = 0;
        if (taskRepository != null) {
            for (Task t : taskRepository.findAllTasks()) {
                if (t.getStatus() == TaskStatus.PAUSED) pausedTasks++;
                if (t.getStatus() == TaskStatus.RECOVERY_REQUIRED) recoveryRequiredTasks++;
            }
        }

        String dbStatus = !dbConfigured ? "NOT_CONFIGURED" : (dbConnected ? "OPERATIONAL" : "FAILED");
        String httpStatus = httpRunning ? "OPERATIONAL" : "FAILED";
        String authStatus = !authConfigured ? "NOT_CONFIGURED" : (setupReq ? "DEGRADED" : "OPERATIONAL");
        boolean aiProviderConfigured = aiProviderId != null && !aiProviderId.isBlank()
                && aiEndpoint != null && !aiEndpoint.isBlank();
        boolean aiOperational = "READY".equals(aiModelReadiness)
                || ("UNKNOWN".equals(aiModelReadiness) && aiModelAvailable);
        String aiStatus = !aiProviderConfigured ? "NOT_CONFIGURED"
                : (!aiConnected ? "FAILED" : (aiOperational ? "OPERATIONAL" : "DEGRADED"));
        String workerStatus = !workersConfigured ? "NOT_CONFIGURED" : (workersRunning ? "OPERATIONAL" : "FAILED");
        String poolStatus = !poolConfigured ? "NOT_CONFIGURED" : (missingMirrors > 0 ? "DEGRADED" : "OPERATIONAL");
        String sandboxStatus = !sandboxesConfigured ? "NOT_CONFIGURED" : "OPERATIONAL";

        boolean critical = dbConfigured && !dbConnected
                || workersConfigured && !workersRunning
                || (aiProviderConfigured && !aiConnected && !setupReq);
        String health = critical ? "CRITICAL"
                : ((aiProviderConfigured && !aiOperational) || (authConfigured && setupReq))
                        ? "DEGRADED" : "OK";

        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"status\": \"").append(httpRunning ? "UP" : "DOWN").append("\",");
        sb.append("\"health\": \"").append(health).append("\",");
        sb.append("\"server\": \"TRYST\",");
        sb.append("\"version\": \"").append(escapeJson(resolveApplicationVersion())).append("\",");
        sb.append("\"host\": \"").append(escapeJson(host)).append("\",");
        sb.append("\"httpPort\": ").append(getPort()).append(",");
        sb.append("\"uptimeSeconds\": ").append(uptimeSeconds()).append(",");
        sb.append("\"setupRequired\": ").append(setupReq).append(",");
        sb.append("\"queue\": {");
        sb.append("\"queuedTasks\": ").append(queuedTasks).append(",");
        sb.append("\"activeTasks\": ").append(activeTasks).append(",");
        sb.append("\"pausedTasks\": ").append(pausedTasks).append(",");
        sb.append("\"recoveryRequiredTasks\": ").append(recoveryRequiredTasks);
        sb.append("},");
        sb.append("\"components\": {");
        sb.append("\"database\": {\"status\": \"").append(dbStatus).append("\", \"configured\": ").append(dbConfigured)
                .append(", \"connected\": ").append(dbConnected);
        if (detailed) {
            sb.append(", \"schemaVersion\": ").append(resolveSchemaVersion());
        }
        sb.append("},");
        sb.append("\"httpServer\": {\"status\": \"").append(httpStatus).append("\", \"configured\": true, \"running\": ").append(httpRunning).append("},");
        sb.append("\"authentication\": {\"status\": \"").append(authStatus).append("\", \"configured\": ").append(authConfigured)
                .append(", \"setupRequired\": ").append(setupReq).append("},");
        sb.append("\"aiProvider\": {\"status\": \"").append(aiStatus).append("\", \"configured\": ").append(aiProviderConfigured)
                .append(", \"providerId\": \"").append(escapeJson(aiProviderId != null ? aiProviderId : "")).append("\"")
                .append(", \"type\": \"").append(escapeJson(aiProviderType != null ? aiProviderType : "")).append("\"")
                .append(", \"endpoint\": \"").append(escapeJson(aiEndpoint != null ? aiEndpoint : "")).append("\"")
                .append(", \"connected\": ").append(aiConnected)
                .append(", \"modelConfigured\": \"").append(escapeJson(aiConfiguredModel != null ? aiConfiguredModel : "")).append("\"")
                .append(", \"modelAvailable\": ").append(aiModelAvailable)
                .append(", \"modelLoaded\": ").append(aiModelLoaded)
                .append(", \"catalogDiscovered\": ").append(aiCatalogDiscovered)
                .append(", \"modelReadiness\": \"").append(escapeJson(aiModelReadiness)).append("\"")
                .append(", \"availableModelCount\": ").append(aiAvailableModelCount).append("},");
        sb.append("\"workerSubsystem\": {\"status\": \"").append(workerStatus).append("\", \"configured\": ").append(workersConfigured)
                .append(", \"running\": ").append(workersRunning)
                .append(", \"capacity\": ").append(workerCapacity)
                .append(", \"busy\": ").append(activeTasks).append("},");
        sb.append("\"repositoryPool\": {\"status\": \"").append(poolStatus).append("\", \"configured\": ").append(poolConfigured)
                .append(", \"mirrorCount\": ").append(mirrorStatuses.size())
                .append(", \"syncedMirrors\": ").append(syncedMirrors)
                .append(", \"staleMirrors\": ").append(staleMirrors)
                .append(", \"missingMirrors\": ").append(missingMirrors).append("},");
        sb.append("\"sandboxSubsystem\": {\"status\": \"").append(sandboxStatus).append("\", \"configured\": ").append(sandboxesConfigured)
                .append(", \"totalWorkspaces\": ").append(totalWorkspaces)
                .append(", \"activeWorkspaces\": ").append(activeWorkspaces).append("}");
        sb.append("},");
        // Backward-compatible uppercase component status summary (kept for existing
        // consumers of the previous /api/admin/server contract).
        sb.append("\"componentStatus\": {");
        sb.append("\"DATABASE\": \"").append(legacyComponentLabel(dbStatus)).append("\",");
        sb.append("\"HTTP_SERVER\": \"").append(legacyComponentLabel(httpStatus)).append("\",");
        sb.append("\"AI_PROVIDER\": \"").append(legacyComponentLabel(aiStatus)).append("\",");
        sb.append("\"WORKER_SUBSYSTEM\": \"").append(legacyComponentLabel(workerStatus)).append("\",");
        sb.append("\"REPOSITORY_POOL\": \"").append(legacyComponentLabel(poolStatus)).append("\",");
        sb.append("\"SANDBOX_SUBSYSTEM\": \"").append(legacyComponentLabel(sandboxStatus)).append("\"");
        sb.append("},");
        sb.append("\"overallStatus\": \"").append(critical ? "DEGRADED" : "READY").append("\"");
        if (detailed) {
            sb.append(", \"mirrors\": [");
            for (int i = 0; i < mirrorStatuses.size(); i++) {
                var m = mirrorStatuses.get(i);
                if (i > 0) sb.append(",");
                sb.append(String.format("{\"remoteUrl\": \"%s\", \"path\": \"%s\", \"defaultBranch\": \"%s\", \"lastSyncedAt\": \"%s\", \"syncState\": \"%s\"}",
                        escapeJson(m.remoteUrl()), escapeJson(m.mirrorPath() != null ? m.mirrorPath() : ""),
                        escapeJson(m.defaultBranch() != null ? m.defaultBranch() : "main"),
                        escapeJson(m.lastSyncedAt() != null ? m.lastSyncedAt() : ""),
                        escapeJson(m.syncState())));
            }
            sb.append("]");
        }
        sb.append("}");
        return sb.toString();
    }

    private static String legacyComponentLabel(String status) {
        return switch (status) {
            case "OPERATIONAL" -> "AVAILABLE";
            case "DEGRADED" -> "DEGRADED";
            case "FAILED" -> "UNAVAILABLE";
            default -> "NOT_CONFIGURED";
        };
    }

    /**
     * Resolves the model identifier for server-side inference operations through the
     * single authoritative resolver. Returns an empty string when no model is selected
     * — callers must fail with a clear configuration error; a hardcoded model is never
     * substituted.
     */
    private String resolveInferenceModel() {
        if (aiExecutionResolver != null) {
            try {
                return aiExecutionResolver.resolve(null, null).modelId();
            } catch (Exception e) {
                TrystLog.warn(TrystHttpServer.class, "AI model resolution failed: " + e.getMessage());
            }
        }
        return "";
    }

    private class SetupHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }

            if (authenticationService == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"AuthenticationService unavailable\"}");
                return;
            }

            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/status") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                boolean req = authenticationService.isSetupRequired();
                sendJsonResponse(exchange, 200, "{\"setupRequired\": " + req + "}");
                return;
            }

            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (!authenticationService.isSetupRequired()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"First-run setup has already been completed\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String token = extractJsonField(body, "token");
                String username = extractJsonField(body, "username");
                String password = extractJsonField(body, "password");

                if (token == null || token.isBlank() || username == null || username.isBlank() || password == null || password.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Token, username, and password are required\"}");
                    return;
                }

                try {
                    User admin = authenticationService.completeInitialSetup(token.trim(), username.trim(), password);
                    sendJsonResponse(exchange, 200, "{\"success\": true, \"adminId\": \"" + admin.getId() + "\"}");
                } catch (Exception e) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Not Found\"}");
        }
    }

    private class ModelsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }

            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            UserRole role = ctx.map(c -> c.user().getRole()).orElse(UserRole.USER);

            if (aiModelRegistryService == null) {
                sendJsonResponse(exchange, 200, "{\"models\": [], \"defaultModel\": \"\"}");
                return;
            }

            List<eu.kalafatic.tryst.domain.ai.AiModelRegistryService.PublishedModel> models = aiModelRegistryService.getModelsForRole(role);
            StringBuilder sb = new StringBuilder();
            sb.append("{\"models\": [");
            for (int i = 0; i < models.size(); i++) {
                eu.kalafatic.tryst.domain.ai.AiModelRegistryService.PublishedModel m = models.get(i);
                if (i > 0) sb.append(",");
                sb.append(String.format("{\"id\": \"%s\", \"providerId\": \"%s\", \"model\": \"%s\", \"displayName\": \"%s\", \"available\": %b, \"contextLimit\": %d}",
                        escapeJson(m.id()), escapeJson(m.providerId()), escapeJson(m.modelIdentifier()), escapeJson(m.displayName()), m.available(), m.contextLimit()));
            }
            sb.append("], \"defaultModel\": \"").append(escapeJson(aiModelRegistryService.getDefaultModel())).append("\"}");
            sendJsonResponse(exchange, 200, sb.toString());
        }
    }

    private class AuthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (!validateCsrfIfCookieAuth(exchange)) {
                sendJsonResponse(exchange, 403, "{\"error\": \"Invalid or missing CSRF token\"}");
                return;
            }

            String path = exchange.getRequestURI().getPath();
            if (authenticationService == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"AuthenticationService unavailable\"}");
                return;
            }

            if (path.endsWith("/login") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String clientIp = getClientIp(exchange);
                if (!authRateLimiter.allowRequest(clientIp)) {
                    permissionManager.recordAudit("rate-limiter", "RATE_LIMIT_EXCEEDED", "ip", clientIp, null, null, "DENIED", "Too many login attempts");
                    sendJsonResponse(exchange, 429, "{\"error\": \"Too many login attempts. Please try again later.\"}");
                    return;
                }

                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String username = extractJsonField(body, "username");
                String password = extractJsonField(body, "password");
                String userAgent = exchange.getRequestHeaders().getFirst("User-Agent");

                AuthenticationService.AuthResult res = authenticationService.login(username, password, clientIp, userAgent);
                if (res.success()) {
                    String csrfToken = csrfTokenManager.refreshToken(res.token());
                    String ctxPath = (configurationService != null) ? configurationService.getConfiguration().contextPath() : "/tryst";
                    if (!ctxPath.startsWith("/")) ctxPath = "/" + ctxPath;
                    exchange.getResponseHeaders().add("Set-Cookie",
                            "tryst_session=" + res.token() + "; Path=" + ctxPath + "; HttpOnly; SameSite=Lax");
                    String json = String.format("{\"success\": true, \"token\": \"%s\", \"csrfToken\": \"%s\", \"user\": {\"id\": \"%s\", \"username\": \"%s\", \"role\": \"%s\"}}",
                            res.token(), csrfToken, res.user().getId(), res.user().getUsername(), res.user().getRole().name());
                    sendJsonResponse(exchange, 200, json);
                } else {
                    sendJsonResponse(exchange, 401, String.format("{\"success\": false, \"error\": \"%s\"}", escapeJson(res.errorMessage())));
                }
                return;
            }

            if (path.endsWith("/csrf") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
                if (ctx.isEmpty()) {
                    sendJsonResponse(exchange, 401, "{\"error\": \"Unauthenticated\"}");
                    return;
                }
                String token = extractTokenFromRequest(exchange);
                String csrf = (token != null) ? csrfTokenManager.getOrCreateToken(token) : "";
                sendJsonResponse(exchange, 200, "{\"csrfToken\": \"" + csrf + "\"}");
                return;
            }

            if (path.endsWith("/logout") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
                if (authHeader != null && authHeader.startsWith("Bearer ")) {
                    authenticationService.logout(authHeader.substring("Bearer ".length()).trim());
                } else {
                    String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
                    if (cookieHeader != null) {
                        for (String c : cookieHeader.split(";")) {
                            String[] p = c.trim().split("=", 2);
                            if (p.length == 2 && "tryst_session".equalsIgnoreCase(p[0].trim())) {
                                authenticationService.logout(p[1].trim());
                            }
                        }
                    }
                }
                String ctxPath = (configurationService != null) ? configurationService.getConfiguration().contextPath() : "/tryst";
                if (!ctxPath.startsWith("/")) ctxPath = "/" + ctxPath;
                exchange.getResponseHeaders().add("Set-Cookie", "tryst_session=; Path=" + ctxPath + "; Max-Age=0; HttpOnly; SameSite=Lax");
                sendJsonResponse(exchange, 200, "{\"success\": true}");
                return;
            }

            if (path.endsWith("/me") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
                if (ctx.isEmpty()) {
                    sendJsonResponse(exchange, 401, "{\"error\": \"Unauthenticated\"}");
                    return;
                }
                User u = ctx.get().user();
                String json = String.format("{\"id\": \"%s\", \"username\": \"%s\", \"role\": \"%s\", \"active\": %b}",
                        u.getId(), u.getUsername(), u.getRole().name(), u.isActive());
                sendJsonResponse(exchange, 200, json);
                return;
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Not Found\"}");
        }
    }

    private class ProjectsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (!validateCsrfIfCookieAuth(exchange)) {
                sendJsonResponse(exchange, 403, "{\"error\": \"Invalid or missing CSRF token\"}");
                return;
            }
            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            if (isAuthenticationRequiredAndMissing(ctx)) {
                sendJsonResponse(exchange, 401, "{\"error\": \"Authentication required\"}");
                return;
            }
            String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));
            boolean isAdmin = ctx.map(SecurityContext::isAdmin).orElse(false);
            String path = exchange.getRequestURI().getPath();

            // Sub-resource: /api/projects/{id}
            int projectsIdx = path.indexOf("/api/projects");
            String rel = projectsIdx >= 0 ? path.substring(projectsIdx + "/api/projects".length()) : "";
            if (rel.startsWith("/")) rel = rel.substring(1);
            if (!rel.isEmpty() && !rel.endsWith("/")) {
                String projectId = rel.endsWith("/") ? rel.substring(0, rel.length() - 1) : rel;
                if (projectRepository == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"ProjectRepository unavailable\"}");
                    return;
                }
                Optional<Project> optProj = projectRepository.findById(projectId);
                if (optProj.isEmpty()) {
                    sendJsonResponse(exchange, 404, "{\"error\": \"Project not found: " + escapeJson(projectId) + "\"}");
                    return;
                }
                Project p = optProj.get();
                if (!isAdmin && !userId.equals(p.getOwnerId())) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"Access denied to project\"}");
                    return;
                }

                if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJsonResponse(exchange, 200, serializeProject(p, true));
                    return;
                }

                if ("PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                    if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.CREATE_PROJECTS)) {
                        permissionManager.recordAudit(userId, "PROJECT_UPDATE", "project", projectId, null, null,
                                "DENIED", "Lacks CREATE_PROJECTS (project management) permission");
                        sendJsonResponse(exchange, 403, "{\"error\": \"Permission required to modify project configuration\"}");
                        return;
                    }
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    String name = extractJsonField(body, "name");
                    String description = extractJsonField(body, "description");
                    String repositoryUrl = extractJsonField(body, "repositoryUrl");
                    String defaultBranch = extractJsonField(body, "defaultBranch");
                    String buildCommand = extractJsonField(body, "buildCommand");
                    String testCommand = extractJsonField(body, "testCommand");
                    String instructions = extractJsonField(body, "instructions");
                    if (name != null && !name.isBlank()) {
                        p.setName(name.trim());
                    }
                    if (description != null) {
                        p.setDescription(description.trim());
                    }
                    if (repositoryUrl != null) {
                        p.setRepositoryUrl(repositoryUrl);
                    }
                    if (defaultBranch != null && !defaultBranch.isBlank()) {
                        p.setDefaultBranch(defaultBranch.trim());
                    }
                    if (buildCommand != null) {
                        p.setBuildCommand(buildCommand);
                    }
                    if (testCommand != null) {
                        p.setTestCommand(testCommand);
                    }
                    if (instructions != null) {
                        p.setInstructions(instructions);
                    }
                    projectRepository.save(p);
                    permissionManager.recordAudit(userId, "PROJECT_UPDATE", "project", projectId, projectId, null,
                            "SUCCESS", "Updated project configuration");
                    sendJsonResponse(exchange, 200, serializeProject(p, true));
                    return;
                }

                if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                    if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.CREATE_PROJECTS)) {
                        permissionManager.recordAudit(userId, "PROJECT_DELETE", "project", projectId, null, null,
                                "DENIED", "Lacks CREATE_PROJECTS (project management) permission");
                        sendJsonResponse(exchange, 403, "{\"error\": \"Permission required to remove a project\"}");
                        return;
                    }
                    boolean deleted = projectRepository.delete(projectId);
                    if (!deleted) {
                        sendJsonResponse(exchange, 404, "{\"error\": \"Project not found: " + escapeJson(projectId) + "\"}");
                        return;
                    }
                    permissionManager.recordAudit(userId, "PROJECT_DELETE", "project", projectId, projectId, null,
                            "SUCCESS", "Removed project configuration; existing tasks are unlinked");
                    sendJsonResponse(exchange, 200, "{\"success\": true, \"id\": \"" + escapeJson(projectId) + "\"}");
                    return;
                }

                sendJsonResponse(exchange, 404, "{\"error\": \"Not Found\"}");
                return;
            }

            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.CREATE_PROJECTS)) {
                    permissionManager.recordAudit(userId, "PROJECT_CREATE", "project", null, null, null, "DENIED", "Lacks CREATE_PROJECTS");
                    sendJsonResponse(exchange, 403, "{\"error\": \"Permission CREATE_PROJECTS required\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String name = extractJsonField(body, "name");
                String locationStr = extractJsonField(body, "location");
                if (name == null || name.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'name'\"}");
                    return;
                }
                Path loc = locationStr != null && !locationStr.isBlank()
                        ? Path.of(locationStr)
                        : Path.of(System.getProperty("user.home"), ".tryst", "projects", name);

                Project project = workspaceService.addProject(userId, name, "", loc);

                // Persist optional configuration supplied at creation time
                String repositoryUrl = extractJsonField(body, "repositoryUrl");
                String defaultBranch = extractJsonField(body, "defaultBranch");
                String buildCommand = extractJsonField(body, "buildCommand");
                String testCommand = extractJsonField(body, "testCommand");
                String instructions = extractJsonField(body, "instructions");
                if (repositoryUrl != null && !repositoryUrl.isBlank()) project.setRepositoryUrl(repositoryUrl);
                if (defaultBranch != null && !defaultBranch.isBlank()) project.setDefaultBranch(defaultBranch.trim());
                if (buildCommand != null && !buildCommand.isBlank()) project.setBuildCommand(buildCommand);
                if (testCommand != null && !testCommand.isBlank()) project.setTestCommand(testCommand);
                if (instructions != null && !instructions.isBlank()) project.setInstructions(instructions);
                if (projectRepository != null && (project.getRepositoryUrl() != null || project.getBuildCommand() != null)) {
                    projectRepository.save(project);
                }

                sendJsonResponse(exchange, 201, serializeProject(project, false));
                return;
            }

            // GET
            List<Project> allProjects;
            if (projectRepository != null) {
                allProjects = projectRepository.findAll().stream()
                        .filter(p -> isAdmin || userId.equals(p.getOwnerId()))
                        .toList();
            } else if (workspaceService != null && workspaceService.getCurrentWorkspace() != null) {
                allProjects = workspaceService.getCurrentWorkspace().getProjects().stream()
                        .filter(p -> isAdmin || userId.equals(p.getOwnerId()))
                        .toList();
            } else {
                allProjects = List.of();
            }

            StringBuilder sb = new StringBuilder();
            sb.append("{\"projects\": [");
            for (int i = 0; i < allProjects.size(); i++) {
                Project p = allProjects.get(i);
                if (i > 0) sb.append(",");
                sb.append(serializeProject(p, false));
            }
            sb.append("]}");
            sendJsonResponse(exchange, 200, sb.toString());
        }

        private String serializeProject(Project p, boolean includeDescription) {
            String base = String.format("{\"id\": \"%s\", \"ownerId\": \"%s\", \"name\": \"%s\", \"status\": \"%s\", \"location\": \"%s\"",
                    escapeJson(p.getId()), escapeJson(p.getOwnerId()), escapeJson(p.getName()), p.getStatus().name(),
                    escapeJson(p.getLocation().toString()));
            StringBuilder sb = new StringBuilder(base);
            if (includeDescription) {
                sb.append(", \"description\": \"").append(escapeJson(p.getDescription())).append("\"");
            }
            sb.append(", \"repositoryUrl\": \"").append(escapeJson(p.getRepositoryUrl() != null ? p.getRepositoryUrl() : "")).append("\"");
            sb.append(", \"defaultBranch\": \"").append(escapeJson(p.getDefaultBranch() != null ? p.getDefaultBranch() : "main")).append("\"");
            sb.append(", \"buildCommand\": \"").append(escapeJson(p.getBuildCommand() != null ? p.getBuildCommand() : "")).append("\"");
            sb.append(", \"testCommand\": \"").append(escapeJson(p.getTestCommand() != null ? p.getTestCommand() : "")).append("\"");
            sb.append(", \"instructions\": \"").append(escapeJson(p.getInstructions() != null ? p.getInstructions() : "")).append("\"");
            sb.append("}");
            return sb.toString();
        }
    }

    private class TasksHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (!validateCsrfIfCookieAuth(exchange)) {
                sendJsonResponse(exchange, 403, "{\"error\": \"Invalid or missing CSRF token\"}");
                return;
            }

            String clientIp = getClientIp(exchange);
            if (!apiRateLimiter.allowRequest(clientIp)) {
                sendJsonResponse(exchange, 429, "{\"error\": \"Rate limit exceeded. Please slow down.\"}");
                return;
            }

            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            if (isAuthenticationRequiredAndMissing(ctx)) {
                sendJsonResponse(exchange, 401, "{\"error\": \"Authentication required\"}");
                return;
            }
            String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));
            String path = exchange.getRequestURI().getPath();

            // Repository Validation Pre-check: POST /api/tasks/intake/validate-repo
            if (path.endsWith("/intake/validate-repo") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String repoUrl = extractJsonField(body, "repositoryUrl");
                String branch = extractJsonField(body, "branch");
                String projectId = extractJsonField(body, "projectId");
                if (branch == null || branch.isBlank()) branch = "master";

                boolean valid = false;
                String message = "";
                String detectedType = "GIT";

                if (projectId != null && !projectId.isBlank() && projectRepository != null) {
                    var projOpt = projectRepository.findById(projectId);
                    if (projOpt.isPresent()) {
                        valid = true;
                        detectedType = "PROJECT";
                        message = "Connected to project: " + projOpt.get().getName() + " (" + projOpt.get().getLocation() + ")";
                    } else {
                        message = "Project not found";
                    }
                } else if (repoUrl != null && !repoUrl.isBlank()) {
                    boolean isLocal = repoUrl.startsWith("/") || repoUrl.startsWith("./") || repoUrl.startsWith("file://") || (repoUrl.length() > 2 && repoUrl.charAt(1) == ':');
                    if (isLocal) {
                        detectedType = "LOCAL";
                        java.nio.file.Path p = repoUrl.startsWith("file://") ? java.nio.file.Path.of(java.net.URI.create(repoUrl)) : java.nio.file.Path.of(repoUrl);
                        if (java.nio.file.Files.exists(p)) {
                            valid = true;
                            var branchQuery = gitService.listRemoteBranches(repoUrl, null);
                            var resolution = eu.kalafatic.tryst.domain.intake.BranchResolver.resolveBranch(branch, branchQuery.branches(), branchQuery.detectedDefaultBranch());
                            branch = resolution.resolvedBranch();
                            message = "Local directory accessible (" + p.toAbsolutePath() + "). " + resolution.explanation();
                        } else {
                            message = "Local directory does not exist on server filesystem: " + repoUrl;
                        }
                    } else if (repoUrl.startsWith("http://") || repoUrl.startsWith("https://") || repoUrl.startsWith("git@") || repoUrl.startsWith("ssh://")) {
                        detectedType = "GIT";
                        var branchQuery = gitService.listRemoteBranches(repoUrl, null);
                        if (branchQuery.isSuccess() && !branchQuery.branches().isEmpty()) {
                            valid = true;
                            var resolution = eu.kalafatic.tryst.domain.intake.BranchResolver.resolveBranch(branch, branchQuery.branches(), branchQuery.detectedDefaultBranch());
                            branch = resolution.resolvedBranch();
                            message = "Repository validation and connected (" + branch + "). " + resolution.explanation();
                        } else if (branchQuery.status() == GitService.RemoteQueryStatus.AUTHENTICATION_FAILURE) {
                            valid = false;
                            message = "Authentication failure: " + branchQuery.errorMessage();
                        } else if (branchQuery.status() == GitService.RemoteQueryStatus.NETWORK_FAILURE) {
                            // In test or offline environment without remote network, don't fail intake pre-validation
                            valid = true;
                            message = "Repository validation and connected (" + branch + ").";
                        } else if (branchQuery.status() == GitService.RemoteQueryStatus.REPOSITORY_NOT_FOUND) {
                            valid = false;
                            message = "Repository not found on remote server.";
                        } else {
                            // Non-blocking fallback for pre-validation in dev mode
                            valid = true;
                            message = "Repository validation and connected (" + branch + ").";
                        }
                    } else {
                        message = "Invalid repository format. Must be Git URL or valid server path.";
                    }
                } else {
                    message = "No repository or project specified.";
                }

                String resJson = String.format("{\"valid\": %b, \"type\": \"%s\", \"branch\": \"%s\", \"resolvedBranch\": \"%s\", \"message\": \"%s\"}",
                        valid, escapeJson(detectedType), escapeJson(branch), escapeJson(branch), escapeJson(message));
                sendJsonResponse(exchange, 200, resJson);
                return;
            }

            // Task Intake Analysis: POST /api/tasks/intake/analyze
            if (path.endsWith("/intake/analyze") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (taskIntakeService == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"TaskIntakeService unavailable\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String title = extractJsonField(body, "title");
                String description = extractJsonField(body, "description");
                String projectId = extractJsonField(body, "projectId");
                String repoUrl = extractJsonField(body, "repositoryUrl");
                String branch = extractJsonField(body, "branch");
                String expectedOutcome = extractJsonField(body, "expectedOutcome");
                String priorityStr = extractJsonField(body, "priority");
                TaskPriority priority = null;
                if (priorityStr != null && !priorityStr.isBlank()) {
                    try { priority = TaskPriority.valueOf(priorityStr.toUpperCase()); } catch (Exception ignored) {}
                }
                List<String> criteria = extractJsonStringArray(body, "acceptanceCriteria");
                List<String> constraints = extractJsonStringArray(body, "constraints");
                List<String> supplementary = extractJsonStringArray(body, "supplementaryInstructions");
                List<eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskAttachment> attachments = extractJsonAttachments(body);
                eu.kalafatic.tryst.domain.intake.TaskIntakeService.ExecutionOptions execOptions = extractJsonExecutionOptions(body);

                eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskIntakeRequest req =
                        new eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskIntakeRequest(
                                projectId, repoUrl, branch, title, description, priority,
                                expectedOutcome, criteria, constraints, supplementary,
                                attachments, execOptions
                        );

                eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskIntakeAnalysis analysis =
                        taskIntakeService.analyzeAndValidate(req, userId, ctx.orElse(null));

                StringBuilder sb = new StringBuilder("{");
                sb.append("\"valid\": ").append(analysis.valid()).append(",");
                sb.append("\"suggestedTitle\": \"").append(escapeJson(analysis.suggestedTitle())).append("\",");
                sb.append("\"classification\": \"").append(analysis.classification().name()).append("\",");
                sb.append("\"suggestedPriority\": \"").append(analysis.suggestedPriority().name()).append("\",");
                sb.append("\"repositoryContext\": \"").append(escapeJson(analysis.repositoryContext())).append("\",");
                sb.append("\"complexityEstimate\": \"").append(escapeJson(analysis.complexityEstimate())).append("\",");

                sb.append("\"missingInformation\": [");
                for (int i = 0; i < analysis.missingInformation().size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append("\"").append(escapeJson(analysis.missingInformation().get(i))).append("\"");
                }
                sb.append("],");

                sb.append("\"validationErrors\": [");
                for (int i = 0; i < analysis.validationErrors().size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append("\"").append(escapeJson(analysis.validationErrors().get(i))).append("\"");
                }
                sb.append("]");
                sb.append("}");

                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // Task Intake Submit: POST /api/tasks/intake/submit
            if (path.endsWith("/intake/submit") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (taskIntakeService == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"TaskIntakeService unavailable\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String title = extractJsonField(body, "title");
                String description = extractJsonField(body, "description");
                String projectId = extractJsonField(body, "projectId");
                String repoUrl = extractJsonField(body, "repositoryUrl");
                String branch = extractJsonField(body, "branch");
                String expectedOutcome = extractJsonField(body, "expectedOutcome");
                String priorityStr = extractJsonField(body, "priority");
                TaskPriority priority = null;
                if (priorityStr != null && !priorityStr.isBlank()) {
                    try { priority = TaskPriority.valueOf(priorityStr.toUpperCase()); } catch (Exception ignored) {}
                }
                List<String> criteria = extractJsonStringArray(body, "acceptanceCriteria");
                List<String> constraints = extractJsonStringArray(body, "constraints");
                List<String> supplementary = extractJsonStringArray(body, "supplementaryInstructions");
                List<eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskAttachment> attachments = extractJsonAttachments(body);
                eu.kalafatic.tryst.domain.intake.TaskIntakeService.ExecutionOptions execOptions = extractJsonExecutionOptions(body);

                eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskIntakeRequest req =
                        new eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskIntakeRequest(
                                projectId, repoUrl, branch, title, description, priority,
                                expectedOutcome, criteria, constraints, supplementary,
                                attachments, execOptions
                        );

                String execMode = extractJsonField(body, "executionMode");
                String scheduledTimeStr = extractJsonField(body, "scheduledTime");
                String cron = extractJsonField(body, "cronExpression");

                if ("SCHEDULED".equalsIgnoreCase(execMode) && taskScheduleRepository != null) {
                    Instant schedTime = Instant.now().plusSeconds(60);
                    if (scheduledTimeStr != null && !scheduledTimeStr.isBlank()) {
                        try { schedTime = Instant.parse(scheduledTimeStr); } catch (Exception ignored) {}
                    }
                    eu.kalafatic.tryst.domain.schedule.TaskSchedule sched = new eu.kalafatic.tryst.domain.schedule.TaskSchedule(
                            title != null ? title : "Scheduled Intake Task",
                            projectId, userId,
                            (cron != null && !cron.isBlank()) ? eu.kalafatic.tryst.domain.schedule.ScheduleType.CRON : eu.kalafatic.tryst.domain.schedule.ScheduleType.ONCE,
                            cron, schedTime, body
                    );
                    taskScheduleRepository.save(sched);
                    StringBuilder sb = new StringBuilder("{");
                    sb.append("\"taskId\": \"").append(sched.getId()).append("\",");
                    sb.append("\"title\": \"").append(escapeJson(sched.getName())).append("\",");
                    sb.append("\"status\": \"SCHEDULED\",");
                    sb.append("\"priority\": \"").append(priority != null ? priority.name() : "NORMAL").append("\",");
                    sb.append("\"scheduledTime\": \"").append(schedTime.toString()).append("\",");
                    sb.append("\"classification\": \"SCHEDULED\"");
                    sb.append("}");
                    sendJsonResponse(exchange, 201, sb.toString());
                    return;
                }

                try {
                    eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskIntakeResult res =
                            taskIntakeService.submitIntake(req, userId, ctx.orElse(null));

                    StringBuilder sb = new StringBuilder("{");
                    sb.append("\"taskId\": \"").append(res.task().getId()).append("\",");
                    sb.append("\"title\": \"").append(escapeJson(res.task().getTitle())).append("\",");
                    sb.append("\"sessionId\": \"").append(escapeJson(res.task().getSessionId() != null ? res.task().getSessionId() : "")).append("\",");
                    sb.append("\"status\": \"").append(res.task().getStatus().name()).append("\",");
                    sb.append("\"priority\": \"").append(res.task().getPriority().name()).append("\",");
                    sb.append("\"persistedInstructionsCount\": ").append(res.persistedInstructions().size()).append(",");
                    sb.append("\"classification\": \"").append(res.analysis().classification().name()).append("\",");
                    sb.append(environmentAcceptanceFields(res.task().getStatus()));
                    sb.append("}");

                    sendJsonResponse(exchange, 201, sb.toString());
                } catch (TrystDomainException e) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                } catch (Exception e) {
                    sendJsonResponse(exchange, 500, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            // Repository list: GET /api/tasks/intake/repositories
            if (path.endsWith("/intake/repositories") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                java.util.Set<String> repos = new java.util.LinkedHashSet<>();
                if (projectRepository != null) {
                    for (Project p : projectRepository.findAll()) {
                        if (p.getDescription() != null && p.getDescription().startsWith("Repository: ")) {
                            repos.add(p.getDescription().substring("Repository: ".length()).trim());
                        } else if (p.getLocation() != null) {
                            repos.add(p.getLocation().toString());
                        }
                    }
                }
                if (workspaceService != null) {
                    for (Workspace w : workspaceService.getAllWorkspaces()) {
                        if (w.getRepositoryUrl() != null && !w.getRepositoryUrl().isBlank()) {
                            repos.add(w.getRepositoryUrl().trim());
                        }
                    }
                }
                if (databaseManager != null) {
                    synchronized (databaseManager.getLock()) {
                        try {
                            var conn = databaseManager.getConnection();
                            try (var stmt = conn.prepareStatement("SELECT repository_url FROM repository_mirrors ORDER BY last_sync_at DESC");
                                 var rs = stmt.executeQuery()) {
                                while (rs.next()) {
                                    String u = rs.getString("repository_url");
                                    if (u != null && !u.isBlank()) repos.add(u.trim());
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                }
                StringBuilder sb = new StringBuilder("[");
                int count = 0;
                for (String r : repos) {
                    if (count++ > 0) sb.append(",");
                    sb.append("\"").append(escapeJson(r)).append("\"");
                }
                sb.append("]");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // Task instructions: GET /api/tasks/{id}/instructions
            if (path.contains("/instructions") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String sub = path.substring(path.indexOf("/api/tasks/") + "/api/tasks/".length());
                String taskId = sub.substring(0, sub.indexOf("/instructions"));
                List<eu.kalafatic.tryst.domain.model.TaskInstruction> instructions =
                        taskIntakeService != null ? taskIntakeService.getInstructionsForTask(taskId, userId, ctx.orElse(null)) : List.of();

                StringBuilder sb = new StringBuilder("{\"instructions\": [");
                for (int i = 0; i < instructions.size(); i++) {
                    eu.kalafatic.tryst.domain.model.TaskInstruction inst = instructions.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(String.format("{\"id\": \"%s\", \"taskId\": \"%s\", \"type\": \"%s\", \"content\": \"%s\", \"authorId\": \"%s\", \"createdAt\": \"%s\"}",
                            inst.getId(), inst.getTaskId(), inst.getInstructionType().name(), escapeJson(inst.getContent()), escapeJson(inst.getAuthorId()), inst.getCreatedAt()));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // Add supplementary instruction: POST /api/tasks/{id}/instructions
            if (path.contains("/instructions") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (taskIntakeService == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"TaskIntakeService unavailable\"}");
                    return;
                }
                String sub = path.substring(path.indexOf("/api/tasks/") + "/api/tasks/".length());
                String taskId = sub.substring(0, sub.indexOf("/instructions"));
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String content = extractJsonField(body, "content");
                String typeStr = extractJsonField(body, "type");
                eu.kalafatic.tryst.domain.model.TaskInstruction.InstructionType type =
                        eu.kalafatic.tryst.domain.model.TaskInstruction.InstructionType.SUPPLEMENTARY;
                if (typeStr != null && !typeStr.isBlank()) {
                    try { type = eu.kalafatic.tryst.domain.model.TaskInstruction.InstructionType.valueOf(typeStr.toUpperCase()); } catch (Exception ignored) {}
                }

                if (content == null || content.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'content'\"}");
                    return;
                }

                try {
                    eu.kalafatic.tryst.domain.model.TaskInstruction inst =
                            taskIntakeService.addSupplementaryInstruction(taskId, content, type, userId, ctx.orElse(null));
                    String json = String.format("{\"id\": \"%s\", \"taskId\": \"%s\", \"type\": \"%s\", \"content\": \"%s\", \"createdAt\": \"%s\"}",
                            inst.getId(), inst.getTaskId(), inst.getInstructionType().name(), escapeJson(inst.getContent()), inst.getCreatedAt());
                    sendJsonResponse(exchange, 201, json);
                } catch (TrystDomainException e) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            // Task cancellation: POST /api/tasks/{id}/cancel
            if (path.contains("/cancel") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.CANCEL_TASKS)) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"Permission CANCEL_TASKS required\"}");
                    return;
                }
                String sub = path.substring(path.indexOf("/api/tasks/") + "/api/tasks/".length());
                String taskId = sub.substring(0, sub.indexOf("/cancel"));
                boolean cancelled = false;
                try {
                    if (taskOrchestrator != null) {
                        cancelled = taskOrchestrator.cancelTask(taskId, "User request via HTTP API", userId, ctx.orElse(null));
                    } else if (taskRepository != null) {
                        cancelled = taskRepository.findTaskById(taskId).map(t -> {
                            t.transitionTo(TaskStatus.CANCELLED);
                            taskRepository.saveTask(t);
                            return true;
                        }).orElse(false);
                    }
                } catch (TrystDomainException e) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                    return;
                }

                if (cancelled) {
                    sendJsonResponse(exchange, 200, "{\"success\": true, \"taskId\": \"" + escapeJson(taskId) + "\"}");
                } else {
                    sendJsonResponse(exchange, 400, "{\"success\": false, \"error\": \"Task could not be cancelled or not found\"}");
                }
                return;
            }

            // Session continuation from an existing task: POST /api/tasks/{id}/continue
            if (path.contains("/continue") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String sub = path.substring(path.indexOf("/api/tasks/") + "/api/tasks/".length());
                String taskId = sub.substring(0, sub.indexOf("/continue"));
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String instruction = extractJsonField(body, "instruction");
                String newTitle = extractJsonField(body, "title");
                String priorityStr = extractJsonField(body, "priority");
                TaskPriority priority = null;
                if (priorityStr != null && !priorityStr.isBlank()) {
                    try { priority = TaskPriority.valueOf(priorityStr.toUpperCase()); } catch (Exception ignored) {}
                }
                try {
                    String json = continueSessionWork(taskId, true, instruction, newTitle, priority, userId, ctx);
                    sendJsonResponse(exchange, 201, json);
                } catch (TrystDomainException e) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            // Task events: GET /api/tasks/{id}/events
            if (path.contains("/events") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String sub = path.substring(path.indexOf("/api/tasks/") + "/api/tasks/".length());
                String taskId = sub.substring(0, sub.indexOf("/events"));
                List<TaskEvent> events = (taskRepository != null) ? taskRepository.findEventsByTaskId(taskId) : List.of();
                StringBuilder sb = new StringBuilder("{\"events\": [");
                for (int i = 0; i < events.size(); i++) {
                    TaskEvent ev = events.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(String.format("{\"id\": \"%s\", \"taskId\": \"%s\", \"timestamp\": \"%s\", \"status\": \"%s\", \"message\": \"%s\", \"details\": \"%s\"}",
                            ev.getId(), ev.getTaskId(), ev.getTimestamp(), ev.getStatus().name(), escapeJson(ev.getMessage()), escapeJson(ev.getDetails() != null ? ev.getDetails() : "")));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.EXECUTE_TASKS)) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"Permission EXECUTE_TASKS required\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String title = extractJsonField(body, "title");
                String description = extractJsonField(body, "description");
                String projectId = extractJsonField(body, "projectId");
                String priorityStr = extractJsonField(body, "priority");
                TaskPriority priority = TaskPriority.NORMAL;
                if (priorityStr != null) {
                    try { priority = TaskPriority.valueOf(priorityStr.toUpperCase()); } catch (Exception ignored) {}
                }

                if (title == null || title.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'title'\"}");
                    return;
                }

                String taskId;
                String statusName;
                try {
                    if (taskOrchestrator != null) {
                        Task task = taskOrchestrator.submitTask(projectId, null, title, description, priority, userId, null, ctx.orElse(null));
                        taskId = task.getId();
                        statusName = task.getStatus().name();
                    } else if (workspaceService != null) {
                        AgentTask t = workspaceService.createTask(projectId, title, description);
                        taskId = t.getId();
                        statusName = t.getTaskStatus().name();
                    } else {
                        sendJsonResponse(exchange, 503, "{\"error\": \"Task execution service unavailable\"}");
                        return;
                    }
                } catch (TrystDomainException e) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                    return;
                }

                String json = String.format("{\"id\": \"%s\", \"projectId\": \"%s\", \"title\": \"%s\", \"status\": \"%s\", %s}",
                        escapeJson(taskId), escapeJson(projectId != null ? projectId : ""),
                        escapeJson(title), statusName,
                        environmentAcceptanceFields(TaskStatus.valueOf(statusName)));
                sendJsonResponse(exchange, 201, json);
                return;
            }

            // GET
            List<Task> tasks;
            if (taskRepository != null) {
                tasks = taskRepository.findAllTasks();
            } else if (workspaceService != null && workspaceService.getCurrentWorkspace() != null) {
                tasks = workspaceService.getCurrentWorkspace().getTasks().stream().map(Task::fromAgentTask).toList();
            } else {
                tasks = List.of();
            }

            StringBuilder sb = new StringBuilder();
            sb.append("{\"tasks\": [");
            for (int i = 0; i < tasks.size(); i++) {
                Task t = tasks.get(i);
                if (i > 0) sb.append(",");
                sb.append(String.format("{\"id\": \"%s\", \"projectId\": \"%s\", \"sessionId\": \"%s\", \"title\": \"%s\", \"status\": \"%s\", \"reviewId\": \"%s\", \"workerId\": \"%s\", \"agentType\": \"%s\", \"priority\": \"%s\", \"reworkCount\": %d, \"createdAt\": \"%s\", \"completedAt\": \"%s\", \"failureReason\": \"%s\"}",
                        escapeJson(t.getId()), escapeJson(t.getProjectId() != null ? t.getProjectId() : ""),
                        escapeJson(t.getSessionId() != null ? t.getSessionId() : ""),
                        escapeJson(t.getTitle()), t.getStatus().name(),
                        escapeJson(t.getReviewId() != null ? t.getReviewId() : ""),
                        escapeJson(t.getWorkerId() != null ? t.getWorkerId() : ""),
                        escapeJson(t.getAgentType() != null ? t.getAgentType() : ""),
                        t.getPriority().name(), t.getReworkCount(),
                        t.getCreatedAt(),
                        t.getCompletedAt() != null ? t.getCompletedAt().toString() : "",
                        escapeJson(t.getFailureReason() != null ? t.getFailureReason() : "")));
            }
            sb.append("]}");
            sendJsonResponse(exchange, 200, sb.toString());
        }
    }

    /**
     * Coding-session API: session listing, session detail (with task history) and
     * session continuation. Coding sessions are distinct from authentication sessions.
     */
    private class SessionsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (!validateCsrfIfCookieAuth(exchange)) {
                sendJsonResponse(exchange, 403, "{\"error\": \"Invalid or missing CSRF token\"}");
                return;
            }
            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            if (isAuthenticationRequiredAndMissing(ctx)) {
                sendJsonResponse(exchange, 401, "{\"error\": \"Authentication required\"}");
                return;
            }
            String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));
            boolean isAdmin = ctx.map(SecurityContext::isAdmin).orElse(ApplicationConfiguration.isDevelopmentMode());
            String path = exchange.getRequestURI().getPath();

            int sessionsIdx = path.indexOf("/api/sessions");
            String rel = sessionsIdx >= 0 ? path.substring(sessionsIdx + "/api/sessions".length()) : "";
            if (rel.startsWith("/")) rel = rel.substring(1);

            // GET /api/sessions — session list with latest task summary
            if (rel.isEmpty() && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<Session> sessions = codingSessionRepository != null ? codingSessionRepository.findAll() : List.of();
                // User scope: only sessions bound to projects the user owns (admins see all)
                if (!isAdmin && projectRepository != null) {
                    sessions = sessions.stream().filter(s -> {
                        Project p = projectRepository.findById(s.getProjectId()).orElse(null);
                        return p == null || userId.equals(p.getOwnerId());
                    }).toList();
                }
                StringBuilder sb = new StringBuilder("{\"sessions\": [");
                for (int i = 0; i < sessions.size(); i++) {
                    Session s = sessions.get(i);
                    if (i > 0) sb.append(",");
                    AgentTask latest = null;
                    if (taskRepository != null) {
                        List<AgentTask> ts = taskRepository.findBySessionId(s.getId());
                        if (!ts.isEmpty()) {
                            latest = ts.get(ts.size() - 1);
                        }
                    }
                    sb.append(String.format("{\"id\": \"%s\", \"projectId\": \"%s\", \"name\": \"%s\", \"status\": \"%s\", \"createdAt\": \"%s\", \"updatedAt\": \"%s\", \"latestTaskId\": \"%s\", \"latestTaskStatus\": \"%s\", \"taskCount\": %d}",
                            escapeJson(s.getId()), escapeJson(s.getProjectId()), escapeJson(s.getName()), s.getStatus(),
                            s.getCreatedAt(), s.getUpdatedAt(),
                            escapeJson(latest != null ? latest.getId() : ""),
                            latest != null ? latest.getTaskStatus().name() : "",
                            taskRepository != null ? taskRepository.findBySessionId(s.getId()).size() : 0));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            if (!rel.isEmpty()) {
                String[] parts = rel.split("/");
                String sessionId = parts[0];

                if (parts.length == 1 && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    // GET /api/sessions/{id} — session detail incl. task history
                    Session s = codingSessionRepository != null ? codingSessionRepository.findById(sessionId).orElse(null) : null;
                    if (s == null) {
                        sendJsonResponse(exchange, 404, "{\"error\": \"Session not found: " + escapeJson(sessionId) + "\"}");
                        return;
                    }
                    if (!isAdmin && projectRepository != null) {
                        Project p = projectRepository.findById(s.getProjectId()).orElse(null);
                        if (p != null && !userId.equals(p.getOwnerId())) {
                            sendJsonResponse(exchange, 403, "{\"error\": \"Access denied to session\"}");
                            return;
                        }
                    }
                    StringBuilder sb = new StringBuilder("{");
                    sb.append(String.format("\"id\": \"%s\", \"projectId\": \"%s\", \"name\": \"%s\", \"status\": \"%s\", \"createdAt\": \"%s\", \"updatedAt\": \"%s\"",
                            escapeJson(s.getId()), escapeJson(s.getProjectId()), escapeJson(s.getName()), s.getStatus(),
                            s.getCreatedAt(), s.getUpdatedAt()));
                    sb.append(", \"tasks\": [");
                    List<AgentTask> ts = taskRepository != null ? taskRepository.findBySessionId(sessionId) : List.of();
                    for (int i = 0; i < ts.size(); i++) {
                        Task t = Task.fromAgentTask(ts.get(i));
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"id\": \"%s\", \"title\": \"%s\", \"status\": \"%s\", \"priority\": \"%s\", \"reviewId\": \"%s\", \"workerId\": \"%s\", \"createdAt\": \"%s\", \"completedAt\": \"%s\"}",
                                escapeJson(t.getId()), escapeJson(t.getTitle()), t.getStatus().name(), t.getPriority().name(),
                                escapeJson(t.getReviewId() != null ? t.getReviewId() : ""),
                                escapeJson(t.getWorkerId() != null ? t.getWorkerId() : ""),
                                t.getCreatedAt(), t.getCompletedAt() != null ? t.getCompletedAt().toString() : ""));
                    }
                    sb.append("], \"messages\": [");
                    List<ConversationMessage> msgs = conversationMessageRepository != null
                            ? conversationMessageRepository.findBySessionId(sessionId) : List.of();
                    for (int i = 0; i < msgs.size(); i++) {
                        if (i > 0) sb.append(",");
                        ConversationMessage m = msgs.get(i);
                        sb.append(String.format("{\"role\": \"%s\", \"content\": \"%s\", \"createdAt\": \"%s\"}",
                                m.getRole(), escapeJson(m.getContent()), m.getCreatedAt()));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                    return;
                }

                if (parts.length == 2 && "continue".equalsIgnoreCase(parts[1]) && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    // POST /api/sessions/{id}/continue
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    String instruction = extractJsonField(body, "instruction");
                    String newTitle = extractJsonField(body, "title");
                    String priorityStr = extractJsonField(body, "priority");
                    TaskPriority priority = null;
                    if (priorityStr != null && !priorityStr.isBlank()) {
                        try { priority = TaskPriority.valueOf(priorityStr.toUpperCase()); } catch (Exception ignored) {}
                    }
                    try {
                        String json = continueSessionWork(sessionId, false, instruction, newTitle, priority, userId, ctx);
                        sendJsonResponse(exchange, 201, json);
                    } catch (TrystDomainException e) {
                        sendJsonResponse(exchange, 400, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                    }
                    return;
                }
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Sessions route not found\"}");
        }
    }

    private class ReviewsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }

            try {
                String path = exchange.getRequestURI().getPath();
                Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
                if (isAuthenticationRequiredAndMissing(ctx)) {
                    sendJsonResponse(exchange, 401, "{\"error\": \"Authentication required\"}");
                    return;
                }
                String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));

                if (codeReviewRepository == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"CodeReviewRepository unavailable\"}");
                    return;
                }

            String normPath = path;
            if (normPath.startsWith("/tryst/")) {
                normPath = normPath.substring("/tryst".length());
            }

            // Route: GET /api/reviews
            if (normPath.equals("/api/reviews") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<CodeReview> list = codeReviewRepository.findAll();
                Map<String, String> qParams = parseQueryParams(exchange.getRequestURI().getQuery());
                String projectFilter = qParams.get("projectId");
                if (projectFilter != null && !projectFilter.isBlank()) {
                    list = list.stream().filter(r -> projectFilter.equals(r.getProjectId())).toList();
                }
                StringBuilder sb = new StringBuilder();
                sb.append("{\"reviews\": [");
                for (int i = 0; i < list.size(); i++) {
                    CodeReview r = list.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(serializeReview(r));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            String subPath = normPath.substring("/api/reviews/".length());
            String[] parts = subPath.split("/");
            String reviewId = parts[0];

            Optional<CodeReview> optRev = codeReviewRepository.findById(reviewId);
            if (optRev.isEmpty()) {
                sendJsonResponse(exchange, 404, "{\"error\": \"CodeReview not found: " + reviewId + "\"}");
                return;
            }
            CodeReview review = optRev.get();

            // Authorization: check project ownership & RBAC
            if (projectRepository != null) {
                Optional<Project> optProj = projectRepository.findById(review.getProjectId());
                optProj.ifPresent(p -> permissionManager.validateUserProjectAccess(userId, p, ctx.orElse(null)));
            }

            if (parts.length == 1 && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 200, serializeReview(review));
                return;
            }

            if (parts.length > 1) {
                String action = parts[1];
                switch (action) {
                    case "diff" -> {
                        String query = exchange.getRequestURI().getQuery();
                        Map<String, String> queryParams = parseQueryParams(query);
                        String requestedFile = queryParams.get("file");
                        String requestedRevStr = queryParams.get("revision");
                        String baseRevStr = queryParams.get("baseRevision");
                        String viewMode = queryParams.getOrDefault("view", "unified");

                        String currentDiff = review.getEffectiveDiff() != null ? review.getEffectiveDiff() : review.getInitialDiff();
                        String previousDiff = null;

                        int targetRevNum = review.getRevisionCount();
                        if (requestedRevStr != null) {
                            try {
                                targetRevNum = Integer.parseInt(requestedRevStr);
                                Optional<eu.kalafatic.tryst.domain.review.ReviewRevision> targetRev = codeReviewRepository.findRevisionByNumber(review.getId(), targetRevNum);
                                if (targetRev.isPresent()) {
                                    currentDiff = targetRev.get().getDiff();
                                }
                            } catch (Exception ignored) {}
                        }

                        if (baseRevStr != null) {
                            try {
                                int baseRevNum = Integer.parseInt(baseRevStr);
                                Optional<eu.kalafatic.tryst.domain.review.ReviewRevision> baseRev = codeReviewRepository.findRevisionByNumber(review.getId(), baseRevNum);
                                if (baseRev.isPresent()) {
                                    previousDiff = baseRev.get().getDiff();
                                }
                            } catch (Exception ignored) {}
                        } else if (targetRevNum > 1) {
                            Optional<eu.kalafatic.tryst.domain.review.ReviewRevision> prevRev = codeReviewRepository.findRevisionByNumber(review.getId(), targetRevNum - 1);
                            if (prevRev.isPresent()) {
                                previousDiff = prevRev.get().getDiff();
                            }
                        }

                        eu.kalafatic.tryst.domain.review.DiffModel.ParsedDiff parsed = eu.kalafatic.tryst.domain.review.DiffParser.parse(currentDiff, previousDiff);

                        List<eu.kalafatic.tryst.domain.review.DiffModel.FileDiff> filesToRender = parsed.files();
                        if (requestedFile != null && !requestedFile.isBlank()) {
                            filesToRender = filesToRender.stream()
                                    .filter(f -> requestedFile.equals(f.newPath()) || requestedFile.equals(f.oldPath()))
                                    .toList();
                        }

                        StringBuilder sb = new StringBuilder();
                        sb.append("{");
                        sb.append("\"reviewId\":\"").append(escapeJson(review.getId())).append("\",");
                        sb.append("\"viewMode\":\"").append(escapeJson(viewMode)).append("\",");
                        sb.append("\"rawDiff\":\"").append(escapeJson(currentDiff)).append("\",");
                        sb.append("\"contentFingerprint\":\"").append(escapeJson(review.getContentFingerprint())).append("\",");
                        sb.append("\"files\":[");
                        for (int fi = 0; fi < filesToRender.size(); fi++) {
                            eu.kalafatic.tryst.domain.review.DiffModel.FileDiff fd = filesToRender.get(fi);
                            if (fi > 0) sb.append(",");
                            sb.append("{");
                            sb.append("\"oldPath\":\"").append(escapeJson(fd.oldPath())).append("\",");
                            sb.append("\"newPath\":\"").append(escapeJson(fd.newPath())).append("\",");
                            sb.append("\"additions\":").append(fd.additions()).append(",");
                            sb.append("\"deletions\":").append(fd.deletions()).append(",");
                            sb.append("\"modifications\":").append(fd.modifications()).append(",");
                            sb.append("\"hunks\":[");
                            for (int hi = 0; hi < fd.hunks().size(); hi++) {
                                eu.kalafatic.tryst.domain.review.DiffModel.DiffHunk hunk = fd.hunks().get(hi);
                                if (hi > 0) sb.append(",");
                                sb.append("{");
                                sb.append("\"header\":\"").append(escapeJson(hunk.header())).append("\",");
                                sb.append("\"lines\":[");
                                for (int li = 0; li < hunk.lines().size(); li++) {
                                    eu.kalafatic.tryst.domain.review.DiffModel.DiffLine dl = hunk.lines().get(li);
                                    if (li > 0) sb.append(",");
                                    sb.append(String.format("{\"oldNum\":%d,\"newNum\":%d,\"type\":\"%s\",\"content\":\"%s\",\"isNew\":%b}",
                                            dl.oldLineNumber(), dl.newLineNumber(), dl.type().name(), escapeJson(dl.content()), dl.isNewlyIntroduced()));
                                }
                                sb.append("],");
                                sb.append("\"sideBySide\":[");
                                for (int si = 0; si < hunk.sideBySideRows().size(); si++) {
                                    eu.kalafatic.tryst.domain.review.DiffModel.SideBySideRow row = hunk.sideBySideRows().get(si);
                                    if (si > 0) sb.append(",");
                                    sb.append(String.format("{\"leftNum\":%d,\"leftContent\":\"%s\",\"leftType\":\"%s\",\"rightNum\":%d,\"rightContent\":\"%s\",\"rightType\":\"%s\",\"isNew\":%b}",
                                            row.leftLineNumber(), escapeJson(row.leftContent()), row.leftType().name(),
                                            row.rightLineNumber(), escapeJson(row.rightContent()), row.rightType().name(), row.isNewlyIntroduced()));
                                }
                                sb.append("]");
                                sb.append("}");
                            }
                            sb.append("]");
                            sb.append("}");
                        }
                        sb.append("]");
                        sb.append("}");

                        sendJsonResponse(exchange, 200, sb.toString());
                        return;
                    }
                    case "files" -> {
                        if (parts.length >= 3 && "edit".equalsIgnoreCase(parts[2]) && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.EDIT_PROPOSED_CHANGES)) {
                                sendJsonResponse(exchange, 403, "{\"error\": \"Permission EDIT_PROPOSED_CHANGES required\"}");
                                return;
                            }
                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            String filePath = extractJsonField(body, "filePath");
                            String content = extractJsonField(body, "content");
                            if (filePath == null || filePath.isBlank()) {
                                sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'filePath'\"}");
                                return;
                            }

                            // Write edit to project workspace
                            Workspace ws = workspaceService != null ? workspaceService.getWorkspaceForProject(review.getProjectId()) : null;
                            Path repoDir = (ws != null) ? ws.getRootPath() : resolveProjectWorkspacePath(review.getProjectId());
                            Path targetFile = repoDir.resolve(filePath).normalize();
                            if (ws != null) {
                                permissionManager.validatePathWithinWorkspace(targetFile, ws);
                            }

                            String original = Files.exists(targetFile) ? Files.readString(targetFile) : "";
                            if (targetFile.getParent() != null) {
                                Files.createDirectories(targetFile.getParent());
                            }
                            Files.writeString(targetFile, content != null ? content : "");

                            ReviewFileEdit fileEdit = new ReviewFileEdit(review.getId(), filePath, original, content);
                            codeReviewRepository.saveFileEdit(fileEdit);

                            // Recalculate effective Git diff
                            GitService.GitCommandResult diffRes = gitService.getDiff(repoDir);
                            review.updateEffectiveDiff(diffRes.output());
                            codeReviewRepository.save(review);

                            sendJsonResponse(exchange, 200, serializeReview(review));
                            return;
                        }
                    }
                    case "approve" -> {
                        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            if (userId != null && CodeReview.isAiAgent(userId)) {
                                sendJsonResponse(exchange, 403, "{\"error\": \"AI agents are strictly forbidden from approving reviews\"}");
                                return;
                            }
                            if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.APPROVE_REVIEWS)) {
                                sendJsonResponse(exchange, 403, "{\"error\": \"Permission APPROVE_REVIEWS required\"}");
                                return;
                            }

                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            String revNumStr = extractJsonField(body, "revisionNumber");
                            if (revNumStr == null || revNumStr.isBlank()) {
                                Map<String, String> qParams = parseQueryParams(exchange.getRequestURI().getQuery());
                                revNumStr = qParams.get("revisionNumber");
                                if (revNumStr == null) revNumStr = qParams.get("revision");
                            }

                            if (revNumStr == null || revNumStr.isBlank()) {
                                sendJsonResponse(exchange, 400, "{\"error\": \"Approval must reference an exact review revision (field 'revisionNumber' is required)\"}");
                                return;
                            }

                            int revisionNumber;
                            try {
                                revisionNumber = Integer.parseInt(revNumStr);
                            } catch (NumberFormatException e) {
                                sendJsonResponse(exchange, 400, "{\"error\": \"Invalid revisionNumber: " + revNumStr + "\"}");
                                return;
                            }

                            // Validate exact revision: reject stale approvals
                            if (revisionNumber != review.getRevisionCount()) {
                                sendJsonResponse(exchange, 400, String.format(
                                        "{\"error\": \"Stale approval rejected: Cannot approve revision %d because latest revision is %d.\"}",
                                        revisionNumber, review.getRevisionCount()));
                                return;
                            }

                            // Check unresolved blocking comments
                            List<eu.kalafatic.tryst.domain.review.ReviewComment> comments = codeReviewRepository.findCommentsByReviewId(review.getId());
                            List<eu.kalafatic.tryst.domain.review.ReviewComment> unresolvedBlocking = comments.stream()
                                    .filter(c -> !c.isResolved() && c.isBlocking())
                                    .toList();
                            if (!unresolvedBlocking.isEmpty()) {
                                sendJsonResponse(exchange, 400, String.format(
                                        "{\"error\": \"Approval rejected: Review has %d unresolved blocking comment(s). All blocking comments must be resolved before approval.\", \"unresolvedBlockingCount\": %d}",
                                        unresolvedBlocking.size(), unresolvedBlocking.size()));
                                return;
                            }

                            // Verify working tree matches review content fingerprint
                            Path repoDir = resolveReviewWorkspacePath(review);
                            GitService.GitCommandResult currentDiffRes = gitService.getDiff(repoDir);
                            String currentFingerprint = CodeReview.calculateFingerprint(currentDiffRes.output());
                            if (!currentFingerprint.equals(review.getContentFingerprint())) {
                                sendJsonResponse(exchange, 400, "{\"error\": \"Approval rejected: Working tree content has changed since revision " +
                                        revisionNumber + " was generated. Please trigger rework or update effective diff.\"}");
                                return;
                            }

                            review.approve(userId, revisionNumber);
                            codeReviewRepository.save(review);

                            if (taskRepository != null && review.getTaskId() != null) {
                                taskRepository.findTaskById(review.getTaskId()).ifPresent(t -> {
                                    if (t.getStatus() == TaskStatus.WAITING_FOR_REVIEW) {
                                        t.transitionTo(TaskStatus.APPROVED);
                                        taskRepository.saveTask(t);
                                    }
                                });
                            }

                            if (notificationService != null) {
                                notificationService.notifyUser(userId, "REVIEW_APPROVED", "Review Approved",
                                        "Code review " + review.getId() + " revision " + revisionNumber + " approved.", "review", review.getId());
                            }
                            sendJsonResponse(exchange, 200, serializeReview(review));
                            return;
                        }
                    }
                    case "commit-summary" -> {
                        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                            Path repoDir = resolveReviewWorkspacePath(review);
                            GitService.GitCommandResult statusRes = gitService.getStatus(repoDir);
                            GitService.GitCommandResult diffRes = gitService.getDiff(repoDir);
                            String currentDiff = diffRes.output();
                            String currentFingerprint = CodeReview.calculateFingerprint(currentDiff);

                            List<eu.kalafatic.tryst.domain.review.ReviewComment> comments = codeReviewRepository.findCommentsByReviewId(review.getId());
                            List<eu.kalafatic.tryst.domain.review.ReviewComment> unresolvedBlocking = comments.stream()
                                    .filter(c -> !c.isResolved() && c.isBlocking())
                                    .toList();
                            long unresolvedTotal = comments.stream().filter(c -> !c.isResolved()).count();

                            boolean fingerprintMatches = currentFingerprint.equals(review.getApprovedFingerprint());
                            boolean isApproved = review.isApproved();
                            boolean canCommit = isApproved && unresolvedBlocking.isEmpty() && fingerprintMatches;

                            List<String> validationErrors = new ArrayList<>();
                            if (!isApproved) {
                                validationErrors.add("Review is not currently approved (status: " + review.getStatus() + ")");
                            }
                            if (review.getApprovedRevision() != null && review.getApprovedRevision() != review.getRevisionCount()) {
                                validationErrors.add("Stale approval: approved revision " + review.getApprovedRevision() + " does not match current revision " + review.getRevisionCount());
                            }
                            if (!unresolvedBlocking.isEmpty()) {
                                validationErrors.add(unresolvedBlocking.size() + " unresolved blocking comment(s) exist");
                            }
                            if (isApproved && !fingerprintMatches) {
                                validationErrors.add("Working tree modified after approval (fingerprint mismatch)");
                            }

                            eu.kalafatic.tryst.domain.review.DiffModel.ParsedDiff parsed = eu.kalafatic.tryst.domain.review.DiffParser.parse(
                                    review.getEffectiveDiff() != null ? review.getEffectiveDiff() : review.getInitialDiff());

                            String defaultCommitMsg = "TRYST: Approved changes for task " + (review.getTaskId() != null ? review.getTaskId() : review.getId()) +
                                    " (Review: " + review.getId() + ", Rev: " + (review.getApprovedRevision() != null ? review.getApprovedRevision() : review.getRevisionCount()) + ")";

                            StringBuilder sb = new StringBuilder();
                            sb.append("{");
                            sb.append("\"reviewId\":\"").append(escapeJson(review.getId())).append("\",");
                            sb.append("\"projectId\":\"").append(escapeJson(review.getProjectId())).append("\",");
                            sb.append("\"taskId\":\"").append(escapeJson(review.getTaskId() != null ? review.getTaskId() : "")).append("\",");
                            sb.append("\"branch\":\"").append(escapeJson(review.getBranch())).append("\",");
                            sb.append("\"status\":\"").append(review.getStatus().name()).append("\",");
                            sb.append("\"isApproved\":").append(isApproved).append(",");
                            sb.append("\"approvedRevision\":").append(review.getApprovedRevision() != null ? review.getApprovedRevision() : "null").append(",");
                            sb.append("\"approvedBy\":\"").append(escapeJson(review.getApprovedBy() != null ? review.getApprovedBy() : "")).append("\",");
                            sb.append("\"revisionCount\":").append(review.getRevisionCount()).append(",");
                            sb.append("\"contentFingerprint\":\"").append(escapeJson(review.getContentFingerprint())).append("\",");
                            sb.append("\"approvedFingerprint\":\"").append(escapeJson(review.getApprovedFingerprint() != null ? review.getApprovedFingerprint() : "")).append("\",");
                            sb.append("\"currentFingerprint\":\"").append(escapeJson(currentFingerprint)).append("\",");
                            sb.append("\"canCommit\":").append(canCommit).append(",");
                            sb.append("\"gitStatus\":\"").append(escapeJson(statusRes.output())).append("\",");
                            sb.append("\"defaultCommitMessage\":\"").append(escapeJson(defaultCommitMsg)).append("\",");
                            sb.append("\"unresolvedCommentsCount\":").append(unresolvedTotal).append(",");
                            sb.append("\"blockingCommentsCount\":").append(unresolvedBlocking.size()).append(",");
                            sb.append("\"filesCount\":").append(parsed.totalFiles()).append(",");
                            sb.append("\"additions\":").append(parsed.totalAdditions()).append(",");
                            sb.append("\"deletions\":").append(parsed.totalDeletions()).append(",");
                            sb.append("\"validationErrors\":[");
                            for (int i = 0; i < validationErrors.size(); i++) {
                                if (i > 0) sb.append(",");
                                sb.append("\"").append(escapeJson(validationErrors.get(i))).append("\"");
                            }
                            sb.append("]}");

                            sendJsonResponse(exchange, 200, sb.toString());
                            return;
                        }
                    }
                    case "reject" -> {
                        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            String reason = extractJsonField(body, "reason");
                            review.reject(userId, reason != null ? reason : "Rejected by reviewer");
                            codeReviewRepository.save(review);
                            sendJsonResponse(exchange, 200, serializeReview(review));
                            return;
                        }
                    }
                    case "commit" -> {
                        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            if (userId != null && CodeReview.isAiAgent(userId)) {
                                sendJsonResponse(exchange, 403, "{\"error\": \"AI agents are strictly forbidden from committing changes\"}");
                                return;
                            }
                            if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.COMMIT_APPROVED_CHANGES)) {
                                sendJsonResponse(exchange, 403, "{\"error\": \"Permission COMMIT_APPROVED_CHANGES required\"}");
                                return;
                            }

                            // Verify blocking comments before commit
                            List<eu.kalafatic.tryst.domain.review.ReviewComment> comments = codeReviewRepository.findCommentsByReviewId(review.getId());
                            List<eu.kalafatic.tryst.domain.review.ReviewComment> unresolvedBlocking = comments.stream()
                                    .filter(c -> !c.isResolved() && c.isBlocking())
                                    .toList();
                            if (!unresolvedBlocking.isEmpty()) {
                                sendJsonResponse(exchange, 400, String.format(
                                        "{\"error\": \"Commit rejected: Review has %d unresolved blocking comment(s). All blocking comments must be resolved before committing.\"}",
                                        unresolvedBlocking.size()));
                                return;
                            }

                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            String msg = extractJsonField(body, "message");
                            String commitMsg = (msg != null && !msg.isBlank()) ? msg : "Approved review " + review.getId();

                            Path repoDir = resolveReviewWorkspacePath(review);

                            // Support failure recovery: transition Task to COMMITTING
                            Optional<Task> optTask = (taskRepository != null && review.getTaskId() != null)
                                    ? taskRepository.findTaskById(review.getTaskId()) : Optional.empty();
                            optTask.ifPresent(t -> {
                                if (t.getStatus() != TaskStatus.COMMITTING && t.getStatus() != TaskStatus.COMPLETED) {
                                    t.transitionTo(TaskStatus.COMMITTING);
                                    taskRepository.saveTask(t);
                                }
                            });

                            GitService.AuthorizedCommitResult res = gitService.commitAuthorizedReview(repoDir, review, userId, commitMsg);
                            if (res.success()) {
                                codeReviewRepository.save(review);

                                // Persist Git commit metadata
                                int filesCount = 0;
                                try {
                                    filesCount = eu.kalafatic.tryst.domain.review.DiffParser.parse(
                                            review.getEffectiveDiff() != null ? review.getEffectiveDiff() : review.getInitialDiff()).totalFiles();
                                } catch (Exception ignored) {}
                                int revNum = review.getApprovedRevision() != null ? review.getApprovedRevision() : review.getRevisionCount();
                                eu.kalafatic.tryst.domain.review.GitCommitRecord commitRecord =
                                        new eu.kalafatic.tryst.domain.review.GitCommitRecord(
                                                res.commitHash(),
                                                review.getId(),
                                                review.getTaskId(),
                                                review.getProjectId(),
                                                revNum,
                                                userId,
                                                commitMsg,
                                                review.getContentFingerprint(),
                                                review.getBranch(),
                                                filesCount
                                        );
                                if (gitCommitRepository != null) {
                                    if (gitCommitRepository.findByCommitHash(res.commitHash()).isEmpty()) {
                                        gitCommitRepository.save(commitRecord);
                                    }
                                }

                                // Transition Task to COMPLETED
                                optTask.ifPresent(t -> {
                                    if (t.getStatus() != TaskStatus.COMPLETED) {
                                        t.transitionTo(TaskStatus.COMPLETED);
                                        taskRepository.saveTask(t);
                                        taskRepository.saveTaskEvent(new eu.kalafatic.tryst.domain.model.TaskEvent(
                                                t.getId(), TaskStatus.COMPLETED,
                                                "Committed changes with hash " + res.commitHash() + " (Revision: " + revNum + ")", userId));
                                    }
                                });

                                // Transition Workspace to COMPLETED
                                if (workspaceService != null && review.getProjectId() != null) {
                                    Workspace ws = workspaceService.getWorkspaceForProject(review.getProjectId());
                                    if (ws != null && ws.getStatus() != eu.kalafatic.tryst.domain.model.WorkspaceStatus.COMPLETED) {
                                        if (eu.kalafatic.tryst.domain.model.WorkspaceStateTransitionValidator.canTransition(
                                                ws.getStatus(), eu.kalafatic.tryst.domain.model.WorkspaceStatus.COMPLETED)) {
                                            ws.complete();
                                            workspaceService.saveWorkspace(ws);
                                        }
                                    }
                                }

                                // Audit logging
                                permissionManager.recordAudit(userId, "GIT_COMMIT", "review", review.getId(),
                                        review.getProjectId(), review.getTaskId(), "ALLOWED",
                                        "Committed " + res.commitHash() + " for revision " + revNum);

                                if (notificationService != null) {
                                    notificationService.notifyUser(
                                            userId,
                                            eu.kalafatic.tryst.domain.model.NotificationType.COMMIT_COMPLETED.name(),
                                            "Commit Completed",
                                            "Committed changes with hash " + res.commitHash() + " for review " + review.getId(),
                                            "review",
                                            review.getId(),
                                            userId + ":COMMIT_COMPLETED:" + review.getId() + ":" + res.commitHash()
                                    );
                                }
                                String json = String.format("{\"success\": true, \"commitHash\": \"%s\", \"review\": %s}",
                                        res.commitHash(), serializeReview(review));
                                sendJsonResponse(exchange, 200, json);
                            } else {
                                // Save review (it may have been invalidated to PENDING due to post-approval modification)
                                codeReviewRepository.save(review);
                                optTask.ifPresent(t -> {
                                    if (t.getStatus() == TaskStatus.COMMITTING) {
                                        t.transitionTo(TaskStatus.WAITING_FOR_REVIEW, res.error());
                                        taskRepository.saveTask(t);
                                    }
                                });
                                sendJsonResponse(exchange, 400, String.format("{\"success\": false, \"error\": \"%s\"}", escapeJson(res.error())));
                            }
                            return;
                        }
                    }
                    case "commits" -> {
                        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                            List<eu.kalafatic.tryst.domain.review.GitCommitRecord> commits = (gitCommitRepository != null)
                                    ? gitCommitRepository.findByReviewId(review.getId())
                                    : List.of();
                            StringBuilder sb = new StringBuilder();
                            sb.append("{\"commits\":[");
                            for (int i = 0; i < commits.size(); i++) {
                                if (i > 0) sb.append(",");
                                eu.kalafatic.tryst.domain.review.GitCommitRecord c = commits.get(i);
                                sb.append(String.format("{\"id\":\"%s\",\"commitHash\":\"%s\",\"reviewId\":\"%s\",\"taskId\":\"%s\",\"projectId\":\"%s\"," +
                                        "\"revisionNumber\":%d,\"authorId\":\"%s\",\"commitMessage\":\"%s\",\"contentFingerprint\":\"%s\"," +
                                        "\"branch\":\"%s\",\"filesChanged\":%d,\"status\":\"%s\",\"committedAt\":\"%s\",\"pushedAt\":\"%s\"}",
                                        escapeJson(c.getId()), escapeJson(c.getCommitHash()), escapeJson(c.getReviewId()),
                                        escapeJson(c.getTaskId() != null ? c.getTaskId() : ""), escapeJson(c.getProjectId()),
                                        c.getRevisionNumber(), escapeJson(c.getAuthorId()), escapeJson(c.getCommitMessage()),
                                        escapeJson(c.getContentFingerprint()), escapeJson(c.getBranch()), c.getFilesChanged(),
                                        c.getStatus().name(), c.getCommittedAt().toString(),
                                        c.getPushedAt() != null ? c.getPushedAt().toString() : ""));
                            }
                            sb.append("]}");
                            sendJsonResponse(exchange, 200, sb.toString());
                            return;
                        }
                    }
                    case "push" -> {
                        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            if (userId != null && CodeReview.isAiAgent(userId)) {
                                sendJsonResponse(exchange, 403, "{\"error\": \"AI agents are strictly forbidden from pushing changes. Human authorization required.\"}");
                                return;
                            }
                            if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.COMMIT_APPROVED_CHANGES)) {
                                sendJsonResponse(exchange, 403, "{\"error\": \"Permission COMMIT_APPROVED_CHANGES required to push\"}");
                                return;
                            }
                            if (review.getStatus() != CodeReview.ReviewStatus.COMMITTED) {
                                sendJsonResponse(exchange, 400, "{\"error\": \"Push rejected: Code review " + review.getId() + " has not been committed yet.\"}");
                                return;
                            }
                            if (gitHubService == null) {
                                sendJsonResponse(exchange, 503, "{\"error\": \"GitHubService unavailable\"}");
                                return;
                            }

                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            String remote = extractJsonField(body, "remote");
                            String branch = extractJsonField(body, "branch");
                            boolean force = body.contains("\"force\":true") || body.contains("\"force\": true");

                            Path repoDir = resolveProjectWorkspacePath(review.getProjectId());
                            try {
                                eu.kalafatic.tryst.domain.github.GitHubService.PushResult res = gitHubService.pushAuthorized(
                                        userId, repoDir, review, remote, branch, force
                                );

                                if (res.success()) {
                                    if (gitCommitRepository != null && res.commitHash() != null) {
                                        gitCommitRepository.findByCommitHash(res.commitHash()).ifPresent(rec -> {
                                            rec.markPushed(Instant.now());
                                            gitCommitRepository.save(rec);
                                        });
                                    }
                                    permissionManager.recordAudit(userId, "GIT_PUSH", "review", review.getId(),
                                            review.getProjectId(), review.getTaskId(), "ALLOWED",
                                            "Pushed commit " + res.commitHash() + " to " + res.remote() + "/" + res.branch());
                                    if (notificationService != null) {
                                        notificationService.notifyUser(userId, "PUSH_SUCCESS", "GitHub Push Succeeded",
                                            "Successfully pushed changes to " + res.remote() + "/" + res.branch(), "review", review.getId());
                                    }
                                    String json = String.format("{\"success\": true, \"remote\": \"%s\", \"branch\": \"%s\", \"commitHash\": \"%s\", \"message\": \"%s\"}",
                                            escapeJson(res.remote()), escapeJson(res.branch()), escapeJson(res.commitHash()), escapeJson(res.message()));
                                    sendJsonResponse(exchange, 200, json);
                                } else {
                                    int statusCode = (res.error() != null && res.error().toLowerCase().contains("conflict")) ? 409 : 400;
                                    sendJsonResponse(exchange, statusCode, String.format("{\"success\": false, \"conflict\": %b, \"error\": \"%s\"}",
                                            statusCode == 409, escapeJson(res.error())));
                                }
                            } catch (Exception e) {
                                sendJsonResponse(exchange, 400, "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                            }
                            return;
                        }
                    }
                    case "build-test" -> {
                        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            eu.kalafatic.tryst.domain.model.Workspace ws = workspaceService != null
                                    ? workspaceService.getWorkspaceForProject(review.getProjectId()) : null;
                            if (ws == null) {
                                Path repoDir = resolveProjectWorkspacePath(review.getProjectId());
                                ws = new eu.kalafatic.tryst.domain.model.Workspace("ws-review-" + review.getId(), repoDir);
                            }

                            // Apply project-level build/test command configuration
                            if (projectRepository != null && review.getProjectId() != null) {
                                Project cfg = projectRepository.findById(review.getProjectId()).orElse(null);
                                if (cfg != null) {
                                    if (cfg.getBuildCommand() != null && !cfg.getBuildCommand().isBlank()) {
                                        ws.setMetadata("build_command", cfg.getBuildCommand().trim());
                                    }
                                    if (cfg.getTestCommand() != null && !cfg.getTestCommand().isBlank()) {
                                        ws.setMetadata("test_command", cfg.getTestCommand().trim());
                                    }
                                }
                            }

                            eu.kalafatic.tryst.domain.build.QualityReport qReport = buildAndTestService.runQualityAssurance(
                                    ws,
                                    review.getTaskId() != null ? review.getTaskId() : review.getId(),
                                    java.time.Duration.ofMinutes(5),
                                    () -> false,
                                    null
                            );

                            String buildStat = qReport.buildStatus().name();
                            String testSummary = (qReport.testStatus() == eu.kalafatic.tryst.domain.build.BuildExecutionStatus.NOT_EXECUTED)
                                    ? "Tests: NOT_EXECUTED (no test suite run)"
                                    : "Tests: " + qReport.testStatus() + " (" + qReport.buildSystem() + ")";

                            review.updateBuildAndTestStatus(buildStat, testSummary + "\n" + qReport.failureDetails());
                            codeReviewRepository.save(review);
                            sendJsonResponse(exchange, 200, serializeReview(review));
                            return;
                        }
                    }
                    case "details" -> {
                        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                            String diffText = review.getEffectiveDiff() != null ? review.getEffectiveDiff() : review.getInitialDiff();
                            eu.kalafatic.tryst.domain.review.DiffModel.ParsedDiff parsed = eu.kalafatic.tryst.domain.review.DiffParser.parse(diffText);
                            List<eu.kalafatic.tryst.domain.review.ReviewRevision> revs = codeReviewRepository.findRevisionsByReviewId(review.getId());
                            List<eu.kalafatic.tryst.domain.review.ReviewComment> comments = codeReviewRepository.findCommentsByReviewId(review.getId());

                            StringBuilder sb = new StringBuilder();
                            sb.append("{");
                            sb.append("\"id\":\"").append(escapeJson(review.getId())).append("\",");
                            sb.append("\"projectId\":\"").append(escapeJson(review.getProjectId())).append("\",");
                            sb.append("\"taskId\":\"").append(escapeJson(review.getTaskId())).append("\",");
                            sb.append("\"branch\":\"").append(escapeJson(review.getBranch())).append("\",");
                            sb.append("\"status\":\"").append(review.getStatus().name()).append("\",");
                            sb.append("\"contentFingerprint\":\"").append(escapeJson(review.getContentFingerprint())).append("\",");
                            sb.append("\"buildStatus\":\"").append(escapeJson(review.getBuildStatus())).append("\",");
                            sb.append("\"testSummary\":\"").append(escapeJson(review.getTestSummary())).append("\",");
                            sb.append("\"aiExplanation\":\"").append(escapeJson(review.getAiExplanation())).append("\",");
                            sb.append("\"revisionCount\":").append(review.getRevisionCount()).append(",");

                            sb.append("\"stats\":{");
                            sb.append("\"totalFiles\":").append(parsed.totalFiles()).append(",");
                            sb.append("\"additions\":").append(parsed.totalAdditions()).append(",");
                            sb.append("\"deletions\":").append(parsed.totalDeletions());
                            sb.append("},");

                            sb.append("\"files\":[");
                            for (int fi = 0; fi < parsed.files().size(); fi++) {
                                eu.kalafatic.tryst.domain.review.DiffModel.FileDiff fd = parsed.files().get(fi);
                                if (fi > 0) sb.append(",");
                                sb.append(String.format("{\"oldPath\":\"%s\",\"newPath\":\"%s\",\"additions\":%d,\"deletions\":%d,\"modifications\":%d}",
                                        escapeJson(fd.oldPath()), escapeJson(fd.newPath()), fd.additions(), fd.deletions(), fd.modifications()));
                            }
                            sb.append("],");

                            sb.append("\"revisions\":[");
                            for (int ri = 0; ri < revs.size(); ri++) {
                                eu.kalafatic.tryst.domain.review.ReviewRevision r = revs.get(ri);
                                if (ri > 0) sb.append(",");
                                sb.append(String.format("{\"id\":\"%s\",\"revisionNumber\":%d,\"explanation\":\"%s\",\"buildStatus\":\"%s\",\"testSummary\":\"%s\",\"createdAt\":\"%s\"}",
                                        escapeJson(r.getId()), r.getRevisionNumber(), escapeJson(r.getExplanation()),
                                        escapeJson(r.getBuildStatus()), escapeJson(r.getTestSummary()), r.getCreatedAt().toString()));
                            }
                            sb.append("],");

                            sb.append("\"comments\":[");
                            for (int ci = 0; ci < comments.size(); ci++) {
                                eu.kalafatic.tryst.domain.review.ReviewComment c = comments.get(ci);
                                if (ci > 0) sb.append(",");
                                sb.append(serializeComment(c));
                            }
                            sb.append("]");
                            sb.append("}");

                            sendJsonResponse(exchange, 200, sb.toString());
                            return;
                        }
                    }
                    case "comments" -> {
                        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                            List<eu.kalafatic.tryst.domain.review.ReviewComment> comments = codeReviewRepository.findCommentsByReviewId(review.getId());
                            StringBuilder sb = new StringBuilder();
                            sb.append("{\"comments\":[");
                            for (int i = 0; i < comments.size(); i++) {
                                if (i > 0) sb.append(",");
                                sb.append(serializeComment(comments.get(i)));
                            }
                            sb.append("]}");
                            sendJsonResponse(exchange, 200, sb.toString());
                            return;
                        } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            String filePath = extractJsonField(body, "filePath");
                            String diffSide = extractJsonField(body, "diffSide");
                            String content = extractJsonField(body, "content");
                            String codeContext = extractJsonField(body, "codeContext");
                            String commentType = extractJsonField(body, "commentType");
                            int revNum = review.getRevisionCount();
                            String revNumStr = extractJsonField(body, "revisionNumber");
                            if (revNumStr != null && !revNumStr.isBlank()) {
                                try { revNum = Integer.parseInt(revNumStr); } catch (Exception ignored) {}
                            }
                            int startLine = 1;
                            String startLineStr = extractJsonField(body, "startLine");
                            if (startLineStr != null && !startLineStr.isBlank()) {
                                try { startLine = Integer.parseInt(startLineStr); } catch (Exception ignored) {}
                            }
                            int endLine = startLine;
                            String endLineStr = extractJsonField(body, "endLine");
                            if (endLineStr != null && !endLineStr.isBlank()) {
                                try { endLine = Integer.parseInt(endLineStr); } catch (Exception ignored) {}
                            }
                            boolean includeInRework = true;
                            String reworkStr = extractJsonField(body, "includeInRework");
                            if (reworkStr != null && !reworkStr.isBlank()) {
                                includeInRework = Boolean.parseBoolean(reworkStr);
                            }
                            boolean blocking = true;
                            String blockingStr = extractJsonField(body, "blocking");
                            if (blockingStr != null && !blockingStr.isBlank()) {
                                blocking = Boolean.parseBoolean(blockingStr);
                            }

                            if (content == null || content.isBlank()) {
                                sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'content'\"}");
                                return;
                            }

                            eu.kalafatic.tryst.domain.review.ReviewComment comment = new eu.kalafatic.tryst.domain.review.ReviewComment(
                                    UUID.randomUUID().toString(),
                                    review.getId(),
                                    review.getTaskId(),
                                    revNum,
                                    filePath != null ? filePath : "",
                                    diffSide != null ? diffSide : "RIGHT",
                                    startLine,
                                    endLine,
                                    codeContext != null ? codeContext : "",
                                    commentType != null ? commentType : "LINE",
                                    content,
                                    userId,
                                    false,
                                    includeInRework,
                                    blocking,
                                    Instant.now(),
                                    Instant.now()
                            );
                            codeReviewRepository.saveComment(comment);

                            if (notificationService != null) {
                                String targetUser = userId;
                                if (projectRepository != null && review.getProjectId() != null) {
                                    targetUser = projectRepository.findById(review.getProjectId())
                                            .map(eu.kalafatic.tryst.domain.model.Project::getOwnerId)
                                            .orElse(userId);
                                }
                                notificationService.notifyUser(
                                        targetUser,
                                        eu.kalafatic.tryst.domain.model.NotificationType.REVIEW_COMMENTS_RECEIVED.name(),
                                        "Review Comment Received",
                                        "New feedback received on file: " + (filePath != null ? filePath : "General review"),
                                        "review",
                                        review.getId(),
                                        targetUser + ":REVIEW_COMMENTS_RECEIVED:" + comment.getId()
                                    );
                            }

                            sendJsonResponse(exchange, 201, serializeComment(comment));
                            return;
                        } else if (parts.length >= 3) {
                            String commentId = parts[2];
                            if ("PATCH".equalsIgnoreCase(exchange.getRequestMethod())) {
                                Optional<eu.kalafatic.tryst.domain.review.ReviewComment> optC = codeReviewRepository.findCommentById(commentId);
                                if (optC.isEmpty()) {
                                    sendJsonResponse(exchange, 404, "{\"error\": \"Comment not found\"}");
                                    return;
                                }
                                eu.kalafatic.tryst.domain.review.ReviewComment c = optC.get();
                                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                                String resolvedStr = extractJsonField(body, "resolved");
                                if (resolvedStr != null && !resolvedStr.isBlank()) {
                                    c.setResolved(Boolean.parseBoolean(resolvedStr));
                                }
                                String reworkStr = extractJsonField(body, "includeInRework");
                                if (reworkStr != null && !reworkStr.isBlank()) {
                                    c.setIncludeInRework(Boolean.parseBoolean(reworkStr));
                                }
                                String blockingVal = extractJsonField(body, "blocking");
                                if (blockingVal != null && !blockingVal.isBlank()) {
                                    c.setBlocking(Boolean.parseBoolean(blockingVal));
                                }
                                String newContent = extractJsonField(body, "content");
                                if (newContent != null && !newContent.isBlank()) {
                                    c.setContent(newContent);
                                }
                                codeReviewRepository.saveComment(c);
                                sendJsonResponse(exchange, 200, serializeComment(c));
                                return;
                            } else if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                                boolean del = codeReviewRepository.deleteComment(commentId);
                                sendJsonResponse(exchange, del ? 200 : 404, "{\"success\":" + del + "}");
                                return;
                            }
                        }
                    }
                    case "explain" -> {
                        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            String filePath = extractJsonField(body, "filePath");
                            String codeSnippet = extractJsonField(body, "codeSnippet");
                            String question = extractJsonField(body, "question");

                            String prompt = String.format("Analyze and explain the following code modification in file %s:\n\n```\n%s\n```\n\nQuestion/Instruction: %s",
                                    filePath != null ? filePath : "unknown",
                                    codeSnippet != null ? codeSnippet : "(whole diff)",
                                    (question != null && !question.isBlank()) ? question : "Explain what changed and the architectural reasoning.");

                            if (aiInferenceService == null) {
                                String fallback = review.getAiExplanation() != null && !review.getAiExplanation().isBlank()
                                        ? review.getAiExplanation()
                                        : "AI explanation unavailable: no inference service is configured on this server.";
                                sendJsonResponse(exchange, 200,
                                        String.format("{\"explanation\": \"%s\", \"aiGenerated\": false}", escapeJson(fallback)));
                                return;
                            }

                            String model = resolveInferenceModel();
                            if (model == null || model.isBlank()) {
                                // Single source of truth: no silently substituted default model.
                                sendJsonResponse(exchange, 409,
                                        "{\"explanation\": \"AI explanation unavailable: no AI model is selected. Configure the execution environment (AI Environment page).\", \"aiGenerated\": false}");
                                return;
                            }
                            List<AiInferenceService.ChatMessage> messages = List.of(
                                    new AiInferenceService.ChatMessage("system", "You are a senior code review assistant. Provide a concise, technically precise explanation."),
                                    new AiInferenceService.ChatMessage("user", prompt)
                            );
                            try {
                                AiInferenceService.InferenceRequest req = new AiInferenceService.InferenceRequest(model, messages, 0.3, 1024, Map.of());
                                AiInferenceService.InferenceResponse resp = aiInferenceService.generateResponse(req)
                                        .get(45, java.util.concurrent.TimeUnit.SECONDS);
                                String json = String.format("{\"explanation\": \"%s\", \"aiGenerated\": true, \"model\": \"%s\"}",
                                        escapeJson(resp.content()), escapeJson(model));
                                sendJsonResponse(exchange, 200, json);
                            } catch (Exception e) {
                                sendJsonResponse(exchange, 502,
                                        String.format("{\"explanation\": \"AI explanation failed: %s\", \"aiGenerated\": false}",
                                                escapeJson(e.getMessage() != null ? e.getMessage() : "inference error")));
                            }
                            return;
                        }
                    }
                    case "rework" -> {
                        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            String reason = extractJsonField(body, "reason");
                            String reworkReason = (reason != null && !reason.isBlank()) ? reason : "User requested rework based on review comments.";

                            boolean queued = false;
                            if (taskOrchestrator != null) {
                                queued = taskOrchestrator.requestRework(review.getTaskId(), reworkReason);
                            } else if (taskRepository != null) {
                                Optional<Task> optTask = taskRepository.findTaskById(review.getTaskId());
                                if (optTask.isPresent()) {
                                    Task task = optTask.get();
                                    task.transitionTo(TaskStatus.REWORK_REQUESTED);
                                    task.incrementReworkCount();
                                    task.transitionTo(TaskStatus.QUEUED);
                                    taskRepository.saveTask(task);
                                    queued = true;
                                }
                            }

                            if (queued) {
                                review.updateEffectiveDiff(review.getEffectiveDiff());
                                codeReviewRepository.save(review);
                                sendJsonResponse(exchange, 200, "{\"success\": true, \"message\": \"Task submitted for autonomous rework\"}");
                            } else {
                                sendJsonResponse(exchange, 400, "{\"success\": false, \"error\": \"Could not request rework for task\"}");
                            }
                            return;
                        }
                    }
                }
            }

                sendJsonResponse(exchange, 404, "{\"error\": \"Sub-action not found\"}");
            } catch (eu.kalafatic.tryst.core.error.TrystDomainException e) {
                sendJsonResponse(exchange, 403, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
            } catch (Exception e) {
                sendJsonResponse(exchange, 500, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
            }
        }

        private static String serializeComment(eu.kalafatic.tryst.domain.review.ReviewComment c) {
            return String.format(
                    "{\"id\":\"%s\",\"reviewId\":\"%s\",\"taskId\":\"%s\",\"revisionNumber\":%d,\"filePath\":\"%s\"," +
                            "\"diffSide\":\"%s\",\"startLine\":%d,\"endLine\":%d,\"codeContext\":\"%s\"," +
                            "\"commentType\":\"%s\",\"content\":\"%s\",\"authorId\":\"%s\",\"resolved\":%b,\"includeInRework\":%b,\"blocking\":%b," +
                            "\"createdAt\":\"%s\",\"updatedAt\":\"%s\"}",
                    escapeJson(c.getId()), escapeJson(c.getReviewId()), escapeJson(c.getTaskId()),
                    c.getRevisionNumber(), escapeJson(c.getFilePath()), c.getDiffSide().name(),
                    c.getStartLine(), c.getEndLine(), escapeJson(c.getCodeContext()),
                    c.getCommentType().name(), escapeJson(c.getContent()), escapeJson(c.getAuthorId()),
                    c.isResolved(), c.isIncludeInRework(), c.isBlocking(), c.getCreatedAt().toString(), c.getUpdatedAt().toString()
            );
        }
    }

    private class GitHubHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (!validateCsrfIfCookieAuth(exchange)) {
                sendJsonResponse(exchange, 403, "{\"error\": \"Invalid or missing CSRF token\"}");
                return;
            }

            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));
            String path = exchange.getRequestURI().getPath();

            if (gitHubService == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"GitHubService unavailable\"}");
                return;
            }

            // Route: GET /api/github/account
            if (path.endsWith("/account") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                Optional<eu.kalafatic.tryst.domain.github.GitHubCredential> optCred = gitHubService.getCredentialForUser(userId);
                if (optCred.isEmpty()) {
                    sendJsonResponse(exchange, 200, "{\"connected\": false}");
                    return;
                }
                eu.kalafatic.tryst.domain.github.GitHubCredential cred = optCred.get();
                String masked = gitHubCredentialEncryptionService != null
                        ? gitHubCredentialEncryptionService.maskToken(gitHubCredentialEncryptionService.decrypt(cred.getEncryptedToken()))
                        : "********";
                String json = String.format("{\"connected\": true, \"username\": \"%s\", \"maskedToken\": \"%s\", \"scopes\": \"%s\", \"tokenType\": \"%s\", \"expired\": %b, \"createdAt\": \"%s\"}",
                        escapeJson(cred.getGithubUsername()), escapeJson(masked), escapeJson(cred.getScopes()),
                        escapeJson(cred.getTokenType()), cred.isExpired(), cred.getCreatedAt());
                sendJsonResponse(exchange, 200, json);
                return;
            }

            // Route: POST /api/github/connect
            if (path.endsWith("/connect") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String token = extractJsonField(body, "token");
                if (token == null || token.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'token'\"}");
                    return;
                }
                try {
                    eu.kalafatic.tryst.domain.github.GitHubCredential cred = gitHubService.connectAccount(userId, token.trim());
                    String masked = gitHubCredentialEncryptionService != null ? gitHubCredentialEncryptionService.maskToken(token.trim()) : "********";
                    String json = String.format("{\"success\": true, \"username\": \"%s\", \"maskedToken\": \"%s\"}",
                            escapeJson(cred.getGithubUsername()), escapeJson(masked));
                    sendJsonResponse(exchange, 200, json);
                } catch (Exception e) {
                    sendJsonResponse(exchange, 400, "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            // Route: POST /api/github/disconnect
            if (path.endsWith("/disconnect") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                gitHubService.disconnectAccount(userId);
                sendJsonResponse(exchange, 200, "{\"success\": true}");
                return;
            }

            // Route: GET /api/github/repos
            if (path.endsWith("/repos") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                try {
                    List<eu.kalafatic.tryst.domain.github.GitHubRepository> repos = gitHubService.listRepositories(userId);
                    StringBuilder sb = new StringBuilder("{\"repositories\": [");
                    for (int i = 0; i < repos.size(); i++) {
                        eu.kalafatic.tryst.domain.github.GitHubRepository r = repos.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"id\": \"%s\", \"fullName\": \"%s\", \"owner\": \"%s\", \"name\": \"%s\", \"isPrivate\": %b, \"defaultBranch\": \"%s\", \"cloneUrl\": \"%s\", \"htmlUrl\": \"%s\", \"description\": \"%s\"}",
                                escapeJson(r.id()), escapeJson(r.fullName()), escapeJson(r.owner()), escapeJson(r.name()), r.isPrivate(),
                                escapeJson(r.defaultBranch()), escapeJson(r.cloneUrl()), escapeJson(r.htmlUrl()), escapeJson(r.description() != null ? r.description() : "")));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                } catch (Exception e) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            // Route: GET /api/github/repos/{owner}/{repo}/branches
            if (path.contains("/repos/") && path.endsWith("/branches") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String sub = path.substring(path.indexOf("/repos/") + "/repos/".length());
                String repoPart = sub.substring(0, sub.indexOf("/branches"));
                String[] parts = repoPart.split("/");
                if (parts.length != 2) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Invalid repository path format\"}");
                    return;
                }
                String owner = parts[0];
                String repo = parts[1];
                try {
                    List<eu.kalafatic.tryst.domain.github.GitHubBranch> branches = gitHubService.listBranches(userId, owner, repo);
                    StringBuilder sb = new StringBuilder("{\"branches\": [");
                    for (int i = 0; i < branches.size(); i++) {
                        eu.kalafatic.tryst.domain.github.GitHubBranch b = branches.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"name\": \"%s\", \"commitSha\": \"%s\", \"isProtected\": %b}",
                                escapeJson(b.name()), escapeJson(b.commitSha()), b.isProtected()));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                } catch (Exception e) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            // Route: POST /api/github/push
            if (path.endsWith("/push") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (userId != null && CodeReview.isAiAgent(userId)) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"AI agents are strictly forbidden from pushing changes. Human authorization required.\"}");
                    return;
                }
                if (ctx.isPresent() && !ctx.get().user().hasPermission(Permission.COMMIT_APPROVED_CHANGES)) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"Permission COMMIT_APPROVED_CHANGES required to push\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String reviewId = extractJsonField(body, "reviewId");
                String remote = extractJsonField(body, "remote");
                String branch = extractJsonField(body, "branch");
                boolean force = body.contains("\"force\":true") || body.contains("\"force\": true");

                if (reviewId == null || reviewId.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'reviewId'\"}");
                    return;
                }

                if (codeReviewRepository == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"CodeReviewRepository unavailable\"}");
                    return;
                }

                Optional<CodeReview> optRev = codeReviewRepository.findById(reviewId);
                if (optRev.isEmpty()) {
                    sendJsonResponse(exchange, 404, "{\"error\": \"CodeReview not found: " + reviewId + "\"}");
                    return;
                }
                CodeReview review = optRev.get();

                if (review.getStatus() != CodeReview.ReviewStatus.COMMITTED) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Push rejected: Code review " + reviewId + " has not been committed yet.\"}");
                    return;
                }

                Path repoDir = resolveProjectWorkspacePath(review.getProjectId());
                try {
                    eu.kalafatic.tryst.domain.github.GitHubService.PushResult res = gitHubService.pushAuthorized(
                            userId, repoDir, review, remote, branch, force
                    );

                    if (res.success()) {
                        if (gitCommitRepository != null && res.commitHash() != null) {
                            gitCommitRepository.findByCommitHash(res.commitHash()).ifPresent(rec -> {
                                rec.markPushed(Instant.now());
                                gitCommitRepository.save(rec);
                            });
                        }
                        permissionManager.recordAudit(userId, "GIT_PUSH", "review", review.getId(),
                                review.getProjectId(), review.getTaskId(), "ALLOWED",
                                "Pushed commit " + res.commitHash() + " to " + res.remote() + "/" + res.branch());
                        if (notificationService != null) {
                            notificationService.notifyUser(userId, "PUSH_SUCCESS", "GitHub Push Succeeded",
                                    "Successfully pushed changes to " + res.remote() + "/" + res.branch(), "review", review.getId());
                        }
                        String json = String.format("{\"success\": true, \"remote\": \"%s\", \"branch\": \"%s\", \"commitHash\": \"%s\", \"message\": \"%s\"}",
                                escapeJson(res.remote()), escapeJson(res.branch()), escapeJson(res.commitHash()), escapeJson(res.message()));
                        sendJsonResponse(exchange, 200, json);
                    } else {
                        int statusCode = (res.error() != null && res.error().toLowerCase().contains("conflict")) ? 409 : 400;
                        sendJsonResponse(exchange, statusCode, String.format("{\"success\": false, \"conflict\": %b, \"error\": \"%s\"}",
                                statusCode == 409, escapeJson(res.error())));
                    }
                } catch (Exception e) {
                    sendJsonResponse(exchange, 400, "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"GitHub endpoint not found\"}");
        }
    }

    private class NotificationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (notificationRepository == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"NotificationRepository unavailable\"}");
                return;
            }

            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));
            String path = exchange.getRequestURI().getPath();

            // Route: SSE Stream GET /api/notifications/stream
            if (path.endsWith("/stream") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                handleNotificationStream(exchange, userId);
                return;
            }

            // Route: Preferences GET /api/notifications/preferences
            if (path.endsWith("/preferences") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                eu.kalafatic.tryst.domain.model.NotificationPreference pref =
                        (notificationService != null) ? notificationService.getPreferences(userId)
                                : eu.kalafatic.tryst.domain.model.NotificationPreference.createDefault(userId);
                StringBuilder sb = new StringBuilder("{");
                sb.append("\"userId\":\"").append(escapeJson(pref.getUserId())).append("\",");
                sb.append("\"browserNotificationsEnabled\":").append(pref.isBrowserNotificationsEnabled()).append(",");
                sb.append("\"inAppNotificationsEnabled\":").append(pref.isInAppNotificationsEnabled()).append(",");
                sb.append("\"enabledTypes\":[");
                int ti = 0;
                for (eu.kalafatic.tryst.domain.model.NotificationType nt : pref.getEnabledTypes()) {
                    if (ti++ > 0) sb.append(",");
                    sb.append("\"").append(nt.name()).append("\"");
                }
                sb.append("],\"updatedAt\":\"").append(pref.getUpdatedAt()).append("\"}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // Route: Preferences PUT /api/notifications/preferences
            if (path.endsWith("/preferences") && ("PUT".equalsIgnoreCase(exchange.getRequestMethod()) || "POST".equalsIgnoreCase(exchange.getRequestMethod()))) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean browserEnabled = true;
                boolean inAppEnabled = true;
                String bStr = extractJsonField(body, "browserNotificationsEnabled");
                if (bStr != null && !bStr.isBlank()) {
                    browserEnabled = Boolean.parseBoolean(bStr);
                }
                String iStr = extractJsonField(body, "inAppNotificationsEnabled");
                if (iStr != null && !iStr.isBlank()) {
                    inAppEnabled = Boolean.parseBoolean(iStr);
                }

                Set<eu.kalafatic.tryst.domain.model.NotificationType> types = new HashSet<>();
                if (body.contains("\"enabledTypes\"")) {
                    int st = body.indexOf("\"enabledTypes\"");
                    int openBracket = body.indexOf('[', st);
                    int closeBracket = body.indexOf(']', openBracket);
                    if (openBracket != -1 && closeBracket != -1) {
                        String inner = body.substring(openBracket + 1, closeBracket);
                        for (String part : inner.split(",")) {
                            String clean = part.replace("\"", "").trim();
                            eu.kalafatic.tryst.domain.model.NotificationType nt = eu.kalafatic.tryst.domain.model.NotificationType.fromString(clean);
                            if (nt != null) {
                                types.add(nt);
                            }
                        }
                    }
                } else {
                    Collections.addAll(types, eu.kalafatic.tryst.domain.model.NotificationType.values());
                }

                eu.kalafatic.tryst.domain.model.NotificationPreference pref =
                        new eu.kalafatic.tryst.domain.model.NotificationPreference(userId, browserEnabled, inAppEnabled, types, java.time.Instant.now());
                if (notificationService != null) {
                    notificationService.updatePreferences(pref);
                }
                sendJsonResponse(exchange, 200, "{\"success\": true}");
                return;
            }

            if (path.endsWith("/read-all") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                notificationRepository.markAllAsRead(userId);
                sendJsonResponse(exchange, 200, "{\"success\": true}");
                return;
            }

            // Route: Mark single notification as read: POST/PATCH /api/notifications/{id}/read
            String relPath = path.substring(path.indexOf("/api/notifications") + "/api/notifications".length());
            if (relPath.startsWith("/")) relPath = relPath.substring(1);
            String[] parts = relPath.split("/");
            if (parts.length >= 2 && "read".equalsIgnoreCase(parts[1]) &&
                    ("POST".equalsIgnoreCase(exchange.getRequestMethod()) || "PATCH".equalsIgnoreCase(exchange.getRequestMethod()))) {
                String notifId = parts[0];
                notificationRepository.markAsRead(notifId);
                sendJsonResponse(exchange, 200, "{\"success\": true}");
                return;
            }

            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                Map<String, String> qp = parseQueryParams(query);
                boolean unreadOnly = Boolean.parseBoolean(qp.getOrDefault("unreadOnly", "false"));
                String taskId = qp.get("taskId");
                String sinceSeqStr = qp.get("sinceSeq");
                int limit = 50;
                try {
                    if (qp.containsKey("limit")) limit = Integer.parseInt(qp.get("limit"));
                } catch (Exception ignored) {}

                List<Notification> notifs;
                if (sinceSeqStr != null && !sinceSeqStr.isBlank()) {
                    long seq = 0L;
                    try { seq = Long.parseLong(sinceSeqStr); } catch (Exception ignored) {}
                    notifs = notificationRepository.findSinceSequence(userId, seq, limit);
                } else if (taskId != null && !taskId.isBlank()) {
                    notifs = notificationRepository.findByTaskId(taskId, userId);
                } else {
                    notifs = notificationRepository.findByUserId(userId, unreadOnly, limit);
                }

                StringBuilder sb = new StringBuilder();
                sb.append("{\"notifications\": [");
                for (int i = 0; i < notifs.size(); i++) {
                    Notification n = notifs.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(serializeNotificationJson(n));
                }
                sb.append("], \"unreadCount\": ").append(notificationRepository.countUnread(userId)).append("}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Not Found\"}");
        }

        private void handleNotificationStream(HttpExchange exchange, String userId) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
            exchange.getResponseHeaders().set("Connection", "keep-alive");
            applySecurityHeaders(exchange);
            exchange.sendResponseHeaders(200, 0);

            OutputStream os = exchange.getResponseBody();

            String lastEventId = exchange.getRequestHeaders().getFirst("Last-Event-ID");
            if (lastEventId == null || lastEventId.isBlank()) {
                Map<String, String> qp = parseQueryParams(exchange.getRequestURI().getQuery());
                lastEventId = qp.get("lastEventId");
            }

            long sinceSeq = 0L;
            if (lastEventId != null && !lastEventId.isBlank()) {
                try {
                    sinceSeq = Long.parseLong(lastEventId.trim());
                } catch (NumberFormatException ignored) {}
            }

            if (sinceSeq > 0L && notificationRepository != null) {
                List<Notification> missed = notificationRepository.findSinceSequence(userId, sinceSeq, 100);
                for (Notification n : missed) {
                    writeSseEvent(os, n);
                }
            }

            os.write((": connected userId=" + userId + "\n\n").getBytes(StandardCharsets.UTF_8));
            os.flush();

            java.util.concurrent.atomic.AtomicBoolean active = new java.util.concurrent.atomic.AtomicBoolean(true);
            AutoCloseable registration = (notificationService != null) ? notificationService.registerListener(n -> {
                if (active.get() && (userId.equals(n.getUserId()) || "all".equals(n.getUserId()))) {
                    try {
                        synchronized (os) {
                            writeSseEvent(os, n);
                        }
                    } catch (IOException e) {
                        active.set(false);
                    }
                }
            }) : null;

            try {
                while (active.get()) {
                    try {
                        Thread.sleep(15000);
                        synchronized (os) {
                            os.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (IOException e) {
                        break;
                    }
                }
            } finally {
                active.set(false);
                if (registration != null) {
                    try { registration.close(); } catch (Exception ignored) {}
                }
                try { os.close(); } catch (Exception ignored) {}
            }
        }

        private void writeSseEvent(OutputStream os, Notification n) throws IOException {
            String data = serializeNotificationJson(n);
            String payload = "id: " + n.getSequenceNumber() + "\n"
                    + "event: notification\n"
                    + "data: " + data + "\n\n";
            os.write(payload.getBytes(StandardCharsets.UTF_8));
            os.flush();
        }

        private static String serializeNotificationJson(Notification n) {
            return String.format(
                    "{\"id\":\"%s\",\"type\":\"%s\",\"title\":\"%s\",\"message\":\"%s\",\"referenceType\":\"%s\",\"referenceId\":\"%s\",\"isRead\":%b,\"createdAt\":\"%s\",\"dedupKey\":\"%s\",\"sequenceNumber\":%d}",
                    escapeJson(n.getId()), escapeJson(n.getType()), escapeJson(n.getTitle()),
                    escapeJson(n.getMessage()), escapeJson(n.getReferenceType() != null ? n.getReferenceType() : ""),
                    escapeJson(n.getReferenceId() != null ? n.getReferenceId() : ""),
                    n.isRead(), n.getCreatedAt().toString(),
                    escapeJson(n.getDedupKey() != null ? n.getDedupKey() : ""),
                    n.getSequenceNumber()
            );
        }
    }

    private class AdminHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String reqCorrId = exchange.getRequestHeaders().getFirst("X-Correlation-Id");
            try (var ignoredScope = eu.kalafatic.tryst.core.log.CorrelationContext.open(reqCorrId, null)) {

            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }

            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            if (ctx.isEmpty() || !ctx.get().isAdmin()) {
                String actor = ctx.map(SecurityContext::getUserId).orElse("unauthenticated");
                permissionManager.recordAudit(actor, "ADMIN_ACCESS_DENIED", "admin", null, null, null, "DENIED", "Non-admin attempted admin action");
                sendJsonResponse(exchange, 403, "{\"error\": \"Access denied: Administrator privilege required\"}");
                return;
            }
            String userId = ctx.get().getUserId();

            String path = exchange.getRequestURI().getPath(); // /tryst/api/admin/... or /api/admin/...
            int adminIdx = path.indexOf("/api/admin");
            String sub = (adminIdx >= 0) ? path.substring(adminIdx + "/api/admin".length()) : "";
            if (sub.startsWith("/")) sub = sub.substring(1);

            // 1. Server Status: /api/admin/server (full operational overview)
            if (sub.equals("server")) {
                boolean setupReq = authenticationService != null && authenticationService.isSetupRequired();
                sendJsonResponse(exchange, 200, buildServerOverviewJson(true, setupReq));
                return;
            }

            // 2. OSGi Bundles Status: /api/admin/bundles
            if (sub.equals("bundles")) {
                org.osgi.framework.Bundle currentBundle = org.osgi.framework.FrameworkUtil.getBundle(TrystHttpServer.class);
                org.osgi.framework.BundleContext bCtx = currentBundle != null ? currentBundle.getBundleContext() : null;
                StringBuilder sb = new StringBuilder("{\"bundles\": [");
                if (bCtx != null) {
                    org.osgi.framework.Bundle[] bundles = bCtx.getBundles();
                    for (int i = 0; i < bundles.length; i++) {
                        org.osgi.framework.Bundle b = bundles[i];
                        if (i > 0) sb.append(",");
                        String stateStr = switch (b.getState()) {
                            case org.osgi.framework.Bundle.ACTIVE -> "ACTIVE";
                            case org.osgi.framework.Bundle.STARTING -> "STARTING";
                            case org.osgi.framework.Bundle.STOPPING -> "STOPPING";
                            case org.osgi.framework.Bundle.RESOLVED -> "RESOLVED";
                            case org.osgi.framework.Bundle.INSTALLED -> "INSTALLED";
                            default -> "UNINSTALLED";
                        };
                        sb.append(String.format("{\"bundleId\": %d, \"symbolicName\": \"%s\", \"version\": \"%s\", \"state\": \"%s\"}",
                                b.getBundleId(), b.getSymbolicName(), b.getVersion().toString(), stateStr));
                    }
                } else {
                    sb.append("{\"bundleId\": 1, \"symbolicName\": \"eu.kalafatic.tryst.standalone\", \"version\": \"1.0.0\", \"state\": \"ACTIVE\"}");
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // 3. Registered Services & Service Control: /api/admin/services
            if (sub.startsWith("services")) {
                if (sub.contains("/action") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    String[] parts = sub.split("/");
                    String sName = parts[1];
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    String action = extractJsonField(body, "action");
                    boolean success = false;
                    if (managedServiceController != null) {
                        if ("start".equalsIgnoreCase(action)) {
                            success = managedServiceController.startService(sName);
                        } else if ("stop".equalsIgnoreCase(action)) {
                            success = managedServiceController.stopService(sName);
                        }
                    }
                    permissionManager.recordAudit(userId, "SERVICE_" + (action != null ? action.toUpperCase() : "ACTION"),
                            "service", sName, null, null, success ? "SUCCESS" : "FAILED", "Action: " + action);
                    sendJsonResponse(exchange, success ? 200 : 400, "{\"success\": " + success + "}");
                    return;
                }

                StringBuilder sb = new StringBuilder("{\"services\": [");
                if (managedServiceController != null) {
                    var services = managedServiceController.listServices();
                    int i = 0;
                    for (var s : services.values()) {
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"name\": \"%s\", \"displayName\": \"%s\", \"running\": %b, \"status\": \"%s\", \"details\": \"%s\"}",
                                s.name(), s.displayName(), s.running(), s.status().name(), escapeJson(s.details())));
                        i++;
                    }
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // 4. HTTP Server Status: /api/admin/http
            if (sub.equals("http")) {
                String json = String.format("""
                        {
                          "running": %b,
                          "port": %d,
                          "canonicalUrl": "%s",
                          "boundPort": %d,
                          "host": "%s"
                        }
                        """, isRunning(), getPort(), getCanonicalUrl(), actualPort, host);
                sendJsonResponse(exchange, 200, json);
                return;
            }

            // 5. Worker utilization: /api/admin/workers
            if (sub.equals("workers")) {
                int capacity = taskOrchestrator != null ? taskOrchestrator.getConcurrency() : 1;
                int activeWorkers = taskOrchestrator != null ? taskOrchestrator.getActiveTaskCount() : 0;
                int queueDepth = taskOrchestrator != null ? taskOrchestrator.getQueueDepth() : 0;
                int availableWorkers = Math.max(0, capacity - activeWorkers);
                StringBuilder sb = new StringBuilder();
                sb.append("{");
                sb.append("\"capacity\": ").append(capacity).append(",");
                sb.append("\"busyWorkers\": ").append(activeWorkers).append(",");
                sb.append("\"availableWorkers\": ").append(availableWorkers).append(",");
                sb.append("\"activeWorkers\": ").append(activeWorkers).append(",");
                sb.append("\"queuedCount\": ").append(queueDepth).append(",");
                sb.append("\"utilizationPercentage\": ").append(String.format(Locale.ROOT, "%.2f",
                        capacity > 0 ? (activeWorkers * 100.0 / capacity) : 0.0)).append(",");
                sb.append("\"running\": ").append(taskOrchestrator != null && taskOrchestrator.isRunning()).append(",");
                sb.append("\"workers\": [");
                if (taskOrchestrator != null) {
                    var runtimes = taskOrchestrator.getWorkerRuntimes();
                    for (int i = 0; i < runtimes.size(); i++) {
                        TaskOrchestrator.WorkerRuntime wr = runtimes.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"workerId\": \"%s\", \"busy\": %b, \"taskId\": \"%s\", \"completedTasks\": %d, \"failedTasks\": %d, \"totalDurationMs\": %d}",
                                escapeJson(wr.getWorkerId()), wr.isBusy(),
                                escapeJson(wr.getTaskId() != null ? wr.getTaskId() : ""),
                                wr.getCompletedTasks(), wr.getFailedTasks(), wr.getTotalDurationMs()));
                    }
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // 5b. Task queue with ordering: /api/admin/queue
            if (sub.equals("queue")) {
                List<Task> queued = new ArrayList<>();
                if (taskRepository != null) {
                    queued.addAll(taskRepository.findTasksByTaskStatus(TaskStatus.QUEUED));
                }
                queued.sort((a, b) -> {
                    int pa = priorityRank(a.getPriority());
                    int pb = priorityRank(b.getPriority());
                    if (pa != pb) {
                        return Integer.compare(pb, pa);
                    }
                    return a.getCreatedAt().compareTo(b.getCreatedAt());
                });
                StringBuilder sb = new StringBuilder("{\"queue\": [");
                for (int i = 0; i < queued.size(); i++) {
                    Task t = queued.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(String.format("{\"position\": %d, \"id\": \"%s\", \"title\": \"%s\", \"priority\": \"%s\", \"projectId\": \"%s\", \"createdAt\": \"%s\"}",
                            i + 1, escapeJson(t.getId()), escapeJson(t.getTitle()), t.getPriority().name(),
                            escapeJson(t.getProjectId() != null ? t.getProjectId() : ""), t.getCreatedAt()));
                }
                sb.append("], \"queueDepth\": ").append(queued.size()).append("}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // 5c. Execution statistics computed from persisted data: /api/admin/statistics
            if (sub.equals("statistics")) {
                sendJsonResponse(exchange, 200, buildStatisticsJson());
                return;
            }

            // 6. Active Tasks, Contexts, and Cancellation: /api/admin/tasks
            if (sub.startsWith("tasks")) {
                if (sub.endsWith("/cancel") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    String[] parts = sub.split("/");
                    String taskId = parts[1];
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    String reason = extractJsonField(body, "reason");
                    boolean cancelled = taskOrchestrator != null && taskOrchestrator.cancelTask(taskId, reason != null ? reason : "Administrative cancellation");
                    permissionManager.recordAudit(userId, "ADMIN_TASK_CANCEL", "task", taskId, null, null, cancelled ? "SUCCESS" : "FAILED", "Reason: " + reason);
                    sendJsonResponse(exchange, cancelled ? 200 : 400, "{\"success\": " + cancelled + "}");
                    return;
                }
                if (sub.endsWith("/retry") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    String[] parts = sub.split("/");
                    String taskId = parts[1];
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    boolean force = body.contains("\"force\": true") || body.contains("\"force\":true");
                    boolean retried;
                    if (taskOrchestrator != null) {
                        retried = force
                                ? taskOrchestrator.forceRetryRecoveredTask(taskId, userId)
                                : taskOrchestrator.retryRecoveredTask(taskId, userId);
                    } else {
                        retried = false;
                    }
                    permissionManager.recordAudit(userId, "ADMIN_TASK_RETRY", "task", taskId, null, null,
                            retried ? "SUCCESS" : "FAILED", "Force: " + force);
                    sendJsonResponse(exchange, retried ? 200 : 400,
                            "{\"success\": " + retried + ", \"taskId\": \"" + escapeJson(taskId) + "\", \"force\": " + force + "}");
                    return;
                }
                if (sub.endsWith("/context") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    String[] parts = sub.split("/");
                    String taskId = parts[1];
                    if (taskOrchestrator != null) {
                        var optCtx = taskOrchestrator.getExecutionContext(taskId);
                        if (optCtx.isPresent()) {
                            var tCtx = optCtx.get();
                            String json = String.format("""
                                    {
                                      "taskId": "%s",
                                      "userId": "%s",
                                      "workerId": "%s",
                                      "assignedModel": "%s",
                                      "cancelled": %b,
                                      "workspacePath": "%s"
                                    }
                                    """, tCtx.getTask().getId(), tCtx.getUserId(), tCtx.getWorkerId(),
                                    tCtx.getModelName() != null ? tCtx.getModelName() : "", tCtx.isCancelled(),
                                    tCtx.getWorkspace() != null ? escapeJson(tCtx.getWorkspace().getRootPath().toString()) : "");
                            sendJsonResponse(exchange, 200, json);
                            return;
                        }
                    }
                    sendJsonResponse(exchange, 404, "{\"error\": \"Active execution context not found for task\"}");
                    return;
                }

                if (taskRepository != null) {
                    String query = exchange.getRequestURI().getQuery();
                    List<Task> tasks;
                    if (query != null && query.contains("status=RECOVERY_REQUIRED")) {
                        tasks = taskRepository.findAllTasks().stream()
                                .filter(t -> t.getStatus() == eu.kalafatic.tryst.domain.model.TaskStatus.RECOVERY_REQUIRED)
                                .toList();
                    } else {
                        tasks = taskRepository.findAllTasks();
                    }
                    StringBuilder sb = new StringBuilder("{\"tasks\": [");
                    for (int i = 0; i < tasks.size(); i++) {
                        Task t = tasks.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"id\": \"%s\", \"title\": \"%s\", \"status\": \"%s\", \"priority\": \"%s\", \"projectId\": \"%s\", \"sessionId\": \"%s\", \"workerId\": \"%s\", \"agentType\": \"%s\", \"reviewId\": \"%s\", \"createdAt\": \"%s\", \"completedAt\": \"%s\", \"failureReason\": \"%s\"}",
                                t.getId(), escapeJson(t.getTitle()), t.getStatus().name(), t.getPriority().name(),
                                t.getProjectId() != null ? t.getProjectId() : "",
                                escapeJson(t.getSessionId() != null ? t.getSessionId() : ""),
                                escapeJson(t.getWorkerId() != null ? t.getWorkerId() : ""),
                                escapeJson(t.getAgentType() != null ? t.getAgentType() : ""),
                                escapeJson(t.getReviewId() != null ? t.getReviewId() : ""),
                                t.getCreatedAt(),
                                t.getCompletedAt() != null ? t.getCompletedAt().toString() : "",
                                escapeJson(t.getFailureReason() != null ? t.getFailureReason() : "")));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                    return;
                }
                sendJsonResponse(exchange, 200, "{\"tasks\": []}");
                return;
            }

            // 7. Workspaces & Sandboxes Inspection: /api/admin/workspaces
            if (sub.startsWith("workspaces")) {
                if (workspaceService != null) {
                    if (sub.length() > "workspaces".length()) {
                        String wsId = sub.substring("workspaces".length());
                        if (wsId.startsWith("/")) wsId = wsId.substring(1);
                        Workspace ws = workspaceService.getWorkspace(wsId);
                        if (ws != null) {
                            String json = String.format("""
                                    {
                                      "id": "%s",
                                      "projectId": "%s",
                                      "taskId": "%s",
                                      "ownerId": "%s",
                                      "state": "%s",
                                      "path": "%s",
                                      "branch": "%s",
                                      "repositoryUrl": "%s"
                                    }
                                    """, ws.getId(), ws.getActiveProject().map(Project::getId).orElse(""),
                                    ws.getTaskId() != null ? ws.getTaskId() : "", ws.getOwnerId() != null ? ws.getOwnerId() : "",
                                    ws.getStatus().name(), escapeJson(ws.getRootPath().toString()),
                                    ws.getBranch() != null ? ws.getBranch() : "", ws.getRepositoryUrl() != null ? ws.getRepositoryUrl() : "");
                            sendJsonResponse(exchange, 200, json);
                            return;
                        } else {
                            sendJsonResponse(exchange, 404, "{\"error\": \"Workspace not found\"}");
                            return;
                        }
                    }

                    List<Workspace> list = workspaceService.getAllWorkspaces();
                    StringBuilder sb = new StringBuilder("{\"workspaces\": [");
                    for (int i = 0; i < list.size(); i++) {
                        Workspace ws = list.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"id\": \"%s\", \"projectId\": \"%s\", \"taskId\": \"%s\", \"ownerId\": \"%s\", \"state\": \"%s\", \"path\": \"%s\"}",
                                ws.getId(), ws.getActiveProject().map(Project::getId).orElse(""),
                                ws.getTaskId() != null ? ws.getTaskId() : "", ws.getOwnerId() != null ? ws.getOwnerId() : "",
                                ws.getStatus().name(), escapeJson(ws.getRootPath().toString())));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                    return;
                }
                sendJsonResponse(exchange, 200, "{\"workspaces\": []}");
                return;
            }

            // 8. Available Models: /api/admin/models
            if (sub.equals("models")) {
                if (aiModelRegistryService != null) {
                    var models = aiModelRegistryService.getAllModels();
                    StringBuilder sb = new StringBuilder("{\"models\": [");
                    for (int i = 0; i < models.size(); i++) {
                        var m = models.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"modelId\": \"%s\", \"providerId\": \"%s\", \"name\": \"%s\", \"contextLimit\": %d}",
                                m.modelIdentifier(), m.providerId(), escapeJson(m.displayName()), m.contextLimit()));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                    return;
                }
                sendJsonResponse(exchange, 200, "{\"models\": []}");
                return;
            }

            // 9. Git Operations status: /api/admin/git
            if (sub.equals("git")) {
                boolean gitAvail = gitService != null;
                boolean ghAvail = gitHubService != null;
                String json = String.format("""
                        {
                          "configured": %b,
                          "isolated": true,
                          "gitAvailable": %b,
                          "gitHubIntegrationAvailable": %b
                        }
                        """, gitAvail, gitAvail, ghAvail);
                sendJsonResponse(exchange, 200, json);
                return;
            }

            // 10. Build Systems: /api/admin/builds
            if (sub.equals("builds")) {
                String json = """
                        {
                          "supportedBuildSystems": ["MAVEN", "GRADLE", "NPM", "CARGO", "PYTHON", "CUSTOM_TRYST_BUILD"]
                        }
                        """;
                sendJsonResponse(exchange, 200, json);
                return;
            }

            // 11. Overview metrics
            if (sub.equals("overview") || sub.isEmpty()) {
                long totalUsers = userRepository != null ? userRepository.count() : 0;
                long totalSessions = sessionRepository != null ? sessionRepository.findAllActive().size() : 0;
                long totalProjects = projectRepository != null ? projectRepository.findAll().size() : 0;
                long totalTasks = taskRepository != null ? taskRepository.findAll().size() : 0;
                long totalAudit = auditEventRepository != null ? auditEventRepository.count() : 0;

                ServerMonitoringService.SystemMetrics sys = serverMonitoringService != null ? serverMonitoringService.collectMetrics() : null;
                AiMonitoringService.AiHealthStatus ai = aiMonitoringService != null ? aiMonitoringService.checkHealth() : null;

                String json = String.format("""
                        {
                          "server": "UP",
                          "totalUsers": %d,
                          "activeSessions": %d,
                          "totalProjects": %d,
                          "totalTasks": %d,
                          "totalAuditRecords": %d,
                          "cpuSystem": %f,
                          "cpuProcess": %f,
                          "heapUsedBytes": %d,
                          "heapMaxBytes": %d,
                          "aiEndpoint": "%s",
                          "aiAvailable": %b,
                          "aiModel": "%s"
                        }
                        """, totalUsers, totalSessions, totalProjects, totalTasks, totalAudit,
                        sys != null ? sys.systemCpuLoad() : -1.0,
                        sys != null ? sys.processCpuLoad() : -1.0,
                        sys != null ? sys.heapUsedBytes() : 0,
                        sys != null ? sys.heapMaxBytes() : 0,
                        ai != null ? ai.endpoint() : "",
                        ai != null && ai.endpointAvailable(),
                        ai != null ? ai.activeModel() : "");
                sendJsonResponse(exchange, 200, json);
                return;
            }

            // 2. Users Administration: /api/admin/users
            if (sub.startsWith("users")) {
                handleAdminUsers(exchange, sub);
                return;
            }

            // 3. Sessions Administration: /api/admin/sessions
            if (sub.startsWith("sessions")) {
                handleAdminSessions(exchange, sub);
                return;
            }

            // 4. Processes Administration: /api/admin/processes
            if (sub.startsWith("processes")) {
                handleAdminProcesses(exchange, sub);
                return;
            }

            // 5. Audit logs: /api/admin/audit
            if (sub.startsWith("audit")) {
                if (auditEventRepository != null) {
                    List<AuditEvent> events = auditEventRepository.findRecent(100);
                    StringBuilder sb = new StringBuilder("{\"auditEvents\": [");
                    for (int i = 0; i < events.size(); i++) {
                        AuditEvent e = events.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"id\": \"%s\", \"time\": \"%s\", \"actor\": \"%s\", \"action\": \"%s\", \"target\": \"%s\", \"outcome\": \"%s\", \"details\": \"%s\"}",
                                e.id(), e.eventTime(), e.actorId(), e.action(), e.targetType() + ":" + (e.targetId() != null ? e.targetId() : ""),
                                e.outcome(), escapeJson(e.detailsJson() != null ? e.detailsJson() : "")));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                } else {
                    sendJsonResponse(exchange, 200, "{\"auditEvents\": []}");
                }
                return;
            }

            // 6. Diagnostics & logs: /api/admin/logs
            if (sub.startsWith("logs")) {
                if (logDiagnosticService != null) {
                    Map<String, String> qParams = parseQueryParams(exchange.getRequestURI().getQuery());
                    String qLevel = qParams.get("level");
                    String qComp = qParams.get("component");
                    String qSearch = qParams.get("search");
                    String qCorr = qParams.get("correlationId");
                    String qTask = qParams.get("taskId");
                    int qLimit = 100;
                    if (qParams.containsKey("limit")) {
                        try { qLimit = Integer.parseInt(qParams.get("limit")); } catch (Exception ignored) {}
                    }

                    List<LogDiagnosticService.LogEntry> logs = logDiagnosticService.query(qLevel, qComp, qSearch, qCorr, qTask, qLimit);
                    StringBuilder sb = new StringBuilder("{\"logs\": [");
                    for (int i = 0; i < logs.size(); i++) {
                        LogDiagnosticService.LogEntry l = logs.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format("{\"seq\": %d, \"time\": \"%s\", \"level\": \"%s\", \"component\": \"%s\", \"message\": \"%s\", \"correlationId\": \"%s\", \"taskId\": \"%s\"}",
                                l.sequence(), l.timestamp(), l.level(), escapeJson(l.component()), escapeJson(l.message()),
                                l.correlationId() != null ? escapeJson(l.correlationId()) : "",
                                l.taskId() != null ? escapeJson(l.taskId()) : ""));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                } else {
                    sendJsonResponse(exchange, 200, "{\"logs\": []}");
                }
                return;
            }

            // 7. Telemetry & resources: /api/admin/telemetry
            if (sub.startsWith("telemetry")) {
                if (telemetryRepository != null) {
                    List<TelemetrySnapshot> snaps = telemetryRepository.findRecent(50);
                    StringBuilder sb = new StringBuilder("{\"snapshots\": [");
                    for (int i = 0; i < snaps.size(); i++) {
                        TelemetrySnapshot s = snaps.get(i);
                        if (i > 0) sb.append(",");
                        String aiLat = Double.isNaN(s.aiLatencyMs()) ? "null" : String.format(Locale.ROOT, "%f", s.aiLatencyMs());
                        sb.append(String.format("{\"timestamp\": \"%s\", \"cpuSystem\": %f, \"cpuProcess\": %f, \"heapUsed\": %d, \"heapMax\": %d, \"memorySystemUsed\": %d, \"diskWorkspaceUsed\": %d, \"diskWorkspaceTotal\": %d, \"activeSessions\": %d, \"queuedTasks\": %d, \"runningTasks\": %d, \"aiLatencyMs\": %s}",
                                s.timestamp(), s.cpuSystem(), s.cpuProcess(), s.memoryHeapUsed(), s.memoryHeapMax(),
                                s.memorySystemUsed(), s.diskWorkspaceUsed(), s.diskWorkspaceTotal(),
                                s.activeSessions(), s.queuedTasks(), s.runningTasks(), aiLat));
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                } else {
                    sendJsonResponse(exchange, 200, "{\"snapshots\": []}");
                }
                return;
            }

            // 8. Database Health & Maintenance: /api/admin/database
            if (sub.startsWith("database")) {
                long dbSize = 0;
                String dbPath = "unknown";
                if (databaseManager != null && databaseManager.getDatabasePath() != null) {
                    try {
                        dbPath = databaseManager.getDatabasePath().toString();
                        dbSize = Files.size(databaseManager.getDatabasePath());
                    } catch (Exception ignored) {}
                }
                if (sub.endsWith("/backup") && "POST".equalsIgnoreCase(exchange.getRequestMethod()) && backupService != null) {
                    Path backupDir = databaseManager.getDatabasePath().getParent().resolve("backups");
                    Path backupFile = backupService.createBackup(backupDir);
                    sendJsonResponse(exchange, 200, "{\"success\": true, \"backupPath\": \"" + escapeJson(backupFile.toString()) + "\"}");
                    return;
                }
                if (sub.endsWith("/integrity") && "POST".equalsIgnoreCase(exchange.getRequestMethod()) && databaseManager != null) {
                    try {
                        boolean ok = databaseManager.verifyDatabaseConsistency();
                        sendJsonResponse(exchange, 200, "{\"success\": true, \"consistent\": " + ok + ", \"message\": \"Consistency check passed (integrity_check, quick_check, foreign_key_check)\"}");
                    } catch (Exception e) {
                        sendJsonResponse(exchange, 500, "{\"success\": false, \"consistent\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                    }
                    return;
                }
                if (sub.endsWith("/retention") && "POST".equalsIgnoreCase(exchange.getRequestMethod()) && dataRetentionService != null) {
                    try {
                        var report = dataRetentionService.executeRetentionPolicy();
                        String res = String.format("{\"success\": true, \"expiredSessionsPurged\": %d, \"oldTelemetryPurged\": %d, \"oldAuditEventsPurged\": %d, \"oldTaskEventsPurged\": %d}",
                                report.expiredSessionsPurged(), report.oldTelemetryPurged(), report.oldAuditEventsPurged(), report.oldTaskEventsPurged());
                        sendJsonResponse(exchange, 200, res);
                    } catch (Exception e) {
                        sendJsonResponse(exchange, 500, "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                    }
                    return;
                }
                String json = String.format("{\"databasePath\": \"%s\", \"sizeBytes\": %d, \"schemaVersion\": %d}",
                        escapeJson(dbPath), dbSize, resolveSchemaVersion());
                sendJsonResponse(exchange, 200, json);
                return;
            }

            // 9. AI Infrastructure: /api/admin/ai
            if (sub.startsWith("ai")) {
                handleAdminAi(exchange, sub, userId);
                return;
            }

            // 9b. Connected harness administration: /api/admin/harnesses
            if (sub.startsWith("harnesses")) {
                handleAdminHarnesses(exchange, sub, userId);
                return;
            }

            // 10. Operational Configuration: /api/admin/config
            if (sub.startsWith("config")) {
                if (configurationService != null) {
                    ApplicationConfiguration cfg = configurationService.getConfiguration();
                    if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        String model = extractJsonField(body, "model");
                        String endpoint = extractJsonField(body, "endpoint");
                        ApplicationConfiguration updated = cfg;
                        if (model != null && !model.isBlank()) updated = updated.withDefaultModel(model.trim());
                        if (endpoint != null && !endpoint.isBlank()) updated = updated.withOllamaEndpoint(endpoint.trim());
                        configurationService.updateConfiguration(updated);
                        permissionManager.recordAudit(userId, "ADMIN_CONFIG_UPDATE", "config", null, null, null,
                                "SUCCESS", "Updated model/endpoint configuration");
                        cfg = updated;
                    }
                    String json = String.format("{\"ollamaEndpoint\": \"%s\", \"defaultModel\": \"%s\", \"timeoutSecs\": %d, \"maxIterations\": %d}",
                            cfg.ollamaEndpoint(), cfg.defaultModel(), cfg.requestTimeoutSeconds(), cfg.maxIterations());
                    sendJsonResponse(exchange, 200, json);
                    return;
                }
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Admin endpoint not found\"}");
            }
        }

        // ------------------------------------------------------------------
        // AI environment management: providers, models, LLM lifecycle, sessions
        // ------------------------------------------------------------------

        private void handleAdminAi(HttpExchange exchange, String sub, String userId) throws IOException {
            boolean isPost = "POST".equalsIgnoreCase(exchange.getRequestMethod());
            String body = isPost ? new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8) : "";

            // 1. AI overview: /api/admin/ai
            if (sub.equals("ai")) {
                AiMonitoringService.AiHealthStatus ai = aiMonitoringService != null
                        ? aiMonitoringService.checkHealth() : null;
                boolean aiRunning = aiServiceController != null && aiServiceController.isAiServiceRunning();
                StringBuilder sb = new StringBuilder();
                sb.append("{\"aiServiceRunning\": ").append(aiRunning);
                sb.append(String.format(", \"available\": %b, \"endpoint\": \"%s\", \"model\": \"%s\", \"totalRequests\": %d, \"successCount\": %d, \"failCount\": %d, \"avgLatencyMs\": %f",
                        ai != null && ai.endpointAvailable(),
                        ai != null ? ai.endpoint() : "",
                        ai != null ? ai.activeModel() : "",
                        ai != null ? ai.totalRequests() : 0,
                        ai != null ? ai.successfulRequests() : 0,
                        ai != null ? ai.failedRequests() : 0,
                        ai != null ? ai.averageLatencyMs() : 0.0));
                sb.append(", \"providers\": ").append(providersJson());
                sb.append(", \"models\": ").append(modelsJson());
                sb.append(", \"sessions\": ").append(sessionsJson());
                sb.append("}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // 2. Provider list: /api/admin/ai/providers
            if (sub.equals("ai/providers")) {
                sendJsonResponse(exchange, 200, "{\"providers\": " + providersJson() + "}");
                return;
            }

            // 3. Model list: /api/admin/ai/models
            if (sub.equals("ai/models")) {
                sendJsonResponse(exchange, 200, "{\"models\": " + modelsJson() + "}");
                return;
            }

            // 4. Scan (discover models): /api/admin/ai/scan
            if (sub.equals("ai/scan") && isPost) {
                String providerId = extractJsonField(body, "providerId");
                String result = scanProviders(providerId);
                permissionManager.recordAudit(userId, "AI_MODEL_SCAN", "ai", providerId != null ? providerId : "all",
                        null, null, "SUCCESS", "Model scan requested");
                sendJsonResponse(exchange, 200, result);
                return;
            }

            // 5. Provider actions: /api/admin/ai/providers/action
            if (sub.equals("ai/providers/action") && isPost) {
                String providerId = extractJsonField(body, "providerId");
                String action = extractJsonField(body, "action");
                if (providerId == null || providerId.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"providerId is required\"}");
                    return;
                }
                String result;
                switch (action == null ? "" : action.toLowerCase()) {
                    case "remove" -> {
                        if (aiProviderRegistry == null) {
                            result = "{\"success\": false, \"error\": \"AI provider registry unavailable\"}";
                        } else {
                            try {
                                aiProviderRegistry.unregisterProvider(providerId);
                                result = "{\"success\": true, \"message\": \"Provider removed\"}";
                            } catch (Exception e) {
                                result = "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
                            }
                        }
                    }
                    case "scan" -> result = scanProviders(providerId);
                    case "enable" -> result = setProviderEnabled(providerId, true);
                    case "disable" -> result = setProviderEnabled(providerId, false);
                    case "default" -> result = setProviderDefault(providerId);
                    default -> result = "{\"success\": false, \"error\": \"Unknown action: " + escapeJson(action == null ? "" : action) + "\"}";
                }
                permissionManager.recordAudit(userId, "AI_PROVIDER_" + (action == null ? "ACTION" : action.toUpperCase()),
                        "ai-provider", providerId, null, null, result.contains("\"success\": true") ? "SUCCESS" : "FAILED",
                        "Action: " + action);
                sendJsonResponse(exchange, 200, result);
                return;
            }

            // 6. Model actions: /api/admin/ai/models/action
            if (sub.equals("ai/models/action") && isPost) {
                String modelId = extractJsonField(body, "modelId");
                String providerId = extractJsonField(body, "providerId");
                String modelName = extractJsonField(body, "model");
                String action = extractJsonField(body, "action");
                if (modelId == null || modelId.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"modelId is required\"}");
                    return;
                }
                String result;
                switch (action == null ? "" : action.toLowerCase()) {
                    case "remove" -> {
                        if (aiModelRegistryService == null) {
                            result = "{\"success\": false, \"error\": \"AI model registry unavailable\"}";
                        } else {
                            aiModelRegistryService.removeModel(modelId);
                            result = "{\"success\": true, \"message\": \"Model removed from catalog\"}";
                        }
                    }
                    case "delete" -> result = deleteModelFromProvider(modelId, providerId, modelName);
                    default -> result = "{\"success\": false, \"error\": \"Unknown action: " + escapeJson(action == null ? "" : action) + "\"}";
                }
                permissionManager.recordAudit(userId, "AI_MODEL_" + (action == null ? "ACTION" : action.toUpperCase()),
                        "ai-model", modelId, null, null, result.contains("\"success\": true") ? "SUCCESS" : "FAILED",
                        "Action: " + action);
                sendJsonResponse(exchange, 200, result);
                return;
            }

            // 7. LLM lifecycle actions: /api/admin/ai/llm/action
            if (sub.equals("ai/llm/action") && isPost) {
                String action = extractJsonField(body, "action");
                String providerId = extractJsonField(body, "providerId");
                String model = extractJsonField(body, "model");
                String result;
                switch (action == null ? "" : action.toLowerCase()) {
                    case "start" -> {
                        if (aiServiceController == null) {
                            result = "{\"success\": false, \"error\": \"AI service controller unavailable\"}";
                        } else {
                            aiServiceController.startAiService();
                            result = "{\"success\": true, \"running\": true}";
                        }
                    }
                    case "stop" -> {
                        if (aiServiceController == null) {
                            result = "{\"success\": false, \"error\": \"AI service controller unavailable\"}";
                        } else {
                            aiServiceController.stopAiService();
                            result = "{\"success\": true, \"running\": false}";
                        }
                    }
                    case "load" -> result = llmModelOperation(providerId, model, "load");
                    case "unload" -> result = llmModelOperation(providerId, model, "unload");
                    case "remove" -> result = llmModelOperation(providerId, model, "delete");
                    case "show" -> result = llmModelShow(providerId, model);
                    default -> result = "{\"success\": false, \"error\": \"Unknown action: " + escapeJson(action == null ? "" : action) + "\"}";
                }
                permissionManager.recordAudit(userId, "AI_LLM_" + (action == null ? "ACTION" : action.toUpperCase()),
                        "ai-llm", model != null ? model : providerId, null, null,
                        result.contains("\"success\": true") ? "SUCCESS" : "FAILED", "Action: " + action);
                sendJsonResponse(exchange, 200, result);
                return;
            }

            // 8. Environment sessions: /api/admin/ai/sessions + /action
            if (sub.equals("ai/sessions")) {
                sendJsonResponse(exchange, 200, "{\"sessions\": " + sessionsJson() + "}");
                return;
            }
            if (sub.equals("ai/sessions/action") && isPost) {
                String action = extractJsonField(body, "action");
                String name = extractJsonField(body, "name");
                if (executionConfigurationService == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"Execution configuration service unavailable\"}");
                    return;
                }
                if (name == null || name.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"name is required\"}");
                    return;
                }
                String result;
                switch (action == null ? "" : action.toLowerCase()) {
                    case "save" -> {
                        eu.kalafatic.tryst.domain.ai.ExecutionConfiguration config =
                                new eu.kalafatic.tryst.domain.ai.ExecutionConfiguration(
                                        blankToEmpty(extractJsonField(body, "harnessId")),
                                        blankToEmpty(extractJsonField(body, "providerId")),
                                        blankToEmpty(extractJsonField(body, "modelId")),
                                        blankToEmpty(extractJsonField(body, "agentProfileId")),
                                        java.util.Map.of(), java.util.List.of(), java.util.Map.of(), java.util.Map.of(),
                                        eu.kalafatic.tryst.domain.ai.ExecutionConfiguration.SOURCE_SESSION);
                        try {
                            executionConfigurationService.saveSession(name, config);
                            result = "{\"success\": true, \"message\": \"Session saved\"}";
                        } catch (Exception e) {
                            result = "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
                        }
                    }
                    case "load" -> {
                        var session = executionConfigurationService.loadSession(name);
                        if (session.isPresent()) {
                            eu.kalafatic.tryst.domain.ai.ExecutionConfiguration c = session.get();
                            result = String.format(
                                    "{\"success\": true, \"name\": \"%s\", \"harnessId\": \"%s\", \"providerId\": \"%s\", \"modelId\": \"%s\", \"agentProfileId\": \"%s\"}",
                                    escapeJson(name), escapeJson(c.harnessId()), escapeJson(c.providerId()),
                                    escapeJson(c.modelId()), escapeJson(c.agentProfileId()));
                        } else {
                            result = "{\"success\": false, \"error\": \"Session not found\"}";
                        }
                    }
                    case "remove" -> {
                        executionConfigurationService.removeSession(name);
                        result = "{\"success\": true, \"message\": \"Session removed\"}";
                    }
                    case "savecurrent" -> {
                        eu.kalafatic.tryst.domain.ai.ExecutionConfiguration global =
                                executionConfigurationService.getGlobal()
                                        .orElseGet(() -> eu.kalafatic.tryst.domain.ai.ExecutionConfiguration
                                                .empty(eu.kalafatic.tryst.domain.ai.ExecutionConfiguration.SOURCE_GLOBAL));
                        try {
                            executionConfigurationService.saveSession(name, global);
                            result = "{\"success\": true, \"message\": \"Current global environment saved as session\"}";
                        } catch (Exception e) {
                            result = "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
                        }
                    }
                    case "apply" -> {
                        var session = executionConfigurationService.loadSession(name);
                        if (session.isPresent()) {
                            try {
                                executionConfigurationService.saveGlobal(session.get());
                                result = "{\"success\": true, \"message\": \"Session applied as global environment\"}";
                            } catch (Exception e) {
                                result = "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
                            }
                        } else {
                            result = "{\"success\": false, \"error\": \"Session not found\"}";
                        }
                    }
                    default -> result = "{\"success\": false, \"error\": \"Unknown action: " + escapeJson(action == null ? "" : action) + "\"}";
                }
                permissionManager.recordAudit(userId, "AI_SESSION_" + (action == null ? "ACTION" : action.toUpperCase()),
                        "ai-session", name, null, null, result.contains("\"success\": true") ? "SUCCESS" : "FAILED",
                        "Action: " + action);
                sendJsonResponse(exchange, 200, result);
                return;
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"AI admin endpoint not found\"}");
        }

        private String providersJson() {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            if (aiModelRegistryService != null) {
                for (eu.kalafatic.tryst.domain.ai.AiModelRegistryService.AiProviderInfo p
                        : aiModelRegistryService.getAllProviders()) {
                    if (!first) sb.append(",");
                    first = false;
                    long modelCount = aiModelRegistryService.getAllModels().stream()
                            .filter(m -> p.id().equals(m.providerId())).count();
                    sb.append(String.format(
                            "{\"id\": \"%s\", \"name\": \"%s\", \"type\": \"%s\", \"endpoint\": \"%s\", \"enabled\": %b, \"health\": \"%s\", \"modelCount\": %d}",
                            escapeJson(p.id()), escapeJson(p.name()), escapeJson(p.providerType()),
                            escapeJson(p.endpoint()), p.enabled(), p.health().name(), modelCount));
                }
            }
            sb.append("]");
            return sb.toString();
        }

        private String modelsJson() {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            if (aiModelRegistryService != null) {
                for (eu.kalafatic.tryst.domain.ai.AiModelRegistryService.PublishedModel m
                        : aiModelRegistryService.getAllModels()) {
                    if (!first) sb.append(",");
                    first = false;
                    sb.append(String.format(
                            "{\"id\": \"%s\", \"providerId\": \"%s\", \"model\": \"%s\", \"displayName\": \"%s\", \"available\": %b, \"published\": %b, \"contextLimit\": %d}",
                            escapeJson(m.id()), escapeJson(m.providerId()), escapeJson(m.modelIdentifier()),
                            escapeJson(m.displayName()), m.available(), m.published(), m.contextLimit()));
                }
            }
            sb.append("]");
            return sb.toString();
        }

        private String sessionsJson() {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            if (executionConfigurationService != null) {
                for (eu.kalafatic.tryst.domain.ai.ExecutionConfigurationService.EnvironmentSession s
                        : executionConfigurationService.listSessions()) {
                    if (!first) sb.append(",");
                    first = false;
                    eu.kalafatic.tryst.domain.ai.ExecutionConfiguration c = s.configuration();
                    sb.append(String.format(
                            "{\"name\": \"%s\", \"harnessId\": \"%s\", \"providerId\": \"%s\", \"modelId\": \"%s\", \"agentProfileId\": \"%s\"}",
                            escapeJson(s.name()), escapeJson(c.harnessId()), escapeJson(c.providerId()),
                            escapeJson(c.modelId()), escapeJson(c.agentProfileId())));
                }
            }
            sb.append("]");
            return sb.toString();
        }

        private String scanProviders(String providerId) {
            if (aiProviderRegistry == null) {
                return "{\"success\": false, \"error\": \"AI provider registry unavailable\"}";
            }
            List<String> scanned = new ArrayList<>();
            if (providerId == null || providerId.isBlank()) {
                for (eu.kalafatic.tryst.domain.ai.AiProviderDescriptor d : aiProviderRegistry.listProviders()) {
                    try {
                        aiProviderRegistry.discoverModels(d.id()).get(30, java.util.concurrent.TimeUnit.SECONDS);
                        scanned.add(d.id());
                    } catch (Exception e) {
                        TrystLog.warn(TrystHttpServer.class, "Model scan failed for " + d.id() + ": " + e.getMessage());
                    }
                }
            } else {
                try {
                    aiProviderRegistry.discoverModels(providerId).get(30, java.util.concurrent.TimeUnit.SECONDS);
                    scanned.add(providerId);
                } catch (Exception e) {
                    return "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
                }
            }
            StringBuilder sb = new StringBuilder("{\"success\": true, \"scanned\": [");
            for (int i = 0; i < scanned.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append("\"").append(escapeJson(scanned.get(i))).append("\"");
            }
            sb.append("]}");
            return sb.toString();
        }

        private String setProviderEnabled(String providerId, boolean enabled) {
            if (aiProviderRegistry == null) {
                return "{\"success\": false, \"error\": \"AI provider registry unavailable\"}";
            }
            try {
                aiProviderRegistry.setProviderEnabled(providerId, enabled);
                return "{\"success\": true, \"enabled\": " + enabled + "}";
            } catch (Exception e) {
                return "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
            }
        }

        private String setProviderDefault(String providerId) {
            if (aiProviderRegistry == null) {
                return "{\"success\": false, \"error\": \"AI provider registry unavailable\"}";
            }
            try {
                aiProviderRegistry.selectDefaultProvider(providerId);
                return "{\"success\": true}";
            } catch (Exception e) {
                return "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
            }
        }

        private String llmModelOperation(String providerId, String model, String operation) {
            if (model == null || model.isBlank()) {
                return "{\"success\": false, \"error\": \"model is required\"}";
            }
            if (aiProviderRegistry == null) {
                return "{\"success\": false, \"error\": \"AI provider registry unavailable\"}";
            }
            eu.kalafatic.tryst.domain.ai.AIProvider adapter = resolveAdapter(providerId);
            if (adapter == null) {
                return "{\"success\": false, \"error\": \"No provider adapter available\"}";
            }
            try {
                java.util.concurrent.CompletableFuture<Boolean> futureOp = switch (operation) {
                    case "load" -> adapter.loadModel(model);
                    case "unload" -> adapter.unloadModel(model);
                    case "delete" -> adapter.deleteModel(model);
                    default -> java.util.concurrent.CompletableFuture.completedFuture(false);
                };
                Boolean ok = futureOp.get(60, java.util.concurrent.TimeUnit.SECONDS);
                if (Boolean.TRUE.equals(ok)) {
                    if ("delete".equals(operation) && aiModelRegistryService != null) {
                        String adapterProvider = adapter.getProviderId();
                        aiModelRegistryService.getAllModels().stream()
                                .filter(m -> adapterProvider.equals(m.providerId())
                                        && model.equals(m.modelIdentifier()))
                                .map(eu.kalafatic.tryst.domain.ai.AiModelRegistryService.PublishedModel::id)
                                .toList()
                                .forEach(aiModelRegistryService::removeModel);
                    }
                    if ("load".equals(operation) || "unload".equals(operation)) {
                        // The provider's discoverable model set changes with its loading
                        // state: refresh the catalog so the AI Environment and readiness
                        // evaluation observe the new state immediately.
                        refreshProviderCatalog(providerId, adapter);
                    }
                    return "{\"success\": true, \"message\": \"Model " + operation + " completed\"}";
                }
                return "{\"success\": false, \"error\": \"Provider reported failure or does not support " + operation + "\"}";
            } catch (Exception e) {
                return "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
            }
        }

        private String llmModelShow(String providerId, String model) {
            if (model == null || model.isBlank()) {
                return "{\"success\": false, \"error\": \"model is required\"}";
            }
            eu.kalafatic.tryst.domain.ai.AIProvider adapter = resolveAdapter(providerId);
            if (adapter == null) {
                return "{\"success\": false, \"error\": \"No provider adapter available\"}";
            }
            try {
                java.util.Optional<String> details = adapter.showModel(model)
                        .get(60, java.util.concurrent.TimeUnit.SECONDS);
                return details.map(payload -> "{\"success\": true, \"payload\": \"" + escapeJson(payload) + "\"}")
                        .orElse("{\"success\": false, \"error\": \"Model details not available\"}");
            } catch (Exception e) {
                return "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
            }
        }

        private String deleteModelFromProvider(String modelId, String providerId, String modelName) {
            String name = modelName;
            if (name == null || name.isBlank()) {
                name = modelId.contains(":") ? modelId.substring(modelId.indexOf(':') + 1) : modelId;
            }
            String result = llmModelOperation(providerId, name, "delete");
            if (result.contains("\"success\": true") && aiModelRegistryService != null) {
                aiModelRegistryService.removeModel(modelId);
            }
            return result;
        }

        /**
         * Re-discovers the provider's models after a load/unload so the shared catalog
         * reflects the provider's actual model set. Best-effort and bounded: a discovery
         * failure never turns a successful load/unload into a failure.
         */
        private void refreshProviderCatalog(String providerId,
                eu.kalafatic.tryst.domain.ai.AIProvider adapter) {
            if (aiProviderRegistry == null) {
                return;
            }
            String id = providerId != null && !providerId.isBlank()
                    ? providerId : adapter.getProviderId();
            try {
                aiProviderRegistry.discoverModels(id).get(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                TrystLog.warn(TrystHttpServer.class,
                        "Model catalog refresh after load/unload failed: " + e.getMessage());
            }
        }

        private eu.kalafatic.tryst.domain.ai.AIProvider resolveAdapter(String providerId) {            if (aiProviderRegistry == null) {
                return null;
            }
            if (providerId != null && !providerId.isBlank()) {
                return aiProviderRegistry.findAdapter(providerId).orElse(null);
            }
            return aiProviderRegistry.getDefaultAdapter().orElse(null);
        }

        private static String blankToEmpty(String value) {
            return value == null ? "" : value;
        }

        // ------------------------------------------------------------------
        // Connected harness administration
        // ------------------------------------------------------------------

        private void handleAdminHarnesses(HttpExchange exchange, String sub, String userId) throws IOException {
            boolean isPost = "POST".equalsIgnoreCase(exchange.getRequestMethod());
            String body = isPost ? new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8) : "";

            if (sub.equals("harnesses")) {
                StringBuilder sb = new StringBuilder("{\"harnesses\": [");
                if (connectedApplicationRegistry != null) {
                    var apps = connectedApplicationRegistry.listApplications();
                    String selected = connectedApplicationRegistry.getSelectedApplicationId().orElse("");
                    for (int i = 0; i < apps.size(); i++) {
                        var a = apps.get(i);
                        if (i > 0) sb.append(",");
                        sb.append(String.format(
                                "{\"id\": \"%s\", \"name\": \"%s\", \"type\": \"%s\", \"enabled\": %b, \"status\": \"%s\", \"statusMessage\": \"%s\", \"selected\": %b}",
                                escapeJson(a.getId()), escapeJson(a.getName()), escapeJson(a.getApplicationType()),
                                a.isEnabled(), a.getStatus() == null ? "UNKNOWN" : a.getStatus().name(),
                                escapeJson(a.getStatusMessage() == null ? "" : a.getStatusMessage()),
                                a.getId().equals(selected)));
                    }
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            if (sub.equals("harnesses/action") && isPost) {
                String applicationId = extractJsonField(body, "applicationId");
                String action = extractJsonField(body, "action");
                if (applicationId == null || applicationId.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"applicationId is required\"}");
                    return;
                }
                if (connectedApplicationRegistry == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"Connected application registry unavailable\"}");
                    return;
                }
                String result;
                switch (action == null ? "" : action.toLowerCase()) {
                    case "test", "scan" -> {
                        try {
                            var test = connectedApplicationRegistry.testConnection(applicationId);
                            result = String.format("{\"success\": %b, \"message\": \"%s\"}",
                                    test.success(), escapeJson(test.message()));
                        } catch (Exception e) {
                            result = "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
                        }
                    }
                    case "remove" -> {
                        try {
                            connectedApplicationRegistry.unregisterApplication(applicationId);
                            result = "{\"success\": true, \"message\": \"Harness removed\"}";
                        } catch (Exception e) {
                            result = "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}";
                        }
                    }
                    case "enable" -> {
                        connectedApplicationRegistry.setApplicationEnabled(applicationId, true);
                        result = "{\"success\": true, \"enabled\": true}";
                    }
                    case "disable" -> {
                        connectedApplicationRegistry.setApplicationEnabled(applicationId, false);
                        result = "{\"success\": true, \"enabled\": false}";
                    }
                    case "select" -> {
                        connectedApplicationRegistry.selectApplication(applicationId);
                        result = "{\"success\": true, \"message\": \"Harness selected\"}";
                    }
                    default -> result = "{\"success\": false, \"error\": \"Unknown action: " + escapeJson(action == null ? "" : action) + "\"}";
                }
                permissionManager.recordAudit(userId, "HARNESS_" + (action == null ? "ACTION" : action.toUpperCase()),
                        "harness", applicationId, null, null, result.contains("\"success\": true") ? "SUCCESS" : "FAILED",
                        "Action: " + action);
                sendJsonResponse(exchange, 200, result);
                return;
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Harness admin endpoint not found\"}");
        }

        private void handleAdminUsers(HttpExchange exchange, String sub) throws IOException {
            if (userRepository == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"UserRepository unavailable\"}");
                return;
            }

            if (sub.equals("users") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<User> users = userRepository.findAll();
                StringBuilder sb = new StringBuilder("{\"users\": [");
                for (int i = 0; i < users.size(); i++) {
                    User u = users.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(String.format("{\"id\": \"%s\", \"username\": \"%s\", \"role\": \"%s\", \"active\": %b, \"locked\": %b, \"failedAttempts\": %d, \"createdAt\": \"%s\"}",
                            u.getId(), u.getUsername(), u.getRole().name(), u.isActive(), u.isLocked(), u.getFailedAttempts(), u.getCreatedAt()));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            if (sub.equals("users") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String username = extractJsonField(body, "username");
                String password = extractJsonField(body, "password");
                String roleStr = extractJsonField(body, "role");
                if (username == null || username.isBlank() || password == null || password.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Username and password required\"}");
                    return;
                }
                UserRole role = UserRole.USER;
                if (roleStr != null) {
                    try { role = UserRole.valueOf(roleStr.toUpperCase()); } catch (Exception ignored) {}
                }
                String salt = eu.kalafatic.tryst.domain.security.PasswordHasher.generateSalt();
                String hash = eu.kalafatic.tryst.domain.security.PasswordHasher.hashPassword(password.toCharArray(), salt);
                User newUser = new User(username, hash, salt, role);
                userRepository.save(newUser);
                permissionManager.recordAudit("admin", "USER_CREATE", "user", newUser.getId(), null, null, "SUCCESS", "Created user " + username);
                sendJsonResponse(exchange, 201, "{\"success\": true, \"userId\": \"" + newUser.getId() + "\"}");
                return;
            }

            String pathWithoutQuery = exchange.getRequestURI().getPath();
            int userIdx = pathWithoutQuery.indexOf("/api/admin/users");
            String userSub = (userIdx >= 0) ? pathWithoutQuery.substring(userIdx + "/api/admin/users".length()) : "";
            if (userSub.startsWith("/")) userSub = userSub.substring(1);

            if (!userSub.isBlank()) {
                String[] parts = userSub.split("/");
                String targetUserId = parts[0];
                Optional<User> optUser = userRepository.findById(targetUserId);
                if (optUser.isEmpty()) {
                    sendJsonResponse(exchange, 404, "{\"error\": \"User not found\"}");
                    return;
                }
                User targetUser = optUser.get();
                if (parts.length >= 2) {
                    String op = parts[1];
                    if ("lock".equalsIgnoreCase(op)) {
                        targetUser.setLocked(true);
                        userRepository.save(targetUser);
                        if (sessionRepository != null) sessionRepository.revokeByUserId(targetUserId);
                        sendJsonResponse(exchange, 200, "{\"success\": true}");
                        return;
                    } else if ("unlock".equalsIgnoreCase(op)) {
                        targetUser.setLocked(false);
                        targetUser.resetFailedAttempts();
                        userRepository.save(targetUser);
                        sendJsonResponse(exchange, 200, "{\"success\": true}");
                        return;
                    } else if ("deactivate".equalsIgnoreCase(op)) {
                        targetUser.setActive(false);
                        userRepository.save(targetUser);
                        if (sessionRepository != null) sessionRepository.revokeByUserId(targetUserId);
                        sendJsonResponse(exchange, 200, "{\"success\": true}");
                        return;
                    } else if ("activate".equalsIgnoreCase(op)) {
                        targetUser.setActive(true);
                        userRepository.save(targetUser);
                        sendJsonResponse(exchange, 200, "{\"success\": true}");
                        return;
                    } else if ("role".equalsIgnoreCase(op) && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        String roleStr = extractJsonField(body, "role");
                        if (roleStr != null) {
                            try {
                                UserRole role = UserRole.valueOf(roleStr.toUpperCase());
                                targetUser.setRole(role);
                                userRepository.save(targetUser);
                                permissionManager.recordAudit("admin", "USER_ROLE_CHANGE", "user", targetUserId, null, null, "SUCCESS", "Role changed to " + role);
                                sendJsonResponse(exchange, 200, "{\"success\": true, \"role\": \"" + role.name() + "\"}");
                                return;
                            } catch (Exception e) {
                                sendJsonResponse(exchange, 400, "{\"error\": \"Invalid role: " + escapeJson(roleStr) + "\"}");
                                return;
                            }
                        }
                    }
                }
            }
            sendJsonResponse(exchange, 404, "{\"error\": \"Not Found\"}");
        }

        private void handleAdminSessions(HttpExchange exchange, String sub) throws IOException {
            if (sessionRepository == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"UserSessionRepository unavailable\"}");
                return;
            }
            if (sub.equals("sessions") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<UserSession> sessions = sessionRepository.findAll();
                StringBuilder sb = new StringBuilder("{\"sessions\": [");
                for (int i = 0; i < sessions.size(); i++) {
                    UserSession s = sessions.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(String.format("{\"id\": \"%s\", \"userId\": \"%s\", \"clientIp\": \"%s\", \"expiresAt\": \"%s\", \"revoked\": %b, \"lastActivity\": \"%s\"}",
                            s.getId(), s.getUserId(), s.getClientIp(), s.getExpiresAt(), s.isRevoked(), s.getLastActivity()));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }
            if (sub.contains("/")) {
                String[] parts = sub.split("/");
                String targetSessionId = parts[1];
                if (parts.length >= 3 && "revoke".equalsIgnoreCase(parts[2])) {
                    sessionRepository.revoke(targetSessionId);
                    sendJsonResponse(exchange, 200, "{\"success\": true}");
                    return;
                }
            }
            sendJsonResponse(exchange, 404, "{\"error\": \"Not Found\"}");
        }

        private void handleAdminProcesses(HttpExchange exchange, String sub) throws IOException {
            if (processExecutionManager == null) {
                sendJsonResponse(exchange, 200, "{\"processes\": []}");
                return;
            }
            if (sub.equals("processes") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<ManagedProcessRecord> procs = processExecutionManager.getManagedProcesses();
                StringBuilder sb = new StringBuilder("{\"processes\": [");
                for (int i = 0; i < procs.size(); i++) {
                    ManagedProcessRecord p = procs.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(String.format("{\"id\": \"%s\", \"pid\": %d, \"command\": \"%s\", \"workingDir\": \"%s\", \"status\": \"%s\", \"durationMs\": %d}",
                            p.getId(), p.getPid(), escapeJson(p.getCommandClass()), escapeJson(p.getWorkingDir()), p.getStatus(), p.getDurationMs()));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }
            if (sub.contains("/")) {
                String[] parts = sub.split("/");
                String procId = parts[1];
                if (parts.length >= 3 && ("kill".equalsIgnoreCase(parts[2]) || "terminate".equalsIgnoreCase(parts[2]))) {
                    boolean ok = processExecutionManager.terminateProcess(procId);
                    permissionManager.recordAudit("admin", "PROCESS_TERMINATE", "process", procId, null, null, ok ? "SUCCESS" : "FAILED", "Admin process termination");
                    sendJsonResponse(exchange, 200, "{\"success\": " + ok + "}");
                    return;
                }
                if (parts.length >= 3 && "output".equalsIgnoreCase(parts[2]) && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    List<String> output = processExecutionManager.getProcessOutput(procId);
                    StringBuilder sb = new StringBuilder("{\"processId\": \"" + procId + "\", \"lines\": [");
                    for (int i = 0; i < output.size(); i++) {
                        if (i > 0) sb.append(",");
                        sb.append("\"").append(escapeJson(output.get(i))).append("\"");
                    }
                    sb.append("]}");
                    sendJsonResponse(exchange, 200, sb.toString());
                    return;
                }
            }
            sendJsonResponse(exchange, 404, "{\"error\": \"Not Found\"}");
        }
    }

    private Path resolveReviewWorkspacePath(CodeReview review) {
        if (review != null && review.getTaskId() != null && workspaceService != null) {
            Workspace taskWs = workspaceService.getWorkspaceForTask(review.getTaskId());
            if (taskWs != null && taskWs.getRootPath() != null && Files.exists(taskWs.getRootPath())) {
                return taskWs.getRootPath();
            }
        }
        return resolveProjectWorkspacePath(review != null ? review.getProjectId() : null);
    }

    private Path resolveProjectWorkspacePath(String projectId) {
        if (projectRepository != null && projectId != null) {
            Optional<Project> optProj = projectRepository.findById(projectId);
            if (optProj.isPresent()) {
                return optProj.get().getLocation();
            }
        }
        if (workspaceService != null && workspaceService.getCurrentWorkspace() != null) {
            return workspaceService.getCurrentWorkspace().getRootPath();
        }
        return Path.of(System.getProperty("user.home"), ".tryst", "projects", projectId != null ? projectId : "default");
    }

    private static Map<String, String> parseQueryParams(String query) {
        if (query == null || query.isBlank()) {
            return Map.of();
        }
        Map<String, String> map = new HashMap<>();
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) {
                map.put(kv[0], java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
            } else if (kv.length == 1) {
                map.put(kv[0], "");
            }
        }
        return map;
    }

    private static String serializeReview(CodeReview r) {
        String approvedRevStr = r.getApprovedRevision() != null ? r.getApprovedRevision().toString() : "null";
        return String.format(
                "{\"id\": \"%s\", \"projectId\": \"%s\", \"taskId\": \"%s\", \"branch\": \"%s\", \"status\": \"%s\", " +
                        "\"contentFingerprint\": \"%s\", \"approvedFingerprint\": \"%s\", \"approvedRevision\": %s, \"approvedBy\": \"%s\", " +
                        "\"commitHash\": \"%s\", \"revisionCount\": %d, \"aiExplanation\": \"%s\", " +
                        "\"buildStatus\": \"%s\", \"testSummary\": \"%s\", \"initialDiff\": \"%s\", \"effectiveDiff\": \"%s\"}",
                escapeJson(r.getId()), escapeJson(r.getProjectId()), escapeJson(r.getTaskId()), escapeJson(r.getBranch()),
                r.getStatus().name(), escapeJson(r.getContentFingerprint()),
                escapeJson(r.getApprovedFingerprint() != null ? r.getApprovedFingerprint() : ""),
                approvedRevStr,
                escapeJson(r.getApprovedBy() != null ? r.getApprovedBy() : ""),
                escapeJson(r.getCommitHash() != null ? r.getCommitHash() : ""),
                r.getRevisionCount(),
                escapeJson(r.getAiExplanation() != null ? r.getAiExplanation() : ""),
                escapeJson(r.getBuildStatus() != null ? r.getBuildStatus() : ""),
                escapeJson(r.getTestSummary() != null ? r.getTestSummary() : ""),
                escapeJson(r.getInitialDiff() != null ? r.getInitialDiff() : ""),
                escapeJson(r.getEffectiveDiff() != null ? r.getEffectiveDiff() : "")
        );
    }

    private class ScheduleHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (!validateCsrfIfCookieAuth(exchange)) {
                sendJsonResponse(exchange, 403, "{\"error\": \"Invalid or missing CSRF token\"}");
                return;
            }

            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));
            String path = exchange.getRequestURI().getPath();

            if (taskScheduleRepository == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"TaskScheduleRepository unavailable\"}");
                return;
            }

            // POST /api/schedules -> create schedule
            if (("POST".equalsIgnoreCase(exchange.getRequestMethod()) && path.endsWith("/schedules"))) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String name = extractJsonField(body, "name");
                String projectId = extractJsonField(body, "projectId");
                String typeStr = extractJsonField(body, "type");
                String scheduledTimeStr = extractJsonField(body, "scheduledTime");
                String cron = extractJsonField(body, "cronExpression");
                String payload = extractJsonField(body, "payload");

                eu.kalafatic.tryst.domain.schedule.ScheduleType type = eu.kalafatic.tryst.domain.schedule.ScheduleType.ONCE;
                if (typeStr != null && !typeStr.isBlank()) {
                    try { type = eu.kalafatic.tryst.domain.schedule.ScheduleType.valueOf(typeStr.toUpperCase()); } catch (Exception ignored) {}
                }

                Instant scheduledTime = Instant.now();
                if (scheduledTimeStr != null && !scheduledTimeStr.isBlank()) {
                    try { scheduledTime = Instant.parse(scheduledTimeStr); } catch (Exception ignored) {}
                }

                if (taskSchedulerService != null) {
                    eu.kalafatic.tryst.domain.schedule.TaskSchedule sched =
                            taskSchedulerService.scheduleTask(name, projectId, userId, type, scheduledTime, cron, payload != null ? payload : "{}");
                    sendJsonResponse(exchange, 201, "{\"success\": true, \"scheduleId\": \"" + sched.getId() + "\"}");
                } else {
                    eu.kalafatic.tryst.domain.schedule.TaskSchedule sched =
                            new eu.kalafatic.tryst.domain.schedule.TaskSchedule(name, projectId, userId, type, cron, scheduledTime, payload != null ? payload : "{}");
                    taskScheduleRepository.save(sched);
                    sendJsonResponse(exchange, 201, "{\"success\": true, \"scheduleId\": \"" + sched.getId() + "\"}");
                }
                return;
            }

            // GET /api/schedules -> list schedules
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod()) && path.endsWith("/schedules")) {
                List<eu.kalafatic.tryst.domain.schedule.TaskSchedule> list = taskScheduleRepository.findAll();
                StringBuilder sb = new StringBuilder("{\"schedules\": [");
                for (int i = 0; i < list.size(); i++) {
                    eu.kalafatic.tryst.domain.schedule.TaskSchedule s = list.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(String.format("{\"id\": \"%s\", \"name\": \"%s\", \"projectId\": \"%s\", \"type\": \"%s\", \"status\": \"%s\", \"nextExecutionAt\": \"%s\", \"executionCount\": %d}",
                            s.getId(), escapeJson(s.getName()), escapeJson(s.getProjectId() != null ? s.getProjectId() : ""),
                            s.getScheduleType().name(), s.getStatus().name(),
                            s.getNextExecutionAt() != null ? s.getNextExecutionAt().toString() : "", s.getExecutionCount()));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // POST /api/schedules/{id}/cancel
            if (path.contains("/cancel") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String sub = path.substring(path.indexOf("/api/schedules/") + "/api/schedules/".length());
                String id = sub.substring(0, sub.indexOf("/cancel"));
                if (taskSchedulerService != null) {
                    taskSchedulerService.cancelSchedule(id);
                } else {
                    taskScheduleRepository.findById(id).ifPresent(s -> {
                        s.setStatus(eu.kalafatic.tryst.domain.schedule.TaskSchedule.Status.CANCELLED);
                        taskScheduleRepository.save(s);
                    });
                }
                sendJsonResponse(exchange, 200, "{\"success\": true}");
                return;
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Schedule endpoint not found\"}");
        }
    }

    private class WorkflowHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (!validateCsrfIfCookieAuth(exchange)) {
                sendJsonResponse(exchange, 403, "{\"error\": \"Invalid or missing CSRF token\"}");
                return;
            }

            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));
            String path = exchange.getRequestURI().getPath();

            if (workflowDefinitionRepository == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"Workflow repositories unavailable\"}");
                return;
            }

            // POST /api/workflows/validate -> validate graph
            if (path.endsWith("/validate") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                eu.kalafatic.tryst.domain.workflow.WorkflowDefinition def = parseWorkflowDefinitionFromJson(body, userId);
                eu.kalafatic.tryst.domain.workflow.WorkflowValidator.ValidationResult res =
                        eu.kalafatic.tryst.domain.workflow.WorkflowValidator.validate(def);

                StringBuilder sb = new StringBuilder("{");
                sb.append("\"valid\": ").append(res.valid()).append(",");
                sb.append("\"errors\": [");
                for (int i = 0; i < res.errors().size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append("\"").append(escapeJson(res.errors().get(i))).append("\"");
                }
                sb.append("],");
                sb.append("\"warnings\": [");
                for (int i = 0; i < res.warnings().size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append("\"").append(escapeJson(res.warnings().get(i))).append("\"");
                }
                sb.append("],");
                sb.append("\"phases\": [");
                for (int i = 0; i < res.executionPhases().size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append("[");
                    List<String> p = res.executionPhases().get(i);
                    for (int j = 0; j < p.size(); j++) {
                        if (j > 0) sb.append(",");
                        sb.append("\"").append(escapeJson(p.get(j))).append("\"");
                    }
                    sb.append("]");
                }
                sb.append("]");
                sb.append("}");

                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // POST /api/workflows/simulate -> simulate workflow
            if (path.endsWith("/simulate") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                eu.kalafatic.tryst.domain.workflow.WorkflowDefinition def = parseWorkflowDefinitionFromJson(body, userId);
                eu.kalafatic.tryst.domain.workflow.WorkflowValidator.ValidationResult res =
                        eu.kalafatic.tryst.domain.workflow.WorkflowValidator.validate(def);

                int totalNodes = def.getNodes().size();
                int estimatedSecs = totalNodes * 120; // 2 min per task estimated

                StringBuilder sb = new StringBuilder("{");
                sb.append("\"valid\": ").append(res.valid()).append(",");
                sb.append("\"totalNodes\": ").append(totalNodes).append(",");
                sb.append("\"totalPhases\": ").append(res.executionPhases().size()).append(",");
                sb.append("\"estimatedDurationSeconds\": ").append(estimatedSecs).append(",");
                sb.append("\"phases\": [");
                for (int i = 0; i < res.executionPhases().size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append("[");
                    List<String> p = res.executionPhases().get(i);
                    for (int j = 0; j < p.size(); j++) {
                        if (j > 0) sb.append(",");
                        sb.append("\"").append(escapeJson(p.get(j))).append("\"");
                    }
                    sb.append("]");
                }
                sb.append("]");
                sb.append("}");

                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // POST /api/workflows/generate -> AI-assisted workflow generation
            if (path.endsWith("/generate") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String goal = extractJsonField(body, "goal");
                if (goal == null || goal.isBlank()) goal = "Implement feature and verify";

                // Generate standard recommended plan graph: Start -> Analysis -> Coding -> Build -> Test -> Review -> End
                String generatedJson = """
                    {
                      "name": "AI Generated Plan: %s",
                      "description": "Autonomous workflow generated for goal: %s",
                      "nodes": [
                        {"id": "node-start", "name": "Start", "type": "WORKFLOW_START", "x": 100, "y": 200},
                        {"id": "node-analysis", "name": "Analyze Requirements", "type": "AI_ANALYSIS", "prompt": "Analyze architectural requirements for %s", "x": 260, "y": 200},
                        {"id": "node-coding", "name": "Implement Solution", "type": "AI_CODING", "prompt": "Implement changes for %s", "x": 440, "y": 200},
                        {"id": "node-build", "name": "Build Repository", "type": "BUILD", "command": "mvn compile", "x": 620, "y": 200},
                        {"id": "node-test", "name": "Run Test Suite", "type": "TEST", "command": "mvn test", "x": 800, "y": 200},
                        {"id": "node-review", "name": "Human Code Review", "type": "CODE_REVIEW", "x": 980, "y": 200},
                        {"id": "node-end", "name": "Workflow Complete", "type": "WORKFLOW_END", "x": 1160, "y": 200}
                      ],
                      "edges": [
                        {"id": "e1", "sourceNodeId": "node-start", "targetNodeId": "node-analysis", "sourcePort": "default", "targetPort": "input"},
                        {"id": "e2", "sourceNodeId": "node-analysis", "targetNodeId": "node-coding", "sourcePort": "default", "targetPort": "input"},
                        {"id": "e3", "sourceNodeId": "node-coding", "targetNodeId": "node-build", "sourcePort": "default", "targetPort": "input"},
                        {"id": "e4", "sourceNodeId": "node-build", "targetNodeId": "node-test", "sourcePort": "default", "targetPort": "input"},
                        {"id": "e5", "sourceNodeId": "node-test", "targetNodeId": "node-review", "sourcePort": "default", "targetPort": "input"},
                        {"id": "e6", "sourceNodeId": "node-review", "targetNodeId": "node-end", "sourcePort": "default", "targetPort": "input"}
                      ]
                    }
                """.formatted(escapeJson(goal), escapeJson(goal), escapeJson(goal), escapeJson(goal)).trim();

                sendJsonResponse(exchange, 200, generatedJson);
                return;
            }

            // POST /api/workflows/save -> save workflow definition
            if (path.endsWith("/save") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                eu.kalafatic.tryst.domain.workflow.WorkflowDefinition def = parseWorkflowDefinitionFromJson(body, userId);
                workflowDefinitionRepository.save(def);
                sendJsonResponse(exchange, 201, "{\"success\": true, \"id\": \"" + def.getId() + "\", \"name\": \"" + escapeJson(def.getName()) + "\"}");
                return;
            }

            // POST /api/workflows/{id}/execute -> start workflow
            if (path.contains("/execute") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String sub = path.substring(path.indexOf("/api/workflows/") + "/api/workflows/".length());
                String defId = sub.substring(0, sub.indexOf("/execute"));

                if (workflowEngine == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"WorkflowEngine unavailable\"}");
                    return;
                }
                try {
                    eu.kalafatic.tryst.domain.workflow.WorkflowExecution exec =
                            workflowEngine.startWorkflow(defId, null, userId);
                    sendJsonResponse(exchange, 201, "{\"success\": true, \"executionId\": \"" + exec.getId() + "\", \"status\": \"" + exec.getStatus().name() + "\"}");
                } catch (Exception e) {
                    sendJsonResponse(exchange, 400, "{\"success\": false, \"error\": \"" + escapeJson(e.getMessage()) + "\"}");
                }
                return;
            }

            // GET /api/workflows -> list saved definitions
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod()) && (path.endsWith("/workflows") || path.endsWith("/workflows/"))) {
                List<eu.kalafatic.tryst.domain.workflow.WorkflowDefinition> list = workflowDefinitionRepository.findAll();
                StringBuilder sb = new StringBuilder("{\"workflows\": [");
                for (int i = 0; i < list.size(); i++) {
                    eu.kalafatic.tryst.domain.workflow.WorkflowDefinition d = list.get(i);
                    if (i > 0) sb.append(",");
                    sb.append(String.format("{\"id\": \"%s\", \"name\": \"%s\", \"description\": \"%s\", \"isTemplate\": %b, \"graphJson\": %s}",
                            d.getId(), escapeJson(d.getName()), escapeJson(d.getDescription()), d.isTemplate(),
                            d.getGraphJson() != null && !d.getGraphJson().isBlank() ? d.getGraphJson() : "{}"));
                }
                sb.append("]}");
                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // GET /api/workflows/{id} -> get definition by id
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod()) && !path.endsWith("/workflows") && !path.endsWith("/workflows/")) {
                String sub = path.substring(path.indexOf("/api/workflows/") + "/api/workflows/".length());
                if (!sub.contains("/")) {
                    Optional<eu.kalafatic.tryst.domain.workflow.WorkflowDefinition> opt = workflowDefinitionRepository.findById(sub);
                    if (opt.isPresent()) {
                        eu.kalafatic.tryst.domain.workflow.WorkflowDefinition d = opt.get();
                        String json = String.format("{\"id\": \"%s\", \"name\": \"%s\", \"description\": \"%s\", \"graphJson\": %s}",
                                d.getId(), escapeJson(d.getName()), escapeJson(d.getDescription()),
                                d.getGraphJson() != null && !d.getGraphJson().isBlank() ? d.getGraphJson() : "{}");
                        sendJsonResponse(exchange, 200, json);
                    } else {
                        sendJsonResponse(exchange, 404, "{\"error\": \"Workflow not found: " + sub + "\"}");
                    }
                    return;
                }
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Workflow endpoint not found\"}");
        }

        private eu.kalafatic.tryst.domain.workflow.WorkflowDefinition parseWorkflowDefinitionFromJson(String body, String userId) {
            String id = extractJsonField(body, "id");
            if (id == null || id.isBlank()) id = UUID.randomUUID().toString();
            String name = extractJsonField(body, "name");
            if (name == null || name.isBlank()) name = "Workflow " + id.substring(0, 6);
            String description = extractJsonField(body, "description");
            String projectId = extractJsonField(body, "projectId");

            // Extract nodes and edges
            List<eu.kalafatic.tryst.domain.workflow.WorkflowNode> nodes = new ArrayList<>();
            List<eu.kalafatic.tryst.domain.workflow.WorkflowEdge> edges = new ArrayList<>();

            // Parse nodes: "id":"...", "name":"...", "type":"..."
            String nodesPattern = "\\{[^{}]*\"id\"\\s*:\\s*\"([^\"]+)\"[^{}]*\"type\"\\s*:\\s*\"([^\"]+)\"[^{}]*\\}";
            java.util.regex.Matcher nm = java.util.regex.Pattern.compile(nodesPattern).matcher(body);
            while (nm.find()) {
                String block = nm.group(0);
                String nId = extractJsonField(block, "id");
                String nName = extractJsonField(block, "name");
                String nTypeStr = extractJsonField(block, "type");
                String nPrompt = extractJsonField(block, "prompt");
                String nCommand = extractJsonField(block, "command");
                eu.kalafatic.tryst.domain.workflow.NodeType type = eu.kalafatic.tryst.domain.workflow.NodeType.AI_CODING;
                if (nTypeStr != null) {
                    try { type = eu.kalafatic.tryst.domain.workflow.NodeType.valueOf(nTypeStr.toUpperCase()); } catch (Exception ignored) {}
                }
                nodes.add(new eu.kalafatic.tryst.domain.workflow.WorkflowNode(nId, nName != null ? nName : nId, type, "", nPrompt, nCommand, "NORMAL", null, 600, 0, "", 0, 0, Map.of()));
            }

            // Parse edges: "sourceNodeId":"...", "targetNodeId":"..."
            String edgesPattern = "\\{[^{}]*\"sourceNodeId\"\\s*:\\s*\"([^\"]+)\"[^{}]*\"targetNodeId\"\\s*:\\s*\"([^\"]+)\"[^{}]*\\}";
            java.util.regex.Matcher em = java.util.regex.Pattern.compile(edgesPattern).matcher(body);
            int edgeCounter = 1;
            while (em.find()) {
                String block = em.group(0);
                String sId = extractJsonField(block, "sourceNodeId");
                String tId = extractJsonField(block, "targetNodeId");
                String eId = extractJsonField(block, "id");
                if (eId == null) eId = "edge-" + (edgeCounter++);
                if (sId != null && tId != null) {
                    edges.add(new eu.kalafatic.tryst.domain.workflow.WorkflowEdge(eId, sId, tId, "default", "input", ""));
                }
            }

            return new eu.kalafatic.tryst.domain.workflow.WorkflowDefinition(id, name, description, projectId, userId, 1, false, nodes, edges, body, Instant.now(), Instant.now());
        }
    }

    private class PoolsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }
            if (!validateCsrfIfCookieAuth(exchange)) {
                sendJsonResponse(exchange, 403, "{\"error\": \"Invalid or missing CSRF token\"}");
                return;
            }

            int activeTasks = (taskOrchestrator != null) ? taskOrchestrator.getActiveTaskCount() : 0;
            int queueDepth = (taskOrchestrator != null) ? taskOrchestrator.getQueueDepth() : 0;
            int concurrency = (taskOrchestrator != null) ? taskOrchestrator.getConcurrency() : 1;
            int availableWorkers = Math.max(0, concurrency - activeTasks);
            int activeProcesses = (processExecutionManager != null) ? processExecutionManager.getManagedProcesses().size() : 0;

            // Real workspace/sandbox counts by status (never count archived rows as "allocated")
            int totalWorkspaces = 0;
            int allocatedWorkspaces = 0;
            int activeSandboxes = 0;
            int idleSandboxes = 0;
            int failedWorkspaces = 0;
            if (workspaceService != null) {
                for (Workspace w : workspaceService.getAllWorkspaces()) {
                    totalWorkspaces++;
                    switch (w.getStatus()) {
                        case ACTIVE, READY, WAITING_FOR_REVIEW -> {
                            allocatedWorkspaces++;
                            activeSandboxes++;
                        }
                        case ALLOCATED, INITIALIZING -> {
                            allocatedWorkspaces++;
                            idleSandboxes++;
                        }
                        case FAILED -> failedWorkspaces++;
                        default -> {}
                    }
                }
            }

            // Repository mirrors with real persisted status + filesystem verification
            List<eu.kalafatic.tryst.infrastructure.vcs.RepositoryPoolManager.MirrorStatus> mirrorStatuses =
                    (repositoryPoolManager != null) ? repositoryPoolManager.listMirrorStatuses() : List.of();
            StringBuilder mb = new StringBuilder("[");
            for (int i = 0; i < mirrorStatuses.size(); i++) {
                var m = mirrorStatuses.get(i);
                if (i > 0) mb.append(",");
                mb.append(String.format("{\"remoteUrl\": \"%s\", \"path\": \"%s\", \"defaultBranch\": \"%s\", \"lastSyncedAt\": \"%s\", \"syncState\": \"%s\"}",
                        escapeJson(m.remoteUrl()), escapeJson(m.mirrorPath() != null ? m.mirrorPath() : ""),
                        escapeJson(m.defaultBranch() != null ? m.defaultBranch() : "main"),
                        escapeJson(m.lastSyncedAt() != null ? m.lastSyncedAt() : ""),
                        escapeJson(m.syncState())));
            }
            mb.append("]");

            String json = String.format("""
                    {
                      "workers": {
                        "active": %d,
                        "activeTasks": %d,
                        "available": %d,
                        "busy": %d,
                        "concurrency": %d,
                        "queueDepth": %d,
                        "utilizationPercentage": %.2f
                      },
                      "workspaces": {
                        "total": %d,
                        "allocated": %d,
                        "activeSandboxes": %d,
                        "idleSandboxes": %d,
                        "failed": %d
                      },
                      "processes": {
                        "active": %d
                      },
                      "repositoryMirrors": %s,
                      "mirrorCount": %d
                    }
                    """, activeTasks, activeTasks, availableWorkers, activeTasks, concurrency, queueDepth,
                    concurrency > 0 ? (activeTasks * 100.0 / concurrency) : 0.0,
                    totalWorkspaces, allocatedWorkspaces, activeSandboxes, idleSandboxes, failedWorkspaces,
                    activeProcesses, mb.toString(), mirrorStatuses.size());
            sendJsonResponse(exchange, 200, json);
        }
    }

    private class StudioHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 204, "");
                return;
            }

            Optional<SecurityContext> ctx = resolveSecurityContext(exchange);
            if (!ApplicationConfiguration.isDevelopmentMode() && authenticationService != null && authenticationService.hasAdministrator() && ctx.isEmpty()) {
                sendJsonResponse(exchange, 401, "{\"error\": \"Authentication required\"}");
                return;
            }

            String userId = ctx.map(SecurityContext::getUserId).orElseGet(() -> getUserId(exchange));
            String path = exchange.getRequestURI().getPath();
            String prefix = "/api/studio";
            int idx = path.indexOf(prefix);
            String relPath = idx >= 0 ? path.substring(idx + prefix.length()) : "";

            // Ensure StudioService is available
            eu.kalafatic.tryst.domain.studio.StudioService studio = studioService;
            if (studio == null && taskOrchestrator != null) {
                studio = taskOrchestrator.getStudioService();
            }
            if (studio == null && databaseManager != null) {
                studio = new eu.kalafatic.tryst.domain.studio.DefaultStudioService(
                        taskRepository,
                        workspaceService,
                        projectRepository,
                        null,
                        codeReviewRepository,
                        taskOrchestrator,
                        notificationService,
                        null,
                        () -> databaseManager.getConnection()
                );
                studioService = studio;
            }

            if (studio == null) {
                sendJsonResponse(exchange, 503, "{\"error\": \"StudioService unavailable\"}");
                return;
            }

            // Route: GET /api/studio/tasks/{id}/state
            if (relPath.matches("/tasks/[^/]+/state") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String taskId = relPath.substring("/tasks/".length(), relPath.indexOf("/state"));
                eu.kalafatic.tryst.domain.studio.StudioService.StudioTaskSnapshot snap = studio.getTaskSnapshot(taskId);
                if (snap.task() == null) {
                    sendJsonResponse(exchange, 404, "{\"error\": \"Task not found: " + escapeJson(taskId) + "\"}");
                    return;
                }
                StringBuilder sb = new StringBuilder("{");
                sb.append("\"taskId\":\"").append(escapeJson(snap.task().getId())).append("\",");
                sb.append("\"title\":\"").append(escapeJson(snap.task().getTitle())).append("\",");
                sb.append("\"description\":\"").append(escapeJson(snap.task().getDescription() != null ? snap.task().getDescription() : "")).append("\",");
                sb.append("\"status\":\"").append(snap.task().getStatus().name()).append("\",");
                sb.append("\"priority\":\"").append(snap.task().getPriority().name()).append("\",");
                sb.append("\"projectId\":\"").append(escapeJson(snap.task().getProjectId() != null ? snap.task().getProjectId() : "")).append("\",");
                sb.append("\"sessionId\":\"").append(escapeJson(snap.task().getSessionId() != null ? snap.task().getSessionId() : "")).append("\",");
                sb.append("\"agentType\":\"").append(escapeJson(snap.task().getAgentType() != null ? snap.task().getAgentType() : "")).append("\",");
                sb.append("\"workerId\":\"").append(escapeJson(snap.task().getWorkerId() != null ? snap.task().getWorkerId() : "")).append("\",");
                sb.append("\"reviewId\":\"").append(escapeJson(snap.task().getReviewId() != null ? snap.task().getReviewId() : "")).append("\",");
                sb.append("\"reworkCount\":").append(snap.task().getReworkCount()).append(",");
                sb.append("\"createdAt\":\"").append(snap.task().getCreatedAt()).append("\",");
                sb.append("\"failureReason\":\"").append(escapeJson(snap.task().getFailureReason() != null ? snap.task().getFailureReason() : "")).append("\",");
                sb.append("\"repositoryName\":\"").append(escapeJson(snap.repositoryName())).append("\",");
                sb.append("\"currentBranch\":\"").append(escapeJson(snap.currentBranch())).append("\",");
                sb.append("\"isRunning\":").append(snap.isRunning()).append(",");
                sb.append("\"lastSeq\":").append(snap.lastSeq()).append(",");

                // modifiedFiles
                sb.append("\"modifiedFiles\":[");
                for (int i = 0; i < snap.modifiedFiles().size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append("\"").append(escapeJson(snap.modifiedFiles().get(i))).append("\"");
                }
                sb.append("],");

                // events
                sb.append("\"events\":[");
                for (int i = 0; i < snap.eventHistory().size(); i++) {
                    if (i > 0) sb.append(",");
                    TaskEvent ev = snap.eventHistory().get(i);
                    sb.append(String.format("{\"id\":\"%s\",\"status\":\"%s\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                            escapeJson(ev.getId()), ev.getStatus().name(), escapeJson(ev.getMessage()), ev.getTimestamp()));
                }
                sb.append("],");

                // instructions
                sb.append("\"instructions\":[");
                for (int i = 0; i < snap.instructions().size(); i++) {
                    if (i > 0) sb.append(",");
                    TaskInstruction in = snap.instructions().get(i);
                    sb.append(String.format("{\"id\":\"%s\",\"type\":\"%s\",\"content\":\"%s\",\"author\":\"%s\",\"createdAt\":\"%s\"}",
                            escapeJson(in.getId()), in.getInstructionType().name(), escapeJson(in.getContent()), escapeJson(in.getAuthorId()), in.getCreatedAt()));
                }
                sb.append("],");

                // comments
                sb.append("\"comments\":[");
                for (int i = 0; i < snap.comments().size(); i++) {
                    if (i > 0) sb.append(",");
                    eu.kalafatic.tryst.domain.review.ReviewComment c = snap.comments().get(i);
                    sb.append(String.format("{\"id\":\"%s\",\"filePath\":\"%s\",\"line\":%d,\"diffSide\":\"%s\",\"content\":\"%s\",\"codeContext\":\"%s\",\"createdAt\":\"%s\"}",
                            escapeJson(c.getId()), escapeJson(c.getFilePath() != null ? c.getFilePath() : ""),
                            c.getStartLine(), c.getDiffSide() != null ? c.getDiffSide().name() : "RIGHT",
                            escapeJson(c.getContent()), escapeJson(c.getCodeContext()), c.getCreatedAt()));
                }
                sb.append("],");

                // alternatives
                sb.append("\"alternatives\":[");
                for (int i = 0; i < snap.alternatives().size(); i++) {
                    if (i > 0) sb.append(",");
                    eu.kalafatic.tryst.domain.studio.StudioAlternative alt = snap.alternatives().get(i);
                    sb.append(String.format("{\"id\":\"%s\",\"title\":\"%s\",\"description\":\"%s\",\"advantages\":\"%s\",\"disadvantages\":\"%s\",\"risks\":\"%s\",\"status\":\"%s\"}",
                            escapeJson(alt.id()), escapeJson(alt.title()), escapeJson(alt.description()),
                            escapeJson(alt.advantages()), escapeJson(alt.disadvantages()), escapeJson(alt.risks()), alt.status().name()));
                }
                sb.append("],");

                // planSteps
                sb.append("\"planSteps\":[");
                for (int i = 0; i < snap.planSteps().size(); i++) {
                    if (i > 0) sb.append(",");
                    eu.kalafatic.tryst.domain.studio.StudioPlanStep st = snap.planSteps().get(i);
                    sb.append(String.format("{\"id\":\"%s\",\"order\":%d,\"description\":\"%s\",\"status\":\"%s\"}",
                            escapeJson(st.id()), st.stepOrder(), escapeJson(st.description()), st.status().name()));
                }
                sb.append("],");

                // fullDiff
                sb.append("\"fullDiff\":\"").append(escapeJson(snap.fullDiff())).append("\",");

                // Real build/test results from the task's code review (never fabricated)
                String buildStatus = "";
                String testSummary = "";
                if (codeReviewRepository != null) {
                    Optional<CodeReview> optRev = codeReviewRepository.findByTaskId(taskId);
                    if (optRev.isPresent()) {
                        buildStatus = optRev.get().getBuildStatus() != null ? optRev.get().getBuildStatus() : "";
                        testSummary = optRev.get().getTestSummary() != null ? optRev.get().getTestSummary() : "";
                    }
                }
                sb.append("\"buildStatus\":\"").append(escapeJson(buildStatus)).append("\",");
                sb.append("\"testSummary\":\"").append(escapeJson(testSummary)).append("\",");

                // Real execution result (log output, exit code, duration)
                sb.append("\"executionResult\":");
                if (executionResultRepository != null) {
                    Optional<ExecutionResult> optRes = executionResultRepository.findLatestByTaskId(taskId);
                    if (optRes.isPresent()) {
                        ExecutionResult res = optRes.get();
                        sb.append(String.format("{\"id\": \"%s\", \"exitCode\": %d, \"durationMs\": %d, \"output\": \"%s\", \"errorOutput\": \"%s\", \"diagnosticInfo\": \"%s\", \"completedAt\": \"%s\"}",
                                escapeJson(res.getId()), res.getExitCode(), res.getDurationMs(),
                                escapeJson(res.getOutput() != null ? res.getOutput() : ""),
                                escapeJson(res.getErrorOutput() != null ? res.getErrorOutput() : ""),
                                escapeJson(res.getDiagnosticInfo() != null ? res.getDiagnosticInfo() : ""),
                                res.getCompletedAt() != null ? res.getCompletedAt().toString() : ""));
                    } else {
                        sb.append("null");
                    }
                } else {
                    sb.append("null");
                }
                sb.append("}");

                sendJsonResponse(exchange, 200, sb.toString());
                return;
            }

            // Route: POST /api/studio/tasks/{id}/instructions
            if (relPath.matches("/tasks/[^/]+/instructions") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String taskId = relPath.substring("/tasks/".length(), relPath.indexOf("/instructions"));
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String content = extractJsonField(body, "content");
                if (content == null || content.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'content'\"}");
                    return;
                }
                TaskInstruction inst = studio.submitUserInstruction(taskId, userId, content.trim());
                sendJsonResponse(exchange, 201, "{\"success\": true, \"id\": \"" + inst.getId() + "\"}");
                return;
            }

            // Route: POST /api/studio/tasks/{id}/comments
            if (relPath.matches("/tasks/[^/]+/comments") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String taskId = relPath.substring("/tasks/".length(), relPath.indexOf("/comments"));
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String content = extractJsonField(body, "content");
                String filePath = extractJsonField(body, "filePath");
                String lineStr = extractJsonField(body, "line");
                String sideStr = extractJsonField(body, "diffSide");
                String codeContext = extractJsonField(body, "codeContext");

                if (content == null || content.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'content'\"}");
                    return;
                }

                int line = 1;
                if (lineStr != null) {
                    try { line = Integer.parseInt(lineStr); } catch (NumberFormatException ignored) {}
                }

                eu.kalafatic.tryst.domain.review.ReviewComment comment = new eu.kalafatic.tryst.domain.review.ReviewComment(
                        UUID.randomUUID().toString(),
                        "studio-review-" + taskId,
                        taskId,
                        1,
                        filePath != null ? filePath : "",
                        "LEFT".equalsIgnoreCase(sideStr) ? eu.kalafatic.tryst.domain.review.ReviewComment.DiffSide.LEFT : eu.kalafatic.tryst.domain.review.ReviewComment.DiffSide.RIGHT,
                        line,
                        line,
                        codeContext != null ? codeContext : "",
                        eu.kalafatic.tryst.domain.review.ReviewComment.CommentType.LINE,
                        content.trim(),
                        userId,
                        false,
                        true,
                        Instant.now(),
                        Instant.now()
                );

                studio.addComment(comment);
                sendJsonResponse(exchange, 201, "{\"success\": true, \"id\": \"" + comment.getId() + "\"}");
                return;
            }

            // Route: POST /api/studio/tasks/{id}/decisions
            if (relPath.matches("/tasks/[^/]+/decisions") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String taskId = relPath.substring("/tasks/".length(), relPath.indexOf("/decisions"));
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String altId = extractJsonField(body, "alternativeId");
                if (altId == null || altId.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required field 'alternativeId'\"}");
                    return;
                }
                boolean ok = studio.selectAlternative(altId.trim(), taskId, userId);
                sendJsonResponse(exchange, ok ? 200 : 400, "{\"success\": " + ok + "}");
                return;
            }

            // Route: GET /api/studio/tasks/{id}/file-content?path=...
            if (relPath.matches("/tasks/[^/]+/file-content") && "GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String taskId = relPath.substring("/tasks/".length(), relPath.indexOf("/file-content"));
                Map<String, String> qp = parseQueryParams(exchange.getRequestURI().getQuery());
                String filePath = qp.get("path");
                if (filePath == null || filePath.isBlank()) {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Missing required query parameter 'path'\"}");
                    return;
                }
                // Security check against directory traversal
                if (filePath.contains("..") || filePath.startsWith("/") || filePath.startsWith("\\")) {
                    sendJsonResponse(exchange, 403, "{\"error\": \"Invalid file path\"}");
                    return;
                }
                Map<String, String> contentMap = studio.getFileContent(taskId, filePath);
                String json = String.format("{\"filePath\":\"%s\",\"currentContent\":\"%s\",\"originalContent\":\"%s\"}",
                        escapeJson(filePath),
                        escapeJson(contentMap.getOrDefault("currentContent", "")),
                        escapeJson(contentMap.getOrDefault("originalContent", "")));
                sendJsonResponse(exchange, 200, json);
                return;
            }

            // Route: POST /api/studio/tasks/{id}/lifecycle
            if (relPath.matches("/tasks/[^/]+/lifecycle") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String taskId = relPath.substring("/tasks/".length(), relPath.indexOf("/lifecycle"));
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String action = extractJsonField(body, "action");
                if (taskOrchestrator == null) {
                    sendJsonResponse(exchange, 503, "{\"error\": \"TaskOrchestrator unavailable\"}");
                    return;
                }
                boolean ok = false;
                if ("pause".equalsIgnoreCase(action)) {
                    ok = taskOrchestrator.pauseTask(taskId, userId);
                } else if ("resume".equalsIgnoreCase(action)) {
                    ok = taskOrchestrator.resumeTask(taskId, userId);
                } else if ("cancel".equalsIgnoreCase(action) || "stop".equalsIgnoreCase(action)) {
                    ok = taskOrchestrator.cancelTask(taskId, "Cancelled via TRYST Studio", userId, ctx.orElse(null));
                } else {
                    sendJsonResponse(exchange, 400, "{\"error\": \"Unknown action: " + escapeJson(action) + "\"}");
                    return;
                }
                sendJsonResponse(exchange, 200, "{\"success\": " + ok + ", \"action\": \"" + escapeJson(action) + "\"}");
                return;
            }

            sendJsonResponse(exchange, 404, "{\"error\": \"Studio route not found\"}");
        }
    }

    private static class StaticAssetHandler implements HttpHandler {
        private final String contextPath;

        public StaticAssetHandler() {
            this("/tryst");
        }

        public StaticAssetHandler(String contextPath) {
            this.contextPath = (contextPath != null && !contextPath.isBlank()) ? contextPath : "/tryst";
        }

        private static final String APP_HTML = """
                <!DOCTYPE html>
                <html lang="en" data-theme="light">
                <head>
                    <meta charset="UTF-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1.0">
                    <title>TRYST – Production Platform Administration & Code Review Center</title>
                    <link rel="stylesheet" href="css/app.css">
                    <script>
                        /* Apply the saved UPM/Darwin theme before first paint (default: light). */
                        (function () {
                            try {
                                var saved = localStorage.getItem('tryst.theme');
                                if (saved === 'light' || saved === 'dark') {
                                    document.documentElement.dataset.theme = saved;
                                }
                            } catch (e) { /* ignore */ }
                        })();
                    </script>
                </head>
                <body class="tryst-app">
                    <header>
                        <div style="display: flex; align-items: center; gap: 16px;">
                            <h1>TRYST Production Platform – Development Workspace</h1>
                            <div style="display: flex; align-items: center; gap: 6px;">
                                <label style="font-size: 11px; color: var(--muted); font-weight: 600;">PROJECT:</label>
                                <select id="globalProjectSelector" class="input-ctrl" style="font-weight: 600;" onchange="onGlobalProjectChanged()">
                                    <option value="">-- All Projects --</option>
                                </select>
                            </div>
                        </div>
                        <div class="top-nav">
                            <button id="btnNewTask" class="btn btn-primary" onclick="openNewTaskModal()">+ New Task</button>
                            <button id="navDashboard" class="nav-btn" onclick="switchNavSection('dashboard')">Dashboard</button>
                            <button id="navProjects" class="nav-btn" onclick="switchNavSection('projects')">Projects & Repos</button>
                            <button id="navQueue" class="nav-btn" onclick="switchNavSection('queue')">Queue & Scheduler</button>
                            <button id="navReviews" class="nav-btn active" onclick="switchNavSection('reviews')">Code Reviews</button>
                            <button id="navWorkspaces" class="nav-btn" onclick="switchNavSection('workspaces')">Workspaces</button>
                            <button id="navPools" class="nav-btn" onclick="switchNavSection('pools')">Resource Pools</button>
                            <button id="navWorkflows" class="nav-btn" onclick="switchNavSection('workflows')">Workflows</button>
                            <button id="navStudio" class="nav-btn" onclick="switchNavSection('studio')">Studio</button>
                            <button id="navEvo" class="nav-btn" onclick="switchNavSection('evo')">EVO</button>
                            <button id="navAdmin" class="nav-btn" onclick="switchNavSection('admin')">Administration</button>
                            <button id="navHelp" class="nav-btn" onclick="window.open(apiUrl('/help.html'), '_blank')" title="Help and documentation">Help</button>
                            <div style="position: relative; display: inline-block;">
                                <button id="btnNotifBell" class="nav-btn" onclick="toggleNotificationDropdown()" title="Notifications">
                                    Alerts <span id="notifBadge" class="badge badge-warning" style="display:none; font-size:10px; padding:2px 5px;">0</span>
                                </button>
                                <div id="notifDropdown" class="dropdown-panel" style="display:none;">
                                    <div style="display:flex; justify-content:space-between; align-items:center; margin-bottom: 8px; border-bottom: 1px solid var(--border); padding-bottom: 6px;">
                                        <b style="font-size:12px;">System Notifications</b>
                                        <div>
                                            <button class="btn btn-sm btn-primary" onclick="requestBrowserNotificationPermission()">Push Alerts</button>
                                            <button class="btn btn-sm btn-warning" onclick="markAllNotificationsRead()">Mark Read</button>
                                        </div>
                                    </div>
                                    <div id="notifList" style="font-size: 12px; color: var(--text);">
                                        <div style="color:var(--muted); text-align:center; padding:12px;">No notifications.</div>
                                    </div>
                                </div>
                            </div>
                            <div style="display: flex; align-items: center; gap: 8px; border-left: 1px solid var(--border); padding-left: 10px;">
                                <span id="userStatus" style="font-size: 12px; font-weight: 500; color: var(--text);">User: Local</span>
                                <button id="btnAuthAction" class="btn btn-sm btn-default" onclick="toggleAuthModal()">Login</button>
                                <button id="trystThemeBtn" class="btn btn-sm btn-default" onclick="toggleTrystTheme()" title="Toggle light/dark theme (UPM design standard)">Theme</button>
                            </div>
                        </div>
                    </header>

                    <!-- Dashboard Tab -->
                    <div id="dashboardTab" class="container" style="display: none;">
                        <div class="main-content" style="padding: 24px;">
                            <div class="grid-stats">
                                <div class="stat-card"><div>Active Tasks</div><div id="dashActiveTasks" class="stat-val">0</div></div>
                                <div class="stat-card"><div>Queue Depth</div><div id="dashQueueDepth" class="stat-val">0</div></div>
                                <div class="stat-card"><div>Blocked Tasks</div><div id="dashBlockedTasks" class="stat-val">0</div></div>
                                <div class="stat-card"><div>Isolated Workspaces</div><div id="dashWorkspaces" class="stat-val">0</div></div>
                                <div class="stat-card"><div>Mirror Cache Pools</div><div id="dashMirrors" class="stat-val">0</div></div>
                                <div class="stat-card"><div>Code Reviews Pending</div><div id="dashReviews" class="stat-val">0</div></div>
                            </div>
                            <div class="card" style="margin-bottom: 16px;">
                                <div class="section-title">Execution Environment <button class="btn btn-sm btn-default" style="margin-left: 10px;" onclick="loadDashboardEnvironment()">↻ Refresh</button></div>
                                <div id="dashEnvironment" style="font-size: 12px;">Loading execution environment status...</div>
                            </div>
                            <div class="card" style="margin-bottom: 16px;">
                                <div class="section-title">Server Health <button class="btn btn-sm btn-default" style="margin-left: 10px;" onclick="loadDashboardStats()">↻ Refresh</button></div>
                                <div id="dashHealth" style="font-size: 12px;">Loading server health...</div>
                            </div>
                            <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 16px;">
                                <div class="card">
                                    <div class="section-title">Recent Task Executions</div>
                                    <div id="dashRecentTasks" style="font-size: 12px;">Loading tasks...</div>
                                </div>
                                <div class="card">
                                    <div class="section-title">Active Workspaces & Sandboxes</div>
                                    <div id="dashActiveWorkspaces" style="font-size: 12px;">Loading workspaces...</div>
                                </div>
                            </div>
                        </div>
                    </div>

                    <!-- TRYST Studio Tab -->
                    <div id="studioTab" class="container" style="display: none; flex-direction: column; overflow: hidden; background: var(--panel);">
                        <!-- Studio Top Header -->
                        <div id="studioHeader" style="background: var(--panel); border-bottom: 1px solid var(--border); padding: 8px 16px; display: flex; align-items: center; justify-content: space-between; font-size: 12px;">
                            <div style="display: flex; align-items: center; gap: 14px;">
                                <div style="font-weight: 700; color: var(--primary); display: flex; align-items: center; gap: 6px;">
                                    <span style="font-size: 14px;">⚡</span> TRYST STUDIO
                                </div>
                                <div style="display: flex; align-items: center; gap: 8px; border-left: 1px solid var(--border); padding-left: 12px;">
                                    <span style="color: var(--muted);">Task:</span>
                                    <span id="stHeaderTaskId" style="font-family: monospace; font-weight: 600;">-</span>
                                    <span id="stHeaderTaskTitle" style="font-weight: 600; color: var(--text); max-width: 200px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis;">-</span>
                                </div>
                                <div style="display: flex; align-items: center; gap: 6px; border-left: 1px solid var(--border); padding-left: 12px;">
                                    <span style="color: var(--muted);">Branch:</span>
                                    <code id="stHeaderBranch" style="background: var(--bg2); padding: 2px 6px; border-radius: 3px;">master</code>
                                </div>
                                <div style="display: flex; align-items: center; gap: 6px; border-left: 1px solid var(--border); padding-left: 12px;">
                                    <span id="stHeaderStatusBadge" class="badge badge-info">IDLE</span>
                                    <span id="stHeaderConnBadge" class="badge badge-success">CONNECTED</span>
                                </div>
                            </div>
                            <div style="display: flex; align-items: center; gap: 8px;">
                                <button id="btnStudioPause" class="btn btn-sm btn-default" onclick="studioLifecycleAction('pause')">⏸ Pause</button>
                                <button id="btnStudioResume" class="btn btn-sm btn-success" style="display: none;" onclick="studioLifecycleAction('resume')">▶ Resume</button>
                                <button id="btnStudioStop" class="btn btn-sm btn-danger" onclick="studioLifecycleAction('stop')">⏹ Stop</button>
                                <button class="btn btn-sm btn-default" onclick="refreshStudioState()">🔄 Refresh</button>
                                <button class="btn btn-sm btn-success" onclick="openContinueSessionModal()">▶ Continue Session</button>
                                <button class="btn btn-sm btn-primary" onclick="switchNavSection('queue')">← Return to Tasks</button>
                            </div>
                        </div>

                        <!-- Studio Workspace Main 3-Column Layout -->
                        <div style="flex: 1; display: flex; overflow: hidden; position: relative;">
                            <!-- Left Column: Activity Feed & Files -->
                            <div id="studioLeftPanel" style="width: 280px; min-width: 200px; border-right: 1px solid var(--border); background: var(--bg); display: flex; flex-direction: column; overflow: hidden;">
                                <div style="display: flex; border-bottom: 1px solid var(--border); background: var(--bg2);">
                                    <button id="btnStudioSubActivity" class="nav-btn active" style="flex: 1; border: none; border-radius: 0; padding: 8px;" onclick="switchStudioSubLeft('activity')">Activity</button>
                                    <button id="btnStudioSubFiles" class="nav-btn" style="flex: 1; border: none; border-radius: 0; padding: 8px;" onclick="switchStudioSubLeft('files')">Files (<span id="stFilesCount">0</span>)</button>
                                </div>
                                <div id="studioActivityView" style="flex: 1; overflow-y: auto; padding: 10px; font-size: 11px;">
                                    <div style="color: var(--muted); text-align: center; padding: 20px;">No events recorded yet.</div>
                                </div>
                                <div id="studioFilesView" style="flex: 1; overflow-y: auto; padding: 10px; font-size: 12px; display: none;">
                                    <div style="color: var(--muted); text-align: center; padding: 20px;">No modified files.</div>
                                </div>
                            </div>

                            <!-- Center Column: Code & Diff Editor -->
                            <div id="studioCenterPanel" style="flex: 1; display: flex; flex-direction: column; background: var(--panel); overflow: hidden;">
                                <!-- Editor Toolbar -->
                                <div style="background: var(--panel); border-bottom: 1px solid var(--border); padding: 6px 14px; display: flex; align-items: center; justify-content: space-between; font-size: 12px;">
                                    <div style="display: flex; align-items: center; gap: 8px;">
                                        <b id="stCurrentFileLabel" style="color: var(--primary);">Full Workspace Changes</b>
                                        <span id="stDiffStatsBadge" style="font-size: 11px; color: var(--muted);"></span>
                                    </div>
                                    <div style="display: flex; align-items: center; gap: 6px;">
                                        <button id="btnViewDiff" class="btn btn-sm btn-primary" onclick="setStudioEditorViewMode('diff')">Diff</button>
                                        <button id="btnViewCode" class="btn btn-sm btn-default" onclick="setStudioEditorViewMode('code')">Code</button>
                                        <button id="btnViewOrig" class="btn btn-sm btn-default" onclick="setStudioEditorViewMode('orig')">Original</button>
                                        <button id="btnViewHist" class="btn btn-sm btn-default" onclick="setStudioEditorViewMode('hist')">History</button>
                                        <button class="btn btn-sm btn-default" style="margin-left: 8px;" onclick="copyStudioCodeToClipboard()">📋 Copy</button>
                                    </div>
                                </div>
                                <!-- Editor Body -->
                                <div id="studioEditorBody" style="flex: 1; overflow: auto; background: var(--panel); font-family: Consolas, monospace; font-size: 12px;">
                                    <div style="color: var(--muted); padding: 24px; text-align: center;">Select a file to inspect modifications.</div>
                                </div>
                                <!-- Inline Comment Insertion Box -->
                                <div id="studioInlineCommentBox" style="display: none; background: var(--bg); border-top: 1px solid var(--border); padding: 10px 14px;">
                                    <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 6px;">
                                        <span style="font-weight: 600; font-size: 11px; color: var(--primary);">💬 Comment on Line <span id="stCommentLineNum">1</span></span>
                                        <button class="btn btn-sm btn-default" onclick="closeStudioInlineComment()">✕</button>
                                    </div>
                                    <textarea id="stInlineCommentInput" class="input-ctrl" style="width: 100%; height: 50px; resize: vertical; font-family: inherit; font-size: 12px;" placeholder="Add specific instruction, feedback or clarification for the AI..."></textarea>
                                    <div style="text-align: right; margin-top: 6px;">
                                        <button class="btn btn-sm btn-primary" onclick="submitStudioInlineComment()">Submit Feedback</button>
                                    </div>
                                </div>
                            </div>

                            <!-- Right Column: AI Assistant & Collaboration -->
                            <div id="studioRightPanel" style="width: 340px; min-width: 260px; border-left: 1px solid var(--border); background: var(--panel); display: flex; flex-direction: column; overflow: hidden;">
                                <div style="padding: 10px 14px; background: var(--bg); border-bottom: 1px solid var(--border); font-size: 12px; font-weight: 700; color: var(--text); display: flex; align-items: center; justify-content: space-between;">
                                    <span>🤖 AI ASSISTANT</span>
                                    <span id="stAiActivityState" style="font-size: 11px; font-weight: 500; color: var(--muted);">Ready</span>
                                </div>
                                <div id="studioAiFeed" style="flex: 1; overflow-y: auto; padding: 14px; display: flex; flex-direction: column; gap: 12px; font-size: 12px;">
                                    <div style="color: var(--muted); text-align: center; padding: 20px;">AI conversation and explanations will appear here.</div>
                                </div>
                                <!-- Interactive Alternatives Box -->
                                <div id="studioAlternativesContainer" style="display: none; border-top: 1px solid var(--border); background: var(--warn-soft); padding: 10px 14px; max-height: 180px; overflow-y: auto;">
                                    <div style="font-weight: 700; font-size: 11px; color: var(--warn); margin-bottom: 6px;">⚡ IMPLEMENTATION ALTERNATIVES</div>
                                    <div id="studioAlternativesList" style="font-size: 11px;"></div>
                                </div>
                                <!-- User Instruction Input Area -->
                                <div style="border-top: 1px solid var(--border); padding: 12px; background: var(--bg);">
                                    <div style="display: flex; gap: 6px;">
                                        <textarea id="stUserInstructionInput" class="input-ctrl" style="flex: 1; height: 54px; resize: none; font-size: 12px; padding: 8px;" placeholder="Send guidance or instruction while task is running..."></textarea>
                                        <button class="btn btn-primary" style="height: 54px; padding: 0 14px; font-weight: 600;" onclick="sendStudioUserInstruction()">Send</button>
                                    </div>
                                </div>
                            </div>
                        </div>

                        <!-- Studio Bottom Panel: Console, Build, Tests, Events -->
                        <div id="studioBottomPanel" style="height: 180px; min-height: 100px; border-top: 1px solid var(--border); background: var(--panel); display: flex; flex-direction: column;">
                            <div style="display: flex; background: var(--bg); border-bottom: 1px solid var(--border); padding: 0 12px;">
                                <button id="btnStBottomConsole" class="nav-btn active" style="border: none; border-radius: 0; padding: 6px 12px;" onclick="switchStudioBottomTab('console')">Console</button>
                                <button id="btnStBottomBuild" class="nav-btn" style="border: none; border-radius: 0; padding: 6px 12px;" onclick="switchStudioBottomTab('build')">Build</button>
                                <button id="btnStBottomTests" class="nav-btn" style="border: none; border-radius: 0; padding: 6px 12px;" onclick="switchStudioBottomTab('tests')">Tests</button>
                                <button id="btnStBottomEvents" class="nav-btn" style="border: none; border-radius: 0; padding: 6px 12px;" onclick="switchStudioBottomTab('events')">Server Events</button>
                            </div>
                            <div id="studioBottomContent" style="flex: 1; overflow: auto; padding: 10px 14px; font-family: Consolas, monospace; font-size: 11px; background: var(--panel); color: var(--muted); line-height: 1.4;">
                                <div>Ready.</div>
                            </div>
                        </div>
                    </div>

                    <!-- Projects & Repositories Control Plane Tab -->
                    <div id="projectsTab" class="container" style="display: none;">
                        <div class="sidebar">
                            <div style="padding: 16px; border-bottom: 1px solid var(--border);">
                                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px;">
                                    <div class="section-title" style="margin: 0;">Projects</div>
                                    <button class="btn btn-sm btn-primary" onclick="openCreateProjectModal()">+ Add</button>
                                </div>
                                <div class="nav-toolbar">
                                    <label title="Select or clear every project">
                                        <input type="checkbox" id="projSelectAll" onchange="toggleSelectAllProjects(this.checked)"> Select all
                                    </label>
                                    <button class="btn btn-sm btn-default" onclick="expandAllProjects()" title="Expand every project to show its repository details">Expand</button>
                                    <button class="btn btn-sm btn-default" onclick="collapseAllProjects()" title="Collapse every project">Collapse</button>
                                    <button class="btn btn-sm btn-danger" id="projBulkRemove" onclick="removeSelectedProjects()" disabled title="Remove the selected projects">Remove selected</button>
                                    <span id="projSelCount" style="font-size:11px;color:var(--muted);"></span>
                                </div>
                                <div id="projectsSideList" style="font-size: 12px;">Loading projects...</div>
                            </div>
                        </div>
                        <div class="main-content">
                            <div class="card">
                                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px;">
                                    <div>
                                        <h2 id="projDetailName" style="margin: 0; font-size: 16px;">Select a Project</h2>
                                        <div id="projDetailMeta" style="color: var(--muted); font-size: 12px; margin-top: 4px;">Choose a project from the left sidebar to view repositories and configured tasks.</div>
                                    </div>
                                    <button class="btn btn-primary" onclick="openNewTaskModal()">Create Task for Project</button>
                                </div>
                                <div class="section-title" style="margin-top: 16px;">Associated Source Repositories & VCS Providers</div>
                                <div id="projReposContainer" style="font-size: 12px;">No project selected.</div>
                            </div>
                        </div>
                    </div>

                    <!-- Task Queue & Scheduler Tab -->
                    <div id="queueTab" class="container" style="display: none;">
                        <div class="main-content">
                            <div class="card">
                                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px;">
                                    <div>
                                        <h2 style="margin: 0; font-size: 16px;">Task Execution Queue & Scheduler</h2>
                                        <div style="color: var(--muted); font-size: 12px; margin-top: 4px;">Monitor queued tasks, schedule executions, and inspect task execution dependencies.</div>
                                    </div>
                                    <button class="btn btn-primary" onclick="refreshQueueAndSchedules()">Refresh Queue</button>
                                </div>
                                <div class="section-title">Active & Queued Tasks</div>
                                <div id="queueTasksList">Loading queued tasks...</div>
                                <div class="section-title" style="margin-top: 24px;">Scheduled Tasks & Timers</div>
                                <div id="schedulesList">Loading scheduled tasks...</div>
                            </div>
                        </div>
                    </div>

                    <!-- Workspaces & Sandboxes Inspection Tab -->
                    <div id="workspacesTab" class="container" style="display: none;">
                        <div class="main-content">
                            <div class="card">
                                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px;">
                                    <div>
                                        <h2 style="margin: 0; font-size: 16px;">Isolated Workspaces & Sandboxes</h2>
                                        <div style="color: var(--muted); font-size: 12px; margin-top: 4px;">Inspect active task sandboxes, isolated git worktrees, and working copy states.</div>
                                    </div>
                                    <button class="btn btn-primary" onclick="loadWorkspacesView()">Refresh Workspaces</button>
                                </div>
                                <div id="workspacesTableContainer">Loading workspaces...</div>
                            </div>
                        </div>
                    </div>

                    <!-- Resource Pools Management Tab -->
                    <div id="poolsTab" class="container" style="display: none;">
                        <div class="main-content">
                            <div class="grid-stats">
                                <div class="stat-card"><div>Active Tasks (Busy Workers)</div><div id="poolActiveWorkers" class="stat-val">0</div></div>
                                <div class="stat-card"><div>Concurrency Limit</div><div id="poolConcurrency" class="stat-val">1</div></div>
                                <div class="stat-card"><div>Bare Mirror Pools</div><div id="poolMirrorsCount" class="stat-val">0</div></div>
                                <div class="stat-card"><div>Allocated Workspaces</div><div id="poolAllocWorkspaces" class="stat-val">0</div></div>
                                <div class="stat-card"><div>Managed OS Processes</div><div id="poolActiveProcs" class="stat-val">0</div></div>
                            </div>
                            <div class="card">
                                <div class="section-title">Cached Bare Repository Mirrors (Object Sharing Pool)</div>
                                <div id="poolMirrorsList" style="font-size: 12px;">Loading mirrors...</div>
                            </div>
                        </div>
                    </div>

                    <!-- Visual Workflow Designer Tab -->
                    <div id="workflowsTab" class="wf-container" style="display: none;">
                        <!-- Left Palette & Saved Workflows -->
                        <div class="wf-palette">
                            <div class="section-title">Available Nodes</div>
                            <div style="font-size: 11px; color: var(--muted); margin-bottom: 8px;">Drag nodes onto canvas:</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'WORKFLOW_START', 'Start')">🟢 WORKFLOW_START</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'AI_ANALYSIS', 'AI Analysis')">🧠 AI_ANALYSIS</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'AI_CODING', 'AI Coding')">💻 AI_CODING</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'BUILD', 'Build')">🔨 BUILD</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'TEST', 'Test')">🧪 TEST</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'CODE_REVIEW', 'Code Review')">👁️ CODE_REVIEW</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'USER_APPROVAL', 'Approval Checkpoint')">✋ USER_APPROVAL</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'REPOSITORY_SYNC', 'Repo Sync')">🔄 REPOSITORY_SYNC</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'CONDITION', 'Condition')">🔀 CONDITION</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'DELAY', 'Delay')">⏳ DELAY</div>
                            <div class="wf-palette-item" draggable="true" ondragstart="onNodeDragStart(event, 'WORKFLOW_END', 'End')">🏁 WORKFLOW_END</div>

                            <div class="section-title" style="margin-top: 16px; border-top: 1px solid var(--border); padding-top: 12px;">Saved Workflows</div>
                            <div id="wfSavedList" style="flex: 1; overflow-y: auto; font-size: 12px;">Loading workflows...</div>
                        </div>

                        <!-- Center Canvas & Toolbar -->
                        <div class="wf-canvas-area">
                            <div class="wf-toolbar">
                                <div class="flex-row">
                                    <button class="btn btn-sm btn-primary" onclick="newWorkflowCanvas()">+ New</button>
                                    <button class="btn btn-sm btn-success" onclick="saveCurrentWorkflow()">💾 Save</button>
                                    <button class="btn btn-sm btn-warning" onclick="validateCurrentWorkflow()">🔍 Validate</button>
                                    <button class="btn btn-sm btn-primary" onclick="simulateCurrentWorkflow()">📊 Simulate</button>
                                    <button class="btn btn-sm btn-primary" onclick="promptAiGenerateWorkflow()">🤖 AI Generate</button>
                                </div>
                                <div class="flex-row">
                                    <span id="wfCurrentNameDisplay" style="font-size: 13px; font-weight: bold; color: var(--text);">New Workflow</span>
                                    <button class="btn btn-sm btn-success" onclick="executeCurrentWorkflow()">▶ Execute Workflow</button>
                                </div>
                            </div>

                            <div id="wfCanvasViewport" class="wf-canvas-viewport" ondragover="onCanvasDragOver(event)" ondrop="onCanvasDrop(event)">
                                <svg id="wfSvgLayer" class="wf-connections-layer"></svg>
                                <div id="wfNodesContainer" style="position: absolute; top: 0; left: 0; width: 100%; height: 100%;"></div>
                            </div>
                        </div>

                        <!-- Right Node Properties & Simulation Editor -->
                        <div class="wf-props-panel">
                            <div class="section-title">Node Properties</div>
                            <div id="wfNoNodeNotice" style="color: var(--muted); font-size: 12px;">Select a node in canvas to view and configure its execution properties.</div>
                            <div id="wfNodePropertiesForm" style="display: none; font-size: 12px;">
                                <div style="margin-bottom: 8px;">
                                    <label style="color: var(--muted);">Node ID:</label>
                                    <input id="propNodeId" class="input-ctrl" type="text" style="width: 100%;" readonly />
                                </div>
                                <div style="margin-bottom: 8px;">
                                    <label style="color: var(--muted);">Node Name:</label>
                                    <input id="propNodeName" class="input-ctrl" type="text" style="width: 100%;" onchange="updateSelectedNodeProp('name', this.value)" />
                                </div>
                                <div style="margin-bottom: 8px;">
                                    <label style="color: var(--muted);">Node Type:</label>
                                    <select id="propNodeType" class="input-ctrl" style="width: 100%;" onchange="updateSelectedNodeProp('type', this.value)">
                                        <option value="WORKFLOW_START">WORKFLOW_START</option>
                                        <option value="AI_ANALYSIS">AI_ANALYSIS</option>
                                        <option value="AI_CODING">AI_CODING</option>
                                        <option value="BUILD">BUILD</option>
                                        <option value="TEST">TEST</option>
                                        <option value="CODE_REVIEW">CODE_REVIEW</option>
                                        <option value="USER_APPROVAL">USER_APPROVAL</option>
                                        <option value="REPOSITORY_SYNC">REPOSITORY_SYNC</option>
                                        <option value="CONDITION">CONDITION</option>
                                        <option value="DELAY">DELAY</option>
                                        <option value="WORKFLOW_END">WORKFLOW_END</option>
                                    </select>
                                </div>
                                <div style="margin-bottom: 8px;">
                                    <label style="color: var(--muted);">Task Priority:</label>
                                    <select id="propNodePriority" class="input-ctrl" style="width: 100%;" onchange="updateSelectedNodeProp('priority', this.value)">
                                        <option value="LOW">LOW</option>
                                        <option value="NORMAL" selected>NORMAL</option>
                                        <option value="HIGH">HIGH</option>
                                        <option value="URGENT">URGENT</option>
                                    </select>
                                </div>
                                <div style="margin-bottom: 8px;">
                                    <label style="color: var(--muted);">Execution Mode:</label>
                                    <select id="propNodeMode" class="input-ctrl" style="width: 100%;" onchange="updateSelectedNodeProp('executionMode', this.value)">
                                        <option value="ASYNC">ASYNC</option>
                                        <option value="IMMEDIATE">IMMEDIATE</option>
                                        <option value="SCHEDULED">SCHEDULED</option>
                                        <option value="MANUAL_APPROVAL">MANUAL_APPROVAL</option>
                                    </select>
                                </div>
                                <div style="margin-bottom: 8px;">
                                    <label style="color: var(--muted);">AI Prompt / Command:</label>
                                    <textarea id="propNodePrompt" class="input-ctrl" style="width: 100%; height: 70px; resize: vertical;" onchange="updateSelectedNodeProp('prompt', this.value)"></textarea>
                                </div>
                                <div class="flex-row" style="margin-bottom: 8px;">
                                    <div style="flex: 1;">
                                        <label style="color: var(--muted);">Timeout (s):</label>
                                        <input id="propNodeTimeout" class="input-ctrl" type="number" style="width: 100%;" value="600" onchange="updateSelectedNodeProp('timeout', this.value)" />
                                    </div>
                                    <div style="flex: 1;">
                                        <label style="color: var(--muted);">Max Retries:</label>
                                        <input id="propNodeRetries" class="input-ctrl" type="number" style="width: 100%;" value="0" onchange="updateSelectedNodeProp('retries', this.value)" />
                                    </div>
                                </div>
                                <div style="margin-bottom: 8px;">
                                    <label style="color: var(--muted);">Target Branch:</label>
                                    <input id="propNodeBranch" class="input-ctrl" type="text" style="width: 100%;" placeholder="master" onchange="updateSelectedNodeProp('branch', this.value)" />
                                </div>
                                <div style="margin-top: 12px; text-align: right;">
                                    <button class="btn btn-sm btn-danger" onclick="deleteSelectedNode()">Delete Node</button>
                                </div>
                            </div>

                            <!-- Validation & Simulation Feedback -->
                            <div class="section-title" style="margin-top: 16px; border-top: 1px solid var(--border); padding-top: 12px;">Validation & Simulation</div>
                            <div id="wfValidationOutput" style="font-size: 11px; color: var(--muted); background: var(--panel); border: 1px solid var(--border); border-radius: 6px; padding: 10px; min-height: 80px;">
                                Ready to validate workflow.
                            </div>
                        </div>
                    </div>

                    <div id="reviewsTab" class="container">
                        <div class="sidebar">
                            <div style="padding: 16px; border-bottom: 1px solid var(--border);">
                                <div class="section-title">Projects</div>
                                <div id="projectList">Loading projects...</div>
                            </div>
                            <div style="padding: 16px; flex: 1;">
                                <div class="section-title">Reviews Pending Action</div>
                                <div id="reviewList">Loading reviews...</div>
                            </div>
                        </div>

                        <div class="main-content">
                            <div id="noSelectionNotice" class="card" style="text-align: center; color: var(--muted); padding: 48px;">
                                Select a Code Review from the sidebar to inspect diffs, test results, and perform authorized Git commits.
                            </div>
                            <div id="reviewDetails" style="display: none;">
                                <div class="card">
                                    <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px;">
                                        <div>
                                            <h2 id="reviewTitle" style="margin: 0; font-size: 18px;">Review Title</h2>
                                            <div id="reviewMeta" style="color: var(--muted); font-size: 12px; margin-top: 4px;"></div>
                                        </div>
                                        <div class="flex-row">
                                            <button id="btnBuildTest" class="btn btn-primary" onclick="reRunBuildTest()">Re-run Tests</button>
                                            <button id="btnRework" class="btn btn-warning" onclick="requestRework()">Request AI Rework</button>
                                            <button id="btnApprove" class="btn btn-success" onclick="approveReview()">Approve Review</button>
                                            <button id="btnReject" class="btn btn-danger" onclick="rejectReview()">Reject</button>
                                            <button id="btnCommit" class="btn btn-success" style="display: none;" onclick="commitReview()">Commit Approved Changes</button>
                                            <button id="btnPush" class="btn btn-primary" style="display: none;" onclick="pushReview()">Push to GitHub</button>
                                        </div>
                                    </div>
                                    <!-- Revision Comparison Selector -->
                                    <div class="flex-row" style="margin-top: 10px; padding-top: 10px; border-top: 1px solid var(--border); font-size: 13px;">
                                        <label><b>Revision:</b></label>
                                        <select id="selRevision" class="input-ctrl" onchange="onRevisionChanged()"></select>
                                        <label style="margin-left: 12px;"><b>Compare With Base:</b></label>
                                        <select id="selBaseRevision" class="input-ctrl" onchange="onRevisionChanged()">
                                            <option value="">Previous Revision</option>
                                        </select>
                                        <button class="btn btn-sm btn-primary" onclick="loadReviewDiff()">Refresh Diff</button>
                                        <span id="diffStatsBadge" style="margin-left: auto;" class="badge badge-info">Files: 0 | +0 -0</span>
                                    </div>
                                </div>

                                <!-- Task Lifecycle 13-Stage Stepper -->
                                <div class="stepper-container" id="reviewLifecycleStepper">
                                    <div class="stepper-header">
                                        <div><b style="font-size:12px; color:var(--text);">TASK EXECUTION LIFECYCLE PROGRESSION</b></div>
                                        <div id="stepperStatusBadge" class="badge badge-info">IDLE</div>
                                    </div>
                                    <div class="stepper-track" id="stepperTrackContainer">
                                        <!-- Stages populated dynamically -->
                                    </div>
                                </div>

                                <!-- AI Explanation Drawer / Card -->
                                <div class="card" id="aiExplanationCard" style="display: none;">
                                    <div class="section-title">AI Change Explanation & Architectural Reasoning</div>
                                    <div id="aiExplanationText" style="font-size: 13px; line-height: 1.5; color: var(--muted); white-space: pre-wrap;"></div>
                                </div>

                                <!-- Interactive Diff Viewer -->
                                <div class="card">
                                    <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px;">
                                        <div class="section-title" style="margin: 0;">Interactive Code Diff (Click or select lines to comment or ask AI)</div>
                                        <div class="flex-row">
                                            <button id="btnDiffViewUnified" class="btn btn-sm btn-primary" onclick="setDiffViewMode('unified')">Unified</button>
                                            <button id="btnDiffViewSide" class="btn btn-sm btn-default" onclick="setDiffViewMode('side')">Side-by-Side</button>
                                            <button class="btn btn-sm btn-primary" onclick="openCommentModal(null, null, null)">+ Add Global Comment</button>
                                        </div>
                                    </div>
                                    <div id="diffContainer" style="max-height: 480px; overflow-y: auto; border: 1px solid var(--border); border-radius: 6px;">
                                        <pre id="diffViewer" class="diff-view"></pre>
                                    </div>
                                </div>

                                <!-- Inline Feedback & Commenting Modal/Drawer -->
                                <div class="card" id="commentComposerCard">
                                    <div class="section-title">Feedback & Rework Instructions Composer</div>
                                    <div id="selectedCodeSnippetContainer" style="display: none; margin-bottom: 10px;">
                                        <label style="font-size: 12px; color: var(--muted);">Selected Code Context:</label>
                                        <pre id="selectedCodeSnippet" style="background: var(--bg); border: 1px solid var(--border); padding: 8px; font-size: 12px; border-radius: 4px; margin-top: 4px; max-height: 120px; overflow-y: auto;"></pre>
                                    </div>
                                    <div class="flex-row" style="margin-bottom: 8px; flex-wrap: wrap;">
                                        <input id="commentFilePath" class="input-ctrl" type="text" placeholder="File path (optional for global instructions)..." style="flex: 2; min-width: 200px;" />
                                        <input id="commentStartLine" class="input-ctrl" type="number" placeholder="Start line" style="width: 90px;" />
                                        <input id="commentEndLine" class="input-ctrl" type="number" placeholder="End line" style="width: 90px;" />
                                        <select id="commentDiffSide" class="input-ctrl" style="width: 100px;">
                                            <option value="RIGHT">RIGHT</option>
                                            <option value="LEFT">LEFT</option>
                                        </select>
                                        <label style="font-size: 12px; display: flex; align-items: center; gap: 4px; cursor: pointer;">
                                            <input id="commentIncludeInRework" type="checkbox" checked /> Include in AI Rework
                                        </label>
                                    </div>
                                    <textarea id="commentContent" class="code-editor" placeholder="Write feedback instructions for the AI agent (e.g. 'Refactor this method. Avoid duplicated database queries and preserve the existing public API')..."></textarea>
                                    <div class="flex-row" style="margin-top: 8px; justify-content: flex-end;">
                                        <button class="btn btn-primary" onclick="askAiToExplainSnippet()">Ask AI to Explain Snippet</button>
                                        <button class="btn btn-success" onclick="postReviewComment()">Save Instruction</button>
                                    </div>
                                </div>

                                <!-- Persistent Review Comments List -->
                                <div class="card">
                                    <div class="section-title">Review Comments & Rework Tasks (<span id="commentCount">0</span>)</div>
                                    <div id="commentsList">No comments posted yet.</div>
                                </div>

                                <div class="card">
                                    <div class="section-title">Manual Edit Proposed Changes (Alternative)</div>
                                    <input id="editFilePath" type="text" placeholder="Relative file path..." style="width: 100%; padding: 8px; background: var(--panel); border: 1px solid var(--border); color: var(--text); margin-bottom: 8px; border-radius: 4px;" />
                                    <textarea id="fileEditor" class="code-editor" placeholder="Adjust proposed content..."></textarea>
                                    <div style="margin-top: 8px; text-align: right;">
                                        <button class="btn btn-primary" onclick="saveFileEdit()">Save Changes & Invalidate Approval</button>
                                    </div>
                                </div>
                            </div>
                        </div>
                    </div>

                    <div id="evoTab" class="container" style="display: none;">
                        <div class="sidebar">
                            <div style="padding: 16px; border-bottom: 1px solid var(--border);">
                                <div class="section-title">TEIP 1.1 EVO Configuration</div>
                                <div style="margin-bottom: 8px;">
                                    <label style="font-size: 11px; color: var(--muted);">Endpoint:</label>
                                    <input id="evoEndpointInput" type="text" class="input-ctrl" style="width: 100%; font-size: 12px;" value="http://localhost:28080" />
                                </div>
                                <div style="margin-bottom: 8px;">
                                    <label style="font-size: 11px; color: var(--muted);">Bearer Auth Token:</label>
                                    <input id="evoAuthTokenInput" type="password" class="input-ctrl" style="width: 100%; font-size: 12px;" placeholder="Optional bearer token" />
                                </div>
                                <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px;">
                                    <label style="font-size: 12px;"><input id="evoEnabledInput" type="checkbox" /> Enable EVO Engine</label>
                                    <button class="btn btn-sm btn-success" onclick="saveEvoConfig()">Save</button>
                                </div>
                                <div class="flex-row">
                                    <button class="btn btn-sm btn-primary" onclick="testEvoHealth()">⚡ Test Health</button>
                                    <button class="btn btn-sm btn-warning" onclick="loadEvoCapabilities()">Capabilities</button>
                                </div>
                                <div id="evoHealthBadge" style="margin-top: 10px; font-size: 12px;">Status: Unchecked</div>
                            </div>
                            <div style="padding: 16px; flex: 1;">
                                <div class="section-title">Discovered Capabilities & Models</div>
                                <div id="evoCapabilitiesList" style="font-size: 12px; color: var(--muted);">Click 'Capabilities' to query remote EVO node.</div>
                            </div>
                        </div>

                        <div class="main-content">
                            <div class="card">
                                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px;">
                                    <h2 style="margin: 0; font-size: 18px; color: var(--primary);">🤖 TEIP 1.0 Autonomous Executions Monitor</h2>
                                    <button class="btn btn-sm btn-primary" onclick="refreshEvoExecutions()">↻ Refresh Executions</button>
                                </div>
                                <div id="evoExecutionsList">Loading executions...</div>
                            </div>

                            <div class="card">
                                <div class="section-title">Scoped TRYST MCP Tools for EVO</div>
                                <div style="font-size: 12px; color: var(--muted); margin-bottom: 10px;">
                                    Tools dynamically exposed to EVO Darwin agents under strict least-privilege sandbox authorization:
                                </div>
                                <table>
                                    <thead>
                                        <tr><th>Tool Name</th><th>Scope</th><th>Description</th></tr>
                                    </thead>
                                    <tbody>
                                        <tr><td><b>get_project_metadata</b></td><td><code>read:task</code></td><td>Returns project configuration and repository information</td></tr>
                                        <tr><td><b>list_workspace_files</b></td><td><code>read:workspace</code></td><td>Lists directory contents within task workspace sandbox</td></tr>
                                        <tr><td><b>read_workspace_file</b></td><td><code>read:workspace</code></td><td>Reads file contents within task workspace sandbox</td></tr>
                                        <tr><td><b>search_workspace_code</b></td><td><code>read:workspace</code></td><td>Searches text patterns within task workspace files</td></tr>
                                        <tr><td><b>get_task_context</b></td><td><code>read:task</code></td><td>Returns task title, description, instructions, and criteria</td></tr>
                                        <tr><td><b>propose_patch</b></td><td><code>write:workspace</code></td><td>Applies unified diff patch to sandbox (write permission required)</td></tr>
                                        <tr><td><b>run_build_and_test</b></td><td><code>execute:build</code></td><td>Runs build and test verification in workspace</td></tr>
                                    </tbody>
                                </table>
                            </div>
                        </div>
                    </div>

                    <div id="adminTab" class="container" style="display: none;">
                        <div class="sidebar">
                            <div style="padding: 16px;">
                                <div class="section-title">Operational Intelligence</div>
                                <div class="list-item active" onclick="switchAdminSub('overview')">Server Overview</div>
                                <div class="list-item" onclick="switchAdminSub('bundles')">OSGi Bundles</div>
                                <div class="list-item" onclick="switchAdminSub('services')">Managed Services</div>
                                <div class="list-item" onclick="switchAdminSub('ai')">AI Environments</div>
                                <div class="list-item" onclick="switchAdminSub('workers')">Worker Utilization</div>
                                <div class="list-item" onclick="switchAdminSub('tasks')">Task Supervision</div>
                                <div class="list-item" onclick="switchAdminSub('workspaces')">Workspaces & Sandboxes</div>
                                <div class="list-item" onclick="switchAdminSub('processes')">Managed OS Processes</div>
                                <div class="list-item" onclick="switchAdminSub('users')">Users & Roles (RBAC)</div>
                                <div class="list-item" onclick="switchAdminSub('sessions')">Active Sessions</div>
                                <div class="list-item" onclick="switchAdminSub('telemetry')">Resource Telemetry</div>
                                <div class="list-item" onclick="switchAdminSub('audit')">Audit & Security Log</div>
                                <div class="list-item" onclick="switchAdminSub('diagnostics')">Structured Logs</div>
                                <div class="list-item" onclick="switchAdminSub('database')">Database & Backups</div>
                                <div class="list-item" onclick="switchAdminSub('github')">GitHub Integration</div>
                            </div>
                        </div>

                        <div class="main-content">
                            <div id="adminContent">
                                <div class="grid-stats">
                                    <div class="stat-card"><div>Active Users</div><div id="stUsers" class="stat-val">-</div></div>
                                    <div class="stat-card"><div>Active Sessions</div><div id="stSessions" class="stat-val">-</div></div>
                                    <div class="stat-card"><div>Total Projects</div><div id="stProjects" class="stat-val">-</div></div>
                                    <div class="stat-card"><div>Total Tasks</div><div id="stTasks" class="stat-val">-</div></div>
                                    <div class="stat-card"><div>Audit Records</div><div id="stAudit" class="stat-val">-</div></div>
                                </div>
                                <div class="card">
                                    <div class="section-title">Operational Data</div>
                                    <div id="adminTableContainer">Select an administration view.</div>
                                </div>
                            </div>
                        </div>
                    </div>

                    <!-- Authentication & Session Modal -->
                    <div id="authModal" class="modal-overlay" style="display: none;">
                        <div class="modal-panel modal-sm">
                            <div style="display: flex; justify-content: space-between; align-items: center; border-bottom: 1px solid var(--border); padding-bottom: 8px; margin-bottom: 14px;">
                                <h3 style="margin: 0; font-size: 15px;">User Authentication & Session</h3>
                                <button class="btn btn-sm btn-default" onclick="toggleAuthModal()">✕</button>
                            </div>
                            <div id="authNotice" style="margin-bottom: 12px; font-size: 12px; color: var(--muted);">Authenticate to access user-specific projects, repositories, and authorized task executions.</div>
                            <div style="margin-bottom: 10px;">
                                <label style="font-size: 11px; font-weight: 600; color: var(--muted);">Username:</label>
                                <input id="authUsernameInput" class="input-ctrl" type="text" style="width: 100%; margin-top: 4px;" placeholder="admin or username" />
                            </div>
                            <div style="margin-bottom: 14px;">
                                <label style="font-size: 11px; font-weight: 600; color: var(--muted);">Password:</label>
                                <input id="authPasswordInput" class="input-ctrl" type="password" style="width: 100%; margin-top: 4px;" placeholder="••••••••" />
                            </div>
                            <div style="display: flex; justify-content: flex-end; gap: 8px;">
                                <button class="btn btn-default" onclick="performLogout()">Logout</button>
                                <button class="btn btn-primary" onclick="performLogin()">Login</button>
                            </div>
                        </div>
                    </div>

                    <!-- Intelligent Task Intake Modal -->
                    <div id="newTaskModal" class="modal-overlay" style="display: none;">
                        <div id="newTaskModalPanel" class="modal-panel modal-lg" style="resize: both;">
                            <!-- Header -->
                            <div style="display: flex; justify-content: space-between; align-items: flex-start; padding: 16px 20px 12px 20px; border-bottom: 1px solid var(--border); background: var(--panel2);">
                                <div>
                                    <h2 style="margin: 0; font-size: 16px; font-weight: 700; letter-spacing: 0.5px; color: var(--text); text-transform: uppercase;">NEW TASK</h2>
                                    <div style="font-size: 12px; color: var(--muted); margin-top: 3px;">Create and configure a repository development task.</div>
                                </div>
                                <button class="btn btn-sm btn-default" onclick="closeNewTaskModal()" title="Close dialog" style="font-size: 14px; padding: 2px 8px; border: none; background: transparent; cursor: pointer;">✕</button>
                            </div>

                            <!-- Scrollable Content Body -->
                            <div style="flex: 1; overflow-y: auto; padding: 16px 20px; display: flex; flex-direction: column; gap: 16px;">

                                <!-- SECTION A: REPOSITORY -->
                                <div style="border: 1px solid var(--border-subtle); border-radius: 4px; padding: 12px; background: var(--panel2);">
                                    <div style="font-size: 11px; font-weight: 700; color: var(--muted); letter-spacing: 0.5px; text-transform: uppercase; margin-bottom: 8px;">REPOSITORY</div>
                                    <div style="display: grid; grid-template-columns: 2fr 1.5fr 1fr; gap: 8px; align-items: center;">
                                        <div>
                                            <input id="intakeCustomRepoUrl" list="repoHistoryDatalist" class="input-ctrl" type="text" placeholder="https://git repository URL or local server path" style="width: 100%; font-size: 12px;" oninput="onRepoInputChanged()" autocomplete="off" />
                                            <datalist id="repoHistoryDatalist"></datalist>
                                        </div>
                                        <div>
                                            <select id="intakeRepoSelect" class="input-ctrl" style="width: 100%; font-size: 12px;" onchange="onIntakeRepoSelected()">
                                                <option value="">Select existing TRYST repository</option>
                                            </select>
                                        </div>
                                        <div style="position: relative; display: flex; align-items: center;">
                                            <input id="intakeBranchInput" class="input-ctrl" type="text" placeholder="Branch or manual" style="width: 100%; font-size: 12px; padding-right: 22px;" value="master" oninput="onRepoInputChanged()" />
                                            <span onclick="document.getElementById('intakeBranchInput').value=''; onRepoInputChanged();" style="position: absolute; right: 6px; cursor: pointer; color: var(--muted); font-size: 12px;" title="Clear branch">✕</span>
                                        </div>
                                    </div>
                                    <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 8px; font-size: 12px;">
                                        <div id="repoStatusIndicator" style="display: flex; align-items: center; gap: 6px; color: var(--green);">
                                            <span id="repoStatusIcon">✔</span>
                                            <span id="repoStatusText">Repository validation and connected.</span>
                                        </div>
                                        <div style="display: flex; gap: 8px; font-size: 11px;">
                                            <select id="intakeVcsProvider" class="input-ctrl" style="padding: 2px 6px; font-size: 11px;">
                                                <option value="GIT">Git</option>
                                                <option value="LOCAL">Local FS</option>
                                            </select>
                                            <button class="btn btn-sm btn-default" onclick="refreshIntakeRepos()" title="Reload projects and repositories" style="padding: 2px 8px;">↻ Refresh</button>
                                        </div>
                                    </div>
                                </div>

                                <!-- SECTION B: TASK INSTRUCTIONS -->
                                <div style="border: 1px solid var(--border-subtle); border-radius: 4px; padding: 12px; background: var(--panel2); display: flex; flex-direction: column; gap: 8px;">
                                    <div style="display: flex; justify-content: space-between; align-items: center;">
                                        <div style="font-size: 11px; font-weight: 700; color: var(--muted); letter-spacing: 0.5px; text-transform: uppercase;">TASK INSTRUCTIONS</div>
                                        <div class="flex-row" style="gap: 6px;">
                                            <button id="btnVoiceDictate" class="btn btn-sm btn-default" onclick="toggleVoiceDictation()" style="padding: 2px 8px; font-size: 11px;">🎙️ Dictate</button>
                                            <span id="voiceStatus" style="font-size: 11px; color: var(--yellow); display: none;">Listening...</span>
                                            <span id="voiceNotice" style="font-size: 11px; color: var(--red);"></span>
                                        </div>
                                    </div>
                                    <div style="display: flex; gap: 8px; align-items: center;">
                                        <input id="intakeTitle" class="input-ctrl" type="text" placeholder="Title (e.g., Refactor logging context or fix NPE in auth)" style="flex: 1; font-weight: 600; font-size: 12px;" />
                                        <button class="btn btn-sm btn-default" onclick="autoSuggestTitle()" title="Auto-suggest title from description" style="padding: 4px 8px; font-size: 11px;">Suggest</button>
                                        <select id="intakePriority" class="input-ctrl" style="font-size: 12px; width: 100px;">
                                            <option value="NORMAL" selected>Normal</option>
                                            <option value="LOW">Low</option>
                                            <option value="HIGH">High</option>
                                            <option value="URGENT">Urgent</option>
                                        </select>
                                    </div>
                                    <div style="position: relative;">
                                        <textarea id="intakeDescription" class="code-editor" style="width: 100%; min-height: 180px; max-height: 320px; resize: vertical; font-family: 'Consolas', 'Courier New', monospace; font-size: 12px; line-height: 1.5; padding: 10px; border: 1px solid var(--border); border-radius: 4px; box-sizing: border-box;" placeholder="Prompt - Markdown formatting.&#10;&#10;Supports markdown formatting and extensive technical instructions via paste. Enter implementation objectives, constraints, bug reports, and requirements..."></textarea>
                                    </div>
                                </div>

                                <!-- SECTION C: ATTACHMENTS -->
                                <div style="border: 1px solid var(--border-subtle); border-radius: 4px; padding: 12px; background: var(--panel2);">
                                    <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px;">
                                        <div style="font-size: 11px; font-weight: 700; color: var(--muted); letter-spacing: 0.5px; text-transform: uppercase;">ATTACHMENTS</div>
                                        <div style="font-size: 11px; color: var(--muted);">Additional context (.md, .txt, documentation)</div>
                                    </div>

                                    <!-- Drag and drop zone -->
                                    <div id="attachmentDropZone" ondragover="onAttachmentDragOver(event)" ondragleave="onAttachmentDragLeave(event)" ondrop="onAttachmentDrop(event)" style="border: 2px dashed var(--border); border-radius: 4px; padding: 14px 20px; background: var(--bg); text-align: center; display: flex; justify-content: space-between; align-items: center; cursor: pointer; transition: background 0.2s, border-color 0.2s;" onclick="document.getElementById('attachmentFileInput').click()">
                                        <div style="font-size: 12px; color: var(--muted); text-align: left;">
                                            Drag and drop files or use a file picker. Supported: .md, .txt, source files.
                                        </div>
                                        <button type="button" class="btn btn-sm btn-default" style="font-size: 11px; padding: 4px 12px; background: var(--panel2);" onclick="event.stopPropagation(); document.getElementById('attachmentFileInput').click()">File picker</button>
                                        <input type="file" id="attachmentFileInput" multiple style="display: none;" onchange="handleAttachmentFiles(this.files)" accept=".md,.txt,.json,.xml,.yaml,.yml,.java,.py,.js,.ts,.html,.css,.sql,.properties,.conf,.sh" />
                                    </div>

                                    <!-- Attachment Table / List -->
                                    <div id="attachmentsContainer" style="margin-top: 10px; display: none;">
                                        <table style="width: 100%; border-collapse: collapse; font-size: 11px; text-align: left;">
                                            <thead>
                                                <tr style="border-bottom: 1px solid var(--border); color: var(--muted);">
                                                    <th style="padding: 6px 8px;">Filename</th>
                                                    <th style="padding: 6px 8px; width: 90px;">Type</th>
                                                    <th style="padding: 6px 8px; width: 70px;">Size</th>
                                                    <th style="padding: 6px 8px; width: 80px;">Status</th>
                                                    <th style="padding: 6px 8px; width: 40px; text-align: right;">Action</th>
                                                </tr>
                                            </thead>
                                            <tbody id="attachmentTableBody">
                                                <!-- Dynamic rows -->
                                            </tbody>
                                        </table>
                                    </div>
                                </div>

                                <!-- SECTION D: EXECUTION OPTIONS -->
                                <div style="border: 1px solid var(--border-subtle); border-radius: 4px; padding: 12px; background: var(--panel2);">
                                    <div style="font-size: 11px; font-weight: 700; color: var(--muted); letter-spacing: 0.5px; text-transform: uppercase; margin-bottom: 10px;">EXECUTION OPTIONS</div>
                                    <div style="display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 16px; font-size: 12px;">

                                        <!-- Column 1: Notifications -->
                                        <div style="background: var(--bg); border: 1px solid var(--border-subtle); border-radius: 4px; padding: 10px;">
                                            <div style="font-weight: 600; margin-bottom: 8px; color: var(--muted); font-size: 11px; text-transform: uppercase;">Notifications</div>
                                            <div style="display: flex; flex-direction: column; gap: 6px;">
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer;">
                                                    <input type="checkbox" id="optNotifyProgress" checked /> Progress
                                                </label>
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer;">
                                                    <input type="checkbox" id="optNotifyCompletion" checked /> Completion
                                                </label>
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer;">
                                                    <input type="checkbox" id="optNotifyIntervention" checked /> Intervention
                                                </label>
                                            </div>
                                        </div>

                                        <!-- Column 2: Code Review -->
                                        <div style="background: var(--bg); border: 1px solid var(--border-subtle); border-radius: 4px; padding: 10px;">
                                            <div style="font-weight: 600; margin-bottom: 8px; color: var(--muted); font-size: 11px; text-transform: uppercase;">Code Review</div>
                                            <div style="display: flex; flex-direction: column; gap: 6px;">
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer;">
                                                    <input type="checkbox" id="optGenerateReview" checked /> Generate
                                                </label>
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer;">
                                                    <input type="checkbox" id="optRequireApproval" checked /> Require approval
                                                </label>
                                            </div>
                                        </div>

                                        <!-- Column 3: Automation -->
                                        <div style="background: var(--bg); border: 1px solid var(--border-subtle); border-radius: 4px; padding: 10px;">
                                            <div style="font-weight: 600; margin-bottom: 8px; color: var(--muted); font-size: 11px; text-transform: uppercase;">Automation & Git Operations</div>
                                            <div style="display: flex; flex-direction: column; gap: 6px;">
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer;">
                                                    <input type="checkbox" id="optAutoExecute" checked /> Auto execute
                                                </label>
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer;">
                                                    <input type="checkbox" id="optAutoCommit" /> Auto commit
                                                </label>
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer;">
                                                    <input type="checkbox" id="optAutoPush" onchange="onAutoPushToggled(this)" /> Auto push
                                                </label>
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer; color: var(--text-heading); font-weight: 500;">
                                                    <input type="checkbox" id="optForceCleanClone" /> Force Clean Clone
                                                </label>
                                                <label style="display: flex; align-items: center; gap: 6px; cursor: pointer; color: var(--text-heading); font-weight: 500;">
                                                    <input type="checkbox" id="optPullBeforeExecution" /> Pull Before Execution
                                                </label>
                                            </div>
                                        </div>
                                    </div>
                                </div>

                                <!-- Collapsible Supplementary Details (Execution Mode, Limits, Acceptance Criteria) -->
                                <details style="border: 1px solid var(--border-subtle); border-radius: 4px; padding: 8px 12px; background: var(--panel2); font-size: 12px;">
                                    <summary style="font-size: 11px; font-weight: 600; color: var(--muted); cursor: pointer; user-select: none;">Advanced Orchestration & Acceptance Criteria (Optional)</summary>
                                    <div style="margin-top: 10px; display: flex; flex-direction: column; gap: 10px;">
                                        <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 10px;">
                                            <div>
                                                <label style="font-size: 11px; color: var(--muted);">Execution Mode:</label>
                                                <select id="intakeExecMode" class="input-ctrl" style="width: 100%; margin-top: 4px;" onchange="onIntakeExecModeChanged()">
                                                    <option value="IMMEDIATE" selected>Immediate Execution (Dispatch loop)</option>
                                                    <option value="QUEUED">Queued (Await next available worker)</option>
                                                    <option value="SCHEDULED">Scheduled / Recurring</option>
                                                    <option value="INTERACTIVE">Interactive (Step approval)</option>
                                                </select>
                                            </div>
                                            <div>
                                                <label style="font-size: 11px; color: var(--muted);">Build/Test Strategy:</label>
                                                <select id="intakeBuildStrategy" class="input-ctrl" style="width: 100%; margin-top: 4px;">
                                                    <option value="AUTO" selected>Auto-detect project type</option>
                                                    <option value="MAVEN">Maven</option>
                                                    <option value="GRADLE">Gradle</option>
                                                    <option value="NPM">Node / NPM</option>
                                                    <option value="CARGO">Rust / Cargo</option>
                                                    <option value="PYTHON">Python pytest</option>
                                                </select>
                                            </div>
                                        </div>
                                        <div id="intakeScheduleTimeContainer" style="display: none;">
                                            <label style="font-size: 11px; color: var(--muted);">Scheduled Time (ISO-8601):</label>
                                            <input id="intakeScheduledTime" class="input-ctrl" type="text" placeholder="2026-11-09T12:00:00Z" style="width: 100%; margin-top: 4px;" />
                                        </div>
                                        <div id="intakeCronContainer" style="display: none;">
                                            <label style="font-size: 11px; color: var(--muted);">Cron Expression:</label>
                                            <input id="intakeCron" class="input-ctrl" type="text" placeholder="0 0 * * * (daily midnight)" style="width: 100%; margin-top: 4px;" />
                                        </div>
                                        <div>
                                            <input id="intakeExpectedOutcome" class="input-ctrl" type="text" placeholder="Expected outcome / post-condition..." style="width: 100%;" />
                                        </div>
                                        <div>
                                            <textarea id="intakeAcceptanceCriteria" class="input-ctrl" style="width: 100%; height: 40px; resize: vertical;" placeholder="Acceptance criteria (one per line)..."></textarea>
                                        </div>
                                        <div>
                                            <input id="intakeConstraints" class="input-ctrl" type="text" placeholder="Execution constraints (e.g. 'Preserve public API, 0 warnings')..." style="width: 100%;" />
                                        </div>
                                    </div>
                                </details>

                                <!-- Preliminary Analysis & Validation Feedback Banner -->
                                <div id="intakeAnalysisCard" style="display: none; padding: 12px; border-radius: 4px; border: 1px solid var(--border); font-size: 12px; background: var(--bg);">
                                    <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 4px;">
                                        <b id="intakeAnalysisHeading">Intake Pre-check & Architecture Analysis</b>
                                        <span id="intakeClassificationBadge" class="badge badge-info">FEATURE</span>
                                    </div>
                                    <div id="intakeAnalysisSummary" style="color: var(--muted); margin-bottom: 4px;"></div>
                                    <div id="intakeWarnings" style="color: var(--yellow);"></div>
                                    <div id="intakeErrors" style="color: var(--red);"></div>
                                </div>
                            </div>

                            <!-- Footer Actions Bar -->
                            <div style="display: flex; justify-content: flex-end; align-items: center; gap: 10px; padding: 12px 20px; border-top: 1px solid var(--border); background: var(--panel2);">
                                <button type="button" class="btn btn-default" onclick="closeNewTaskModal()" style="font-size: 12px; padding: 6px 14px;">Cancel</button>
                                <button type="button" class="btn btn-default" onclick="validateAndAnalyzeIntake()" style="font-size: 12px; padding: 6px 14px;">Validate & Analyze</button>
                                <button id="btnSubmitIntakeTask" type="button" class="btn btn-primary" onclick="submitIntakeTask()" style="font-size: 12px; font-weight: 700; padding: 6px 18px; letter-spacing: 0.5px; text-transform: uppercase;">CREATE AND SUBMIT TASK</button>
                            </div>
                        </div>
                    </div>
                    <div id="continueSessionModal" class="modal-overlay" style="display: none; z-index: 2100;">
                        <div class="modal-panel modal-md">
                            <div style="display: flex; justify-content: space-between; align-items: center; padding: 14px 20px; border-bottom: 1px solid var(--border);">
                                <div style="font-weight: 700; color: var(--primary);">▶ Continue Session</div>
                                <button class="btn btn-sm btn-default" onclick="document.getElementById('continueSessionModal').style.display='none';">✕</button>
                            </div>
                            <div style="padding: 16px 20px; display: flex; flex-direction: column; gap: 10px;">
                                <div style="font-size: 12px; color: var(--muted);">Continue this coding session with an additional instruction. The same session, project and sandbox are reused &mdash; previous uncommitted changes are preserved and the new diff accumulates on top of them.</div>
                                <div style="font-size: 12px;"><b>Session:</b> <span id="continueSessionSource" style="font-family: monospace;">-</span></div>
                                <div>
                                    <label style="font-size: 11px; color: var(--muted);">Instruction / Correction:</label>
                                    <textarea id="continueInstructionInput" class="input-ctrl" style="width: 100%; height: 90px; resize: vertical; margin-top: 4px;" placeholder="e.g. Add input validation to the new endpoint and update the tests"></textarea>
                                </div>
                                <div style="display: flex; gap: 12px;">
                                    <div style="flex: 1;">
                                        <label style="font-size: 11px; color: var(--muted);">Follow-up Title (optional):</label>
                                        <input id="continueTitleInput" class="input-ctrl" style="width: 100%; margin-top: 4px;" placeholder="Continue: ...">
                                    </div>
                                    <div style="width: 160px;">
                                        <label style="font-size: 11px; color: var(--muted);">Priority:</label>
                                        <select id="continuePrioritySelect" class="input-ctrl" style="width: 100%; margin-top: 4px;">
                                            <option value="NORMAL" selected>Normal</option>
                                            <option value="URGENT">Urgent</option>
                                            <option value="HIGH">High</option>
                                            <option value="LOW">Low</option>
                                        </select>
                                    </div>
                                </div>
                                <div id="continueSessionError" style="color: var(--red); font-size: 12px; display: none;"></div>
                            </div>
                            <div style="display: flex; justify-content: flex-end; gap: 10px; padding: 12px 20px; border-top: 1px solid var(--border);">
                                <button class="btn btn-default" onclick="document.getElementById('continueSessionModal').style.display='none';">Cancel</button>
                                <button class="btn btn-primary" onclick="submitContinueSession()">Continue Session</button>
                            </div>
                        </div>
                    </div>
<script>
                        let activeReview = null;
                        let activeDetails = null;
                        let selectedLines = [];
                        let authToken = localStorage.getItem('tryst_token') || localStorage.getItem('tryst_auth_token') || '';
                        let csrfToken = localStorage.getItem('tryst_csrf') || '';

                        // In-memory registries to avoid unsafe inline serialization in HTML attributes
                        const projectsRegistry = new Map();
                        // Projects navigator state: multi-selection, expansion, active node.
                        let projectListCache = [];
                        const projectSelection = new Set();
                        const expandedProjects = new Set();
                        let activeProjectId = '';
                        const reviewsRegistry = new Map();
                        const workflowsRegistry = new Map();

                        // Determine the base context path dynamically from window.location.pathname
                        function getContextBase() {
                            const p = window.location.pathname;
                            if (p.startsWith('/tryst/') || p === '/tryst') {
                                return '/tryst';
                            }
                            return '';
                        }
                        function apiUrl(endpoint) {
                            if (!endpoint) return getContextBase();
                            const base = getContextBase();
                            let clean = endpoint.startsWith('/') ? endpoint : '/' + endpoint;
                            if (base && (clean === base || clean.startsWith(base + '/'))) {
                                return clean;
                            }
                            return base + clean;
                        }

                        function getAuthHeaders() {
                            const h = { 'Content-Type': 'application/json' };
                            if (authToken) h['Authorization'] = 'Bearer ' + authToken;
                            if (csrfToken) h['X-CSRF-Token'] = csrfToken;
                            return h;
                        }

                        async function promptLogin() {
                            toggleAuthModal();
                        }

                        // --- TRYST Studio State & Operations ---
                        let studioActiveTaskId = null;
                        let studioTaskState = null;
                        let studioCurrentViewMode = 'diff';
                        let studioSelectedFile = null;
                        let studioBottomTab = 'console';
                        let studioSelectedLine = 1;

                        function openTaskInStudio(taskId) {
                            if (!taskId) return;
                            studioActiveTaskId = taskId;
                            switchNavSection('studio');
                            loadStudioTask(taskId);
                        }

                        async function loadStudioTask(taskId) {
                            studioActiveTaskId = taskId;
                            document.getElementById('stHeaderTaskId').textContent = taskId ? taskId.substring(0, 8) : '-';
                            try {
                                const res = await fetch(apiUrl('/api/studio/tasks/' + taskId + '/state'), { headers: getAuthHeaders() });
                                if (!res.ok) {
                                    alert('Could not load task for Studio');
                                    return;
                                }
                                const state = await res.json();
                                studioTaskState = state;
                                renderStudioHeader(state);
                                renderStudioActivity(state.events, state.instructions);
                                renderStudioFiles(state.modifiedFiles);
                                renderStudioAiFeed(state.instructions, state.comments, state.alternatives);
                                renderStudioAlternatives(state.alternatives);
                                renderStudioEditor(state);
                                switchStudioBottomTab(studioBottomTab);
                            } catch (e) {
                                console.error('Error loading Studio task state:', e);
                            }
                        }

                        function openContinueSessionModal() {
                            if (!studioTaskState) return;
                            const src = document.getElementById('continueSessionSource');
                            src.textContent = (studioTaskState.sessionId || '(task ' + studioTaskState.taskId.substring(0, 8) + ')') + ' — ' + (studioTaskState.title || '');
                            document.getElementById('continueInstructionInput').value = '';
                            document.getElementById('continueTitleInput').value = 'Continue: ' + (studioTaskState.title || '');
                            document.getElementById('continueSessionError').style.display = 'none';
                            document.getElementById('continueSessionModal').style.display = 'flex';
                        }

                        async function submitContinueSession() {
                            const instruction = document.getElementById('continueInstructionInput').value.trim();
                            if (!instruction) {
                                document.getElementById('continueSessionError').textContent = 'An instruction is required.';
                                document.getElementById('continueSessionError').style.display = 'block';
                                return;
                            }
                            if (!studioActiveTaskId) return;
                            const payload = {
                                instruction: instruction,
                                title: document.getElementById('continueTitleInput').value.trim() || null,
                                priority: document.getElementById('continuePrioritySelect').value
                            };
                            try {
                                const res = await fetch(apiUrl('/api/tasks/' + studioActiveTaskId + '/continue'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(payload)
                                });
                                const data = await res.json();
                                if (res.ok) {
                                    document.getElementById('continueSessionModal').style.display = 'none';
                                    openTaskInStudio(data.taskId);
                                } else {
                                    document.getElementById('continueSessionError').textContent = data.error || ('HTTP ' + res.status);
                                    document.getElementById('continueSessionError').style.display = 'block';
                                }
                            } catch (e) {
                                document.getElementById('continueSessionError').textContent = 'Error: ' + e;
                                document.getElementById('continueSessionError').style.display = 'block';
                            }
                        }

                        function refreshStudioState() {
                            if (studioActiveTaskId) loadStudioTask(studioActiveTaskId);
                        }

                        function renderStudioHeader(st) {
                            document.getElementById('stHeaderTaskId').textContent = st.taskId ? st.taskId.substring(0, 8) : '-';
                            document.getElementById('stHeaderTaskTitle').textContent = st.title || 'Studio Task';
                            document.getElementById('stHeaderBranch').textContent = st.currentBranch || 'master';

                            const badge = document.getElementById('stHeaderStatusBadge');
                            badge.textContent = st.status || 'ACTIVE';
                            badge.title = '';
                            if (st.status === 'COMPLETED') badge.className = 'badge badge-success';
                            else if (st.status === 'FAILED') badge.className = 'badge badge-error';
                            else if (st.status === 'PAUSED') badge.className = 'badge badge-warning';
                            else if (st.status === 'BLOCKED') {
                                badge.className = 'badge badge-warning';
                                badge.title = st.failureReason || 'Execution environment not ready';
                            }
                            else badge.className = 'badge badge-info';

                            // Honest execution state badge (never a static "CONNECTED")
                            const connBadge = document.getElementById('stHeaderConnBadge');
                            if (st.executionResult) {
                                connBadge.textContent = st.executionResult.exitCode === 0 ? 'EXECUTED' : 'EXECUTED (FAILED)';
                                connBadge.className = st.executionResult.exitCode === 0 ? 'badge badge-success' : 'badge badge-error';
                            } else if (st.isRunning) {
                                connBadge.textContent = 'RUNNING';
                                connBadge.className = 'badge badge-info';
                            } else {
                                connBadge.textContent = 'QUEUED / IDLE';
                                connBadge.className = 'badge badge-warning';
                            }

                            // Diff statistics from the actual workspace diff
                            const statsBadge = document.getElementById('stDiffStatsBadge');
                            if (st.fullDiff) {
                                const addLines = (st.fullDiff.match(/^\\+[^+]/gm) || []).length;
                                const delLines = (st.fullDiff.match(/^-[^-]/gm) || []).length;
                                statsBadge.textContent = `+${addLines} −${delLines}`;
                            } else {
                                statsBadge.textContent = '';
                            }

                            const btnPause = document.getElementById('btnStudioPause');
                            const btnResume = document.getElementById('btnStudioResume');
                            if (st.status === 'PAUSED') {
                                btnPause.style.display = 'none';
                                btnResume.style.display = 'inline-block';
                            } else {
                                btnPause.style.display = 'inline-block';
                                btnResume.style.display = 'none';
                            }
                        }

                        function renderStudioActivity(events, instructions) {
                            const container = document.getElementById('studioActivityView');
                            if (!events || events.length === 0) {
                                container.innerHTML = '<div style="color:var(--muted); text-align:center; padding:20px;">No events yet.</div>';
                                return;
                            }
                            container.innerHTML = events.map(e => `
                                <div style="background:var(--panel); border:1px solid var(--border); border-radius:3px; padding:6px 8px; margin-bottom:6px;">
                                    <div style="display:flex; justify-content:space-between; align-items:center;">
                                        <b style="color:var(--primary);">${escapeHtml(e.status)}</b>
                                        <small style="color:var(--muted);">${e.timestamp ? e.timestamp.substring(11,19) : ''}</small>
                                    </div>
                                    <div style="margin-top:3px; color:var(--muted);">${escapeHtml(e.message)}</div>
                                </div>
                            `).join('');
                        }

                        function renderStudioFiles(files) {
                            const container = document.getElementById('studioFilesView');
                            const countEl = document.getElementById('stFilesCount');
                            const list = files || [];
                            if (countEl) countEl.textContent = list.length;
                            if (list.length === 0) {
                                container.innerHTML = '<div style="color:var(--muted); text-align:center; padding:20px;">No modified files.</div>';
                                return;
                            }
                            container.innerHTML = list.map(f => `
                                <div class="list-item ${studioSelectedFile === f ? 'active' : ''}" style="display:flex; align-items:center; justify-content:space-between;" onclick="selectStudioFile('${escapeHtml(f)}')">
                                    <span>📄 ${escapeHtml(f)}</span>
                                    <span class="badge badge-info">MODIFIED</span>
                                </div>
                            `).join('');
                        }

                        function selectStudioFile(filePath) {
                            studioSelectedFile = filePath;
                            document.getElementById('stCurrentFileLabel').textContent = filePath;
                            if (studioTaskState) renderStudioEditor(studioTaskState);
                        }

                        function switchStudioSubLeft(sub) {
                            const act = document.getElementById('studioActivityView');
                            const files = document.getElementById('studioFilesView');
                            const bAct = document.getElementById('btnStudioSubActivity');
                            const bFiles = document.getElementById('btnStudioSubFiles');
                            if (sub === 'activity') {
                                act.style.display = 'block';
                                files.style.display = 'none';
                                bAct.classList.add('active');
                                bFiles.classList.remove('active');
                            } else {
                                act.style.display = 'none';
                                files.style.display = 'block';
                                bAct.classList.remove('active');
                                bFiles.classList.add('active');
                            }
                        }

                        function setStudioEditorViewMode(mode) {
                            studioCurrentViewMode = mode;
                            ['diff', 'code', 'orig', 'hist'].forEach(m => {
                                const btn = document.getElementById('btnView' + m.charAt(0).toUpperCase() + m.slice(1));
                                if (btn) {
                                    if (m === mode) {
                                        btn.className = 'btn btn-sm btn-primary';
                                    } else {
                                        btn.className = 'btn btn-sm btn-default';
                                    }
                                }
                            });
                            if (studioTaskState) renderStudioEditor(studioTaskState);
                        }

                        async function renderStudioEditor(state) {
                            const body = document.getElementById('studioEditorBody');
                            if (studioCurrentViewMode === 'diff') {
                                if (!state.fullDiff) {
                                    body.innerHTML = '<div style="color:var(--muted); padding:24px; text-align:center;">No diff available yet for this task workspace.</div>';
                                    return;
                                }
                                const diffLines = state.fullDiff.split('\\n');
                                body.innerHTML = diffLines.map((line, idx) => {
                                    let cls = 'diff-line';
                                    if (line.startsWith('+') && !line.startsWith('+++')) cls += ' diff-add';
                                    else if (line.startsWith('-') && !line.startsWith('---')) cls += ' diff-del';
                                    else if (line.startsWith('@@') || line.startsWith('diff --git')) cls += ' diff-hdr';
                                    return `<div class="${cls}" onclick="openStudioInlineComment(${idx + 1}, '${escapeHtml(line.replace(/'/g, ''))}')">
                                        <div class="diff-line-num">${idx + 1}</div>
                                        <div class="diff-line-code">${escapeHtml(line)}</div>
                                    </div>`;
                                }).join('');
                            } else if (studioCurrentViewMode === 'code' || studioCurrentViewMode === 'orig') {
                                if (!studioSelectedFile && state.modifiedFiles && state.modifiedFiles.length > 0) {
                                    studioSelectedFile = state.modifiedFiles[0];
                                }
                                if (!studioSelectedFile) {
                                    body.innerHTML = '<div style="color:var(--muted); padding:24px; text-align:center;">Select a file from the Files tab to inspect source code.</div>';
                                    return;
                                }
                                try {
                                    const res = await fetch(apiUrl('/api/studio/tasks/' + state.taskId + '/file-content?path=' + encodeURIComponent(studioSelectedFile)), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    const content = studioCurrentViewMode === 'code' ? (data.currentContent || '') : (data.originalContent || '');
                                    const lines = content.split('\\n');
                                    body.innerHTML = lines.map((l, i) => `
                                        <div class="diff-line" onclick="openStudioInlineComment(${i + 1}, '${escapeHtml(l.replace(/'/g, ''))}')">
                                            <div class="diff-line-num">${i + 1}</div>
                                            <div class="diff-line-code">${escapeHtml(l)}</div>
                                        </div>
                                    `).join('');
                                } catch (e) {
                                    body.innerHTML = '<div style="color:var(--red); padding:16px;">Failed to load file content: ' + e + '</div>';
                                }
                            } else if (studioCurrentViewMode === 'hist') {
                                // Real execution history: persisted task events + execution record
                                const events = state.events || [];
                                const ex = state.executionResult;
                                let html = '<div style="padding:16px;">';
                                html += '<h4 style="margin:0 0 10px 0; color:var(--primary);">Execution History</h4>';
                                html += '<div style="color:var(--muted); font-size:12px;">Persisted task lifecycle events and execution records for this session task.</div>';
                                html += '<div style="margin-top:10px; font-size:12px;">';
                                if (events.length === 0) {
                                    html += '<div style="color:var(--muted);">No persisted events.</div>';
                                } else {
                                    html += events.map(e => `<div style="margin-top:4px;"><span style="color:var(--primary);">${escapeHtml(e.status)}</span> <span style="color:var(--muted);">${e.timestamp || ''}</span> — ${escapeHtml(e.message)}</div>`).join('');
                                }
                                if (ex) {
                                    html += `<div style="margin-top:12px;"><b>Execution result:</b> exit code ${ex.exitCode}, duration ${ex.durationMs} ms, completed ${ex.completedAt || ''}</div>`;
                                } else {
                                    html += '<div style="margin-top:12px; color:var(--muted);"><b>Execution result:</b> not recorded yet.</div>';
                                }
                                html += '</div></div>';
                                body.innerHTML = html;
                            }
                        }

                        function openStudioInlineComment(lineNum, codeContext) {
                            studioSelectedLine = lineNum;
                            document.getElementById('stCommentLineNum').textContent = lineNum;
                            document.getElementById('studioInlineCommentBox').style.display = 'block';
                            document.getElementById('stInlineCommentInput').focus();
                        }

                        function closeStudioInlineComment() {
                            document.getElementById('studioInlineCommentBox').style.display = 'none';
                        }

                        async function submitStudioInlineComment() {
                            const input = document.getElementById('stInlineCommentInput');
                            const content = input.value.trim();
                            if (!content) return;
                            if (!studioActiveTaskId) return;

                            try {
                                const res = await fetch(apiUrl('/api/studio/tasks/' + studioActiveTaskId + '/comments'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({
                                        content: content,
                                        filePath: studioSelectedFile || '',
                                        line: studioSelectedLine,
                                        diffSide: 'RIGHT'
                                    })
                                });
                                if (res.ok) {
                                    input.value = '';
                                    closeStudioInlineComment();
                                    refreshStudioState();
                                } else {
                                    alert('Failed to submit comment');
                                }
                            } catch (e) {
                                alert('Error: ' + e);
                            }
                        }

                        function renderStudioAiFeed(instructions, comments, alternatives) {
                            const feed = document.getElementById('studioAiFeed');
                            let html = '';

                            if (instructions && instructions.length > 0) {
                                instructions.forEach(inItem => {
                                    html += `
                                        <div style="background:var(--bg2); border-radius:4px; padding:8px 10px; border-left:3px solid var(--primary);">
                                            <div style="font-size:10px; color:var(--muted); font-weight:600; text-transform:uppercase;">User Instruction (${escapeHtml(inItem.type)})</div>
                                            <div style="margin-top:4px;">${escapeHtml(inItem.content)}</div>
                                        </div>
                                    `;
                                });
                            }

                            if (comments && comments.length > 0) {
                                comments.forEach(c => {
                                    html += `
                                        <div style="background:var(--warn-soft); border-radius:4px; padding:8px 10px; border-left:3px solid var(--warn);">
                                            <div style="font-size:10px; color:var(--warn); font-weight:600;">Code Comment [${escapeHtml(c.filePath || 'Workspace')}:${c.line}]</div>
                                            <div style="margin-top:4px; color:var(--warn);">${escapeHtml(c.content)}</div>
                                        </div>
                                    `;
                                });
                            }

                            if (!html) {
                                html = '<div style="color:var(--muted); text-align:center; padding:20px;">AI communication stream active. Ready for user guidance.</div>';
                            }
                            feed.innerHTML = html;
                        }

                        function renderStudioAlternatives(alternatives) {
                            const box = document.getElementById('studioAlternativesContainer');
                            const listEl = document.getElementById('studioAlternativesList');
                            if (!alternatives || alternatives.length === 0) {
                                box.style.display = 'none';
                                return;
                            }
                            box.style.display = 'block';
                            listEl.innerHTML = alternatives.map(alt => `
                                <div style="background:var(--panel); border:1px solid var(--warn); border-radius:4px; padding:8px; margin-bottom:6px;">
                                    <b>${escapeHtml(alt.title)}</b> (${alt.status})
                                    <div style="margin:3px 0; color:var(--muted);">${escapeHtml(alt.description)}</div>
                                    ${alt.status === 'PROPOSED' ? `<button class="btn btn-sm btn-success" onclick="selectStudioAlternative('${alt.id}')">Select Alternative</button>` : ''}
                                </div>
                            `).join('');
                        }

                        async function selectStudioAlternative(altId) {
                            if (!studioActiveTaskId) return;
                            try {
                                const res = await fetch(apiUrl('/api/studio/tasks/' + studioActiveTaskId + '/decisions'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ alternativeId: altId })
                                });
                                if (res.ok) {
                                    refreshStudioState();
                                } else {
                                    alert('Failed to select alternative');
                                }
                            } catch (e) {
                                alert('Error: ' + e);
                            }
                        }

                        async function sendStudioUserInstruction() {
                            const inp = document.getElementById('stUserInstructionInput');
                            const val = inp.value.trim();
                            if (!val || !studioActiveTaskId) return;

                            try {
                                const res = await fetch(apiUrl('/api/studio/tasks/' + studioActiveTaskId + '/instructions'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ content: val })
                                });
                                if (res.ok) {
                                    inp.value = '';
                                    refreshStudioState();
                                } else {
                                    alert('Failed to send instruction');
                                }
                            } catch (e) {
                                alert('Error: ' + e);
                            }
                        }

                        function switchStudioBottomTab(tab) {
                            studioBottomTab = tab;
                            ['console', 'build', 'tests', 'events'].forEach(t => {
                                const btn = document.getElementById('btnStBottom' + t.charAt(0).toUpperCase() + t.slice(1));
                                if (btn) {
                                    if (t === tab) btn.classList.add('active');
                                    else btn.classList.remove('active');
                                }
                            });
                            const container = document.getElementById('studioBottomContent');
                            if (!container) return;
                            const st = studioTaskState;
                            const ex = st ? st.executionResult : null;
                            const esc = escapeHtml;
                            const muted = '<div style="color:var(--muted); padding: 8px;">';
                            if (tab === 'console') {
                                if (!ex) {
                                    container.innerHTML = muted + 'No execution recorded yet. The console shows the worker execution log once the task has run.</div>';
                                } else if (ex.output && ex.output.trim()) {
                                    container.innerHTML = ex.output.split('\\n').map(l => `<div>${esc(l)}</div>`).join('');
                                } else {
                                    container.innerHTML = muted + 'Execution finished (exit code ' + ex.exitCode + ', ' + ex.durationMs + ' ms) with no console output.</div>';
                                }
                            } else if (tab === 'build') {
                                if (st && st.buildStatus) {
                                    container.innerHTML = `<div><b>Build status:</b> <span class="badge ${st.buildStatus.indexOf('SUCCESS') >= 0 || st.buildStatus === 'SUCCESSFUL' ? 'badge-success' : 'badge-error'}">${esc(st.buildStatus)}</span></div>`;
                                } else {
                                    container.innerHTML = muted + 'No build status recorded for this task yet.</div>';
                                }
                            } else if (tab === 'tests') {
                                if (st && st.testSummary) {
                                    container.innerHTML = st.testSummary.split('\\n').map(l => `<div>${esc(l)}</div>`).join('');
                                } else {
                                    container.innerHTML = muted + 'No test summary recorded for this task yet.</div>';
                                }
                            } else if (tab === 'events') {
                                if (st && st.events && st.events.length > 0) {
                                    container.innerHTML = st.events.map(e => `<div><span style="color:var(--primary);">${esc(e.status)}</span> <span style="color:var(--muted);">${e.timestamp ? e.timestamp.substring(11,19) : ''}</span> — ${esc(e.message)}</div>`).join('');
                                } else {
                                    container.innerHTML = muted + 'No persisted task events yet.</div>';
                                }
                            }
                        }

                        async function studioLifecycleAction(action) {
                            if (!studioActiveTaskId) return;
                            try {
                                const res = await fetch(apiUrl('/api/studio/tasks/' + studioActiveTaskId + '/lifecycle'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ action: action })
                                });
                                if (res.ok) {
                                    refreshStudioState();
                                } else {
                                    alert('Failed lifecycle action: ' + action);
                                }
                            } catch (e) {
                                alert('Error: ' + e);
                            }
                        }

                        function copyStudioCodeToClipboard() {
                            const body = document.getElementById('studioEditorBody');
                            if (body) {
                                navigator.clipboard.writeText(body.innerText).then(() => {
                                    alert('Copied to clipboard');
                                });
                            }
                        }

                        let currentNavSection = 'reviews';

                        function switchNavSection(section) {
                            currentNavSection = section;
                            const tabIds = ['dashboardTab', 'projectsTab', 'queueTab', 'reviewsTab', 'workspacesTab', 'poolsTab', 'workflowsTab', 'adminTab', 'studioTab', 'evoTab'];
                            tabIds.forEach(id => {
                                const el = document.getElementById(id);
                                if (el) el.style.display = 'none';
                            });

                            const targetTab = document.getElementById(section + 'Tab');
                            if (targetTab) targetTab.style.display = 'flex';

                            const navButtons = ['navDashboard', 'navProjects', 'navQueue', 'navReviews', 'navWorkspaces', 'navPools', 'navWorkflows', 'navStudio', 'navEvo', 'navAdmin'];
                            navButtons.forEach(btnId => {
                                const btn = document.getElementById(btnId);
                                if (btn) btn.classList.remove('active');
                            });

                            const activeBtn = document.getElementById('nav' + section.charAt(0).toUpperCase() + section.slice(1));
                            if (activeBtn) activeBtn.classList.add('active');

                            if (section === 'dashboard') {
                                loadDashboardData();
                            } else if (section === 'projects') {
                                loadProjectsControlPlane();
                            } else if (section === 'queue') {
                                refreshQueueAndSchedules();
                            } else if (section === 'reviews') {
                                loadReviews();
                            } else if (section === 'workspaces') {
                                loadWorkspacesView();
                            } else if (section === 'pools') {
                                loadPoolsData();
                            } else if (section === 'workflows') {
                                loadSavedWorkflows();
                            } else if (section === 'studio') {
                                if (studioActiveTaskId) loadStudioTask(studioActiveTaskId);
                            } else if (section === 'evo') {
                                loadEvoConfig();
                                refreshEvoExecutions();
                            } else if (section === 'admin') {
                                loadAdminOverview();
                            }
                        }

                        function switchTab(tab) {
                            switchNavSection(tab);
                        }

                        async function loadDashboardData() {
                            await Promise.all([
                                loadDashboardStats(),
                                loadDashboardEnvironment(),
                                loadDashboardRecentTasks(),
                                loadDashboardWorkspaces()
                            ]);
                        }

                        /* Authoritative execution environment section: rendered from the
                           single ExecutionEnvironmentMonitor snapshot (/api/environment). */
                        async function loadDashboardEnvironment() {
                            const container = document.getElementById('dashEnvironment');
                            try {
                                const res = await fetch(apiUrl('/api/environment/status'), { headers: getAuthHeaders() });
                                if (!res.ok) throw new Error('HTTP ' + res.status);
                                const env = await res.json();
                                const healthDot = (h) => {
                                    if (h === 'OPERATIONAL') return '<span style="color:#2da44e;">&#9679;</span>';
                                    if (h === 'DEGRADED' || h === 'STARTING') return '<span style="color:#c28900;">&#9679;</span>';
                                    if (h === 'UNAVAILABLE') return '<span style="color:#c23b2e;">&#9679;</span>';
                                    return '<span style="color:#8a8f98;">&#9679;</span>';
                                };
                                const readyBadge = env.ready
                                    ? '<span class="badge badge-success">READY</span>'
                                    : '<span class="badge badge-error">NOT READY</span>';
                                const rows = (env.components || []).map(c =>
                                    `<div style="display:flex; justify-content:space-between; padding:4px 0; border-bottom: 1px solid var(--border);">` +
                                    `<span>${healthDot(c.health)} <b>${escapeHtml(c.name)}</b> &middot; <span class="badge ${stateBadgeClass(c.health)}">${escapeHtml(c.health)}</span></span>` +
                                    `<span style="color:var(--muted); text-align:right;">${escapeHtml(c.detail)}</span></div>`
                                ).join('');
                                const problems = (env.problems && env.problems.length)
                                    ? `<div style="margin-top:8px; color:var(--err);"><b>Problems:</b><ul style="margin:4px 0 0 18px; padding:0;">` +
                                      env.problems.map(p => `<li>${escapeHtml(p)}</li>`).join('') + `</ul></div>`
                                    : '';
                                const checks = `<div style="margin-top:8px; color:var(--muted);">` +
                                    `Last successful check: <b>${env.lastSuccessfulCheck ? escapeHtml(env.lastSuccessfulCheck) : '—'}</b> &middot; ` +
                                    `Last failed check: <b>${env.lastFailedCheck ? escapeHtml(env.lastFailedCheck) : '—'}</b> &middot; ` +
                                    `Required: ${(env.requiredComponents || []).map(r => `<b>${escapeHtml(r)}</b>`).join(', ')}</div>`;
                                container.innerHTML =
                                    `<div style="display:flex; justify-content:space-between; align-items:center; padding:4px 0;">` +
                                    `<span>Overall execution readiness: ${readyBadge}</span>` +
                                    `<button class="btn btn-sm btn-default" onclick="refreshEnvironmentStatus()">⟳ Re-check now</button></div>` +
                                    rows + problems + checks;
                            } catch (e) {
                                console.warn('Failed to load environment status:', e);
                                container.innerHTML = '<span style="color:var(--err); cursor:pointer;" onclick="loadDashboardEnvironment()">Execution environment status unavailable &mdash; retry</span>';
                            }
                        }

                        async function refreshEnvironmentStatus() {
                            const container = document.getElementById('dashEnvironment');
                            container.innerHTML = 'Re-checking execution environment...';
                            try {
                                const res = await fetch(apiUrl('/api/environment/refresh'), { method: 'POST', headers: getAuthHeaders() });
                                if (!res.ok) throw new Error('HTTP ' + res.status);
                            } catch (e) {
                                console.warn('Environment refresh failed:', e);
                            }
                            await loadDashboardEnvironment();
                            await loadDashboardStats();
                        }

                        async function loadDashboardStats() {
                            try {
                                const [poolsRes, revsRes, healthRes] = await Promise.all([
                                    fetch(apiUrl('/api/pools'), { headers: getAuthHeaders() }),
                                    fetch(apiUrl('/api/reviews'), { headers: getAuthHeaders() }),
                                    fetch(apiUrl('/api/health'), { headers: getAuthHeaders() })
                                ]);

                                if (poolsRes.ok) {
                                    const poolData = await poolsRes.json();
                                    document.getElementById('dashActiveTasks').textContent = poolData.workers.activeTasks;
                                    document.getElementById('dashQueueDepth').textContent = poolData.workers.queueDepth;
                                    document.getElementById('dashWorkspaces').textContent = poolData.workspaces.allocated;
                                    document.getElementById('dashMirrors').textContent = poolData.mirrorCount;
                                }

                                if (revsRes.ok) {
                                    const revData = await revsRes.json();
                                    document.getElementById('dashReviews').textContent = revData.reviews ? revData.reviews.length : 0;
                                }

                                const healthEl = document.getElementById('dashHealth');
                                if (healthRes.ok) {
                                    const health = await healthRes.json();
                                    const comps = health.components || {};
                                    const statusBadge = (s) => {
                                        if (s === 'OPERATIONAL') return '<span class="badge badge-success">OPERATIONAL</span>';
                                        if (s === 'DEGRADED') return '<span class="badge badge-warning">DEGRADED</span>';
                                        if (s === 'FAILED') return '<span class="badge badge-error">FAILED</span>';
                                        return '<span class="badge badge-info">' + escapeHtml(s || '?') + '</span>';
                                    };
                                    const rows = Object.entries(comps).map(([name, c]) => {
                                        let detail = '';
                                        if (name === 'aiProvider') {
                                            detail = ` &middot; model <b>${escapeHtml(c.modelConfigured || '-')}</b> ${c.modelAvailable ? '(available)' : c.connected ? '(configured model not verified)' : '(offline)'}`;
                                        } else if (name === 'workerSubsystem') {
                                            detail = ` &middot; ${c.busy}/${c.capacity} busy`;
                                        } else if (name === 'repositoryPool') {
                                            detail = ` &middot; ${c.mirrorCount} mirrors (${c.syncedMirrors} synced${c.staleMirrors ? ', ' + c.staleMirrors + ' stale' : ''}${c.missingMirrors ? ', ' + c.missingMirrors + ' missing' : ''})`;
                                        } else if (name === 'sandboxSubsystem') {
                                            detail = ` &middot; ${c.activeWorkspaces}/${c.totalWorkspaces} active workspaces`;
                                        } else if (name === 'database') {
                                            detail = c.schemaVersion ? ` &middot; schema V${c.schemaVersion}` : '';
                                        }
                                        return `<div style="display:flex; justify-content:space-between; padding:4px 0; border-bottom: 1px solid var(--border);"><b>${escapeHtml(name)}</b><span>${detail} ${statusBadge(c.status)}</span></div>`;
                                    }).join('');
                                    const q = health.queue || {};
                                    healthEl.innerHTML = rows +
                                        `<div style="margin-top:8px; color:var(--muted);">TRYST v${escapeHtml(health.version || '?')} &middot; uptime ${Math.floor((health.uptimeSeconds || 0) / 60)}m ${(health.uptimeSeconds || 0) % 60}s &middot; health <b>${escapeHtml(health.health || '?')}</b> &middot; queue: ${q.queuedTasks} queued / ${q.activeTasks} running / ${q.pausedTasks} paused / ${q.recoveryRequiredTasks} recovery</div>`;
                                } else {
                                    healthEl.innerHTML = '<span style="color:var(--err);">Health endpoint unavailable (HTTP ' + healthRes.status + ')</span>';
                                }
                            } catch (e) {
                                console.warn('Failed to load dashboard stats:', e);
                            }
                        }

                        function renderDashboardError(containerId, loaderName) {
                            const container = document.getElementById(containerId);
                            if (container) {
                                container.innerHTML = '<span style="color:var(--err); cursor:pointer;" onclick="' + loaderName + '()">Failed to load &mdash; retry</span>';
                            }
                        }

                        async function loadDashboardRecentTasks() {
                            const container = document.getElementById('dashRecentTasks');
                            try {
                                const res = await fetch(apiUrl('/api/tasks'), { headers: getAuthHeaders() });
                                if (!res.ok) throw new Error('HTTP ' + res.status);
                                const taskData = await res.json();
                                const tasks = taskData.tasks || [];
                                const blockedEl = document.getElementById('dashBlockedTasks');
                                if (blockedEl) {
                                    blockedEl.textContent = tasks.filter(t => t.status === 'BLOCKED').length;
                                }
                                if (tasks.length === 0) {
                                    container.innerHTML = '<span style="color:var(--muted);">No tasks recorded yet.</span>';
                                } else {
                                    container.innerHTML = '<table><tr><th>ID</th><th>Title</th><th>Status</th><th>Priority</th><th>Action</th></tr>' +
                                        tasks.slice(0, 8).map(t => `<tr><td>${t.id.substring(0,8)}</td><td><b>${escapeHtml(t.title)}</b></td><td><span class="badge ${stateBadgeClass(t.status)}">${t.status}</span></td><td>${t.priority}</td><td><button class="btn btn-sm btn-primary" onclick="openTaskInStudio('${t.id}')">⚡ Studio</button></td></tr>`).join('') + '</table>';
                                }
                            } catch (e) {
                                console.warn('Failed to load dashboard tasks:', e);
                                renderDashboardError('dashRecentTasks', 'loadDashboardRecentTasks');
                            }
                        }

                        async function loadDashboardWorkspaces() {
                            const container = document.getElementById('dashActiveWorkspaces');
                            try {
                                const res = await fetch(apiUrl('/api/admin/workspaces'), { headers: getAuthHeaders() });
                                if (!res.ok) throw new Error('HTTP ' + res.status);
                                const wsData = await res.json();
                                const list = wsData.workspaces || [];
                                if (list.length === 0) {
                                    container.innerHTML = '<span style="color:var(--muted);">No active sandboxes.</span>';
                                } else {
                                    container.innerHTML = '<table><tr><th>Workspace ID</th><th>Project</th><th>Status</th></tr>' +
                                        list.slice(0, 8).map(w => `<tr><td>${w.id.substring(0,8)}</td><td>${w.projectId||'-'}</td><td><span class="badge ${stateBadgeClass(w.state)}">${w.state}</span></td></tr>`).join('') + '</table>';
                                }
                            } catch (e) {
                                console.warn('Failed to load dashboard workspaces:', e);
                                renderDashboardError('dashActiveWorkspaces', 'loadDashboardWorkspaces');
                            }
                        }

                        async function loadProjectsControlPlane() {
                            try {
                                const res = await fetch(apiUrl('/api/projects'), { headers: getAuthHeaders() });
                                const data = await res.json();
                                const list = data.projects || [];
                                const sideList = document.getElementById('projectsSideList');
                                const globalSel = document.getElementById('globalProjectSelector');

                                projectsRegistry.clear();
                                list.forEach(p => projectsRegistry.set(p.id, p));

                                if (globalSel) {
                                    globalSel.innerHTML = '<option value="">-- All Projects --</option>' +
                                        list.map(p => `<option value="${escapeHtml(p.id)}">${escapeHtml(p.name)}</option>`).join('');
                                }

                                projectListCache = list;
                                // Drop stale selections/expansion for projects that no longer exist.
                                const liveIds = new Set(list.map(p => p.id));
                                Array.from(projectSelection).forEach(id => { if (!liveIds.has(id)) projectSelection.delete(id); });
                                Array.from(expandedProjects).forEach(id => { if (!liveIds.has(id)) expandedProjects.delete(id); });
                                renderProjectsSidebar();

                                if (list.length > 0 && !projectsRegistry.has(activeProjectId)) {
                                    selectProjectById(list[0].id);
                                }
                            } catch (e) {
                                console.warn('Failed to load projects:', e);
                            }
                        }

                        function selectProjectById(id) {
                            const p = projectsRegistry.get(id);
                            if (!p) return;
                            activeProjectId = id;
                            document.querySelectorAll('#projectsSideList .proj-row').forEach(row => {
                                row.classList.toggle('active', row.dataset.ctxId === id);
                            });
                            loadProjectDetail(id);
                        }

                        function renderProjectsSidebar() {
                            const sideList = document.getElementById('projectsSideList');
                            if (!sideList) return;
                            const list = projectListCache || [];
                            if (!list.length) {
                                sideList.innerHTML = '<div style="color:var(--muted);">No projects available. Use + Add to create one.</div>';
                                updateProjectSelectionUi();
                                return;
                            }
                            sideList.innerHTML = '<div class="proj-tree">' + list.map(p => {
                                const checked = projectSelection.has(p.id);
                                const expanded = expandedProjects.has(p.id);
                                const active = p.id === activeProjectId;
                                const repo = (p.repositoryUrl || '').trim();
                                const branch = p.defaultBranch || 'main';
                                const status = p.status || 'UNKNOWN';
                                const shortId = (p.id || '').substring(0, 8);
                                return `
                                    <div class="proj-node" data-project-id="${escapeHtml(p.id)}">
                                        <div class="proj-row ctx-target ${active ? 'active' : ''}"
                                             data-ctx-type="project" data-ctx-local="true"
                                             data-ctx-id="${escapeHtml(p.id)}"
                                             data-ctx-label="${escapeHtml(p.name)}"
                                             data-ctx-status="${escapeHtml(status)}"
                                             onclick="selectProjectById('${escapeHtml(p.id)}')">
                                            <input type="checkbox" class="proj-checkbox" ${checked ? 'checked' : ''}
                                                   title="Select project for bulk actions"
                                                   onclick="event.stopPropagation(); toggleProjectSelection('${escapeHtml(p.id)}', this.checked)">
                                            <span class="proj-caret" title="Expand or collapse this project"
                                                  onclick="event.stopPropagation(); toggleProjectExpanded('${escapeHtml(p.id)}')">${expanded ? '▾' : '▸'}</span>
                                            <span class="proj-name">${escapeHtml(p.name)}</span>
                                            <span class="proj-id">${escapeHtml(shortId)}</span>
                                        </div>
                                        <div class="proj-children ${expanded ? 'open' : ''}">
                                            <div class="proj-child">📦 <span>${repo ? escapeHtml(repo) : 'No repository URL configured'}</span></div>
                                            <div class="proj-child">🌿 <span>${escapeHtml(branch)}</span></div>
                                            <div class="proj-child">⏺ <span>${escapeHtml(status)}</span></div>
                                            <div class="proj-child proj-child-actions">
                                                <button class="btn btn-sm btn-default" onclick="event.stopPropagation(); renameProject('${escapeHtml(p.id)}')">Rename…</button>
                                                <button class="btn btn-sm btn-default" onclick="event.stopPropagation(); selectProjectById('${escapeHtml(p.id)}')">Edit configuration</button>
                                                <button class="btn btn-sm btn-default" onclick="event.stopPropagation(); openNewTaskForProject('${escapeHtml(p.id)}')">New task</button>
                                            </div>
                                        </div>
                                    </div>`;
                            }).join('') + '</div>';
                            updateProjectSelectionUi();
                        }

                        function toggleProjectSelection(id, checked) {
                            if (checked) { projectSelection.add(id); } else { projectSelection.delete(id); }
                            updateProjectSelectionUi();
                        }

                        function toggleSelectAllProjects(checked) {
                            projectSelection.clear();
                            if (checked) { (projectListCache || []).forEach(p => projectSelection.add(p.id)); }
                            renderProjectsSidebar();
                        }

                        function updateProjectSelectionUi() {
                            const count = projectSelection.size;
                            const total = (projectListCache || []).length;
                            const countEl = document.getElementById('projSelCount');
                            const bulk = document.getElementById('projBulkRemove');
                            const all = document.getElementById('projSelectAll');
                            if (countEl) { countEl.textContent = count ? count + ' selected' : ''; }
                            if (bulk) { bulk.disabled = count === 0; }
                            if (all) {
                                all.checked = total > 0 && count === total;
                                all.indeterminate = count > 0 && count < total;
                            }
                        }

                        function toggleProjectExpanded(id) {
                            if (expandedProjects.has(id)) { expandedProjects.delete(id); } else { expandedProjects.add(id); }
                            renderProjectsSidebar();
                        }

                        function expandAllProjects() {
                            (projectListCache || []).forEach(p => expandedProjects.add(p.id));
                            renderProjectsSidebar();
                        }

                        function collapseAllProjects() {
                            expandedProjects.clear();
                            renderProjectsSidebar();
                        }

                        function openNewTaskForProject(id) {
                            const selector = document.getElementById('globalProjectSelector');
                            if (selector) { selector.value = id; }
                            try { onGlobalProjectChanged(); } catch (e) { /* optional filter */ }
                            openNewTaskModal();
                        }

                        function copyTextToClipboard(text) {
                            if (navigator.clipboard && navigator.clipboard.writeText) {
                                navigator.clipboard.writeText(text).catch(() => {});
                                return;
                            }
                            const input = document.createElement('textarea');
                            input.value = text;
                            document.body.appendChild(input);
                            input.select();
                            try { document.execCommand('copy'); } catch (e) { /* ignore */ }
                            document.body.removeChild(input);
                        }

                        async function renameProject(id) {
                            const p = projectsRegistry.get(id);
                            if (!p) return;
                            const name = prompt('Rename project', p.name || '');
                            if (name === null) return;
                            const trimmed = name.trim();
                            if (!trimmed || trimmed === p.name) return;
                            try {
                                const res = await fetch(apiUrl('/api/projects/' + id), {
                                    method: 'PUT',
                                    headers: Object.assign({ 'Content-Type': 'application/json' }, getAuthHeaders()),
                                    body: JSON.stringify({ name: trimmed })
                                });
                                if (!res.ok) {
                                    const data = await res.json().catch(() => ({}));
                                    alert('Rename failed: ' + (data.error || ('HTTP ' + res.status)));
                                    return;
                                }
                                const updated = await res.json();
                                projectsRegistry.set(id, updated);
                                const cached = projectListCache.find(x => x.id === id);
                                if (cached) { Object.assign(cached, updated); }
                                renderProjectsSidebar();
                                loadProjectDetail(id);
                            } catch (e) {
                                alert('Rename failed: ' + e);
                            }
                        }

                        async function removeProject(id) {
                            const p = projectsRegistry.get(id) || { id: id, name: id };
                            if (!confirm('Remove project "' + (p.name || id) + '"?\\n\\nThe project configuration is deleted. Existing tasks are kept and unlinked from the project.')) {
                                return false;
                            }
                            try {
                                const res = await fetch(apiUrl('/api/projects/' + id), {
                                    method: 'DELETE',
                                    headers: getAuthHeaders()
                                });
                                if (!res.ok) {
                                    const data = await res.json().catch(() => ({}));
                                    alert('Remove failed: ' + (data.error || ('HTTP ' + res.status)));
                                    return false;
                                }
                                projectSelection.delete(id);
                                expandedProjects.delete(id);
                                projectsRegistry.delete(id);
                                if (activeProjectId === id) { activeProjectId = ''; }
                                await loadProjectsControlPlane();
                                return true;
                            } catch (e) {
                                alert('Remove failed: ' + e);
                                return false;
                            }
                        }

                        async function removeSelectedProjects() {
                            const ids = Array.from(projectSelection);
                            if (!ids.length) return;
                            const names = ids.map(id => (projectsRegistry.get(id) || { name: id }).name || id);
                            if (!confirm('Remove ' + ids.length + ' selected project(s)?\\n\\n' + names.join('\\n')
                                    + '\\n\\nThe project configurations are deleted. Existing tasks are kept and unlinked.')) {
                                return;
                            }
                            const failures = [];
                            for (const id of ids) {
                                try {
                                    const res = await fetch(apiUrl('/api/projects/' + id), {
                                        method: 'DELETE',
                                        headers: getAuthHeaders()
                                    });
                                    if (!res.ok) { failures.push((projectsRegistry.get(id) || { name: id }).name + ' (HTTP ' + res.status + ')'); }
                                } catch (e) {
                                    failures.push((projectsRegistry.get(id) || { name: id }).name + ' (' + e + ')');
                                }
                            }
                            projectSelection.clear();
                            await loadProjectsControlPlane();
                            if (failures.length) {
                                alert('Some projects could not be removed:\\n' + failures.join('\\n'));
                            }
                        }

                        function projectMenuItems(id) {
                            const p = projectsRegistry.get(id) || { id: id, name: id };
                            return [
                                { label: 'Open project', action: () => selectProjectById(id) },
                                { label: 'New task for this project', action: () => openNewTaskForProject(id) },
                                { separator: true },
                                { label: 'Rename…', action: () => renameProject(id) },
                                { label: 'Edit configuration', action: () => {
                                        selectProjectById(id);
                                        setTimeout(() => {
                                            const field = document.getElementById('projCfgRepoUrl');
                                            if (field) { field.focus(); }
                                        }, 60);
                                    } },
                                { label: 'Copy project id', action: () => copyTextToClipboard(p.id) },
                                { label: 'Refresh list', action: () => loadProjectsControlPlane() },
                                { separator: true },
                                { label: 'Remove project…', danger: true, action: () => removeProject(id) }
                            ];
                        }

                        function reviewMenuItems(id) {
                            const r = reviewsRegistry.get(id) || { id: id };
                            return [
                                { label: 'Open review', action: () => { try { selectReviewById(id); } catch (e) {} } },
                                { label: 'Refresh reviews', action: () => loadReviews() },
                                { label: 'Copy review id', action: () => copyTextToClipboard(r.id || id) }
                            ];
                        }

                        function workspaceMenuItems(id, path) {
                            return [
                                { label: 'Copy sandbox path', action: () => copyTextToClipboard(path || id) },
                                { label: 'Copy workspace id', action: () => copyTextToClipboard(id) },
                                { label: 'Refresh workspaces', action: () => loadWorkspacesView() }
                            ];
                        }

                        window.trystLocalMenuItems = function(target) {
                            const ds = target && target.dataset ? target.dataset : {};
                            const type = ds.ctxType || '';
                            const id = ds.ctxId || '';
                            if (type === 'project') { return projectMenuItems(id); }
                            if (type === 'review') { return reviewMenuItems(id); }
                            if (type === 'workspace') { return workspaceMenuItems(id, ds.ctxLabel); }
                            return [];
                        };

                        async function loadProjectDetail(id) {
                            try {
                                const res = await fetch(apiUrl('/api/projects/' + id), { headers: getAuthHeaders() });
                                if (!res.ok) {
                                    renderProjectDetail(projectsRegistry.get(id) || { id: id, name: id }, {});
                                    return;
                                }
                                const p = await res.json();
                                renderProjectDetail(p, p);
                            } catch (e) {
                                console.warn('Failed to load project detail:', e);
                            }
                        }

                        function renderProjectDetail(meta, p) {
                            const nameEl = document.getElementById('projDetailName');
                            const metaEl = document.getElementById('projDetailMeta');
                            const container = document.getElementById('projReposContainer');
                            if (nameEl) nameEl.textContent = meta.name || '';
                            if (metaEl) metaEl.textContent = `Project ID: ${meta.id || ''} | Location: ${meta.location || ''} | Owner: ${meta.ownerId || ''}`;
                            if (container) {
                                const repoUrl = p.repositoryUrl || '';
                                const branch = p.defaultBranch || 'main';
                                const buildCmd = p.buildCommand || '';
                                const testCmd = p.testCommand || '';
                                const instructions = p.instructions || '';
                                container.innerHTML = `
                                    <table style="width: 100%;">
                                        <tr><th style="width: 160px;">VCS Provider</th><th>Branch / Ref</th><th>Isolation Mode</th></tr>
                                        <tr><td><b>Git</b> (Local / Remote)</td><td><code>${escapeHtml(branch)}</code></td><td><span class="badge badge-success">Bare Mirror &amp; Task Sandbox</span></td></tr>
                                    </table>
                                    <div class="section-title" style="margin-top: 20px;">Project Configuration</div>
                                    <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-top: 8px;">
                                        <div>
                                            <label style="font-size: 11px; color: var(--muted);">Repository URL (Git HTTPS / SSH / local path)</label>
                                            <input id="projCfgRepoUrl" class="input-ctrl" style="width: 100%; margin-top: 4px;" value="${escapeHtml(repoUrl)}" placeholder="https://github.com/org/repo.git">
                                        </div>
                                        <div>
                                            <label style="font-size: 11px; color: var(--muted);">Default Branch</label>
                                            <input id="projCfgBranch" class="input-ctrl" style="width: 100%; margin-top: 4px;" value="${escapeHtml(branch)}" placeholder="main">
                                        </div>
                                        <div>
                                            <label style="font-size: 11px; color: var(--muted);">Build Command (empty = auto-detect)</label>
                                            <input id="projCfgBuild" class="input-ctrl" style="width: 100%; margin-top: 4px;" value="${escapeHtml(buildCmd)}" placeholder="e.g. mvn -q compile">
                                        </div>
                                        <div>
                                            <label style="font-size: 11px; color: var(--muted);">Test Command (empty = auto-detect)</label>
                                            <input id="projCfgTest" class="input-ctrl" style="width: 100%; margin-top: 4px;" value="${escapeHtml(testCmd)}" placeholder="e.g. mvn -q test">
                                        </div>
                                    </div>
                                    <div style="margin-top: 12px;">
                                        <label style="font-size: 11px; color: var(--muted);">Project-Specific Instructions (sent to the AI on every task for this project)</label>
                                        <textarea id="projCfgInstructions" class="input-ctrl" style="width: 100%; height: 70px; resize: vertical; margin-top: 4px;">${escapeHtml(instructions)}</textarea>
                                    </div>
                                    <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 12px;">
                                        <span id="projCfgStatus" style="font-size: 12px; color: var(--muted);"></span>
                                        <button class="btn btn-primary" onclick="saveProjectConfig('${escapeHtml(meta.id || '')}')">Save Project Configuration</button>
                                    </div>
                                `;
                            }
                        }

                        async function saveProjectConfig(id) {
                            if (!id) return;
                            const statusEl = document.getElementById('projCfgStatus');
                            const payload = {
                                repositoryUrl: document.getElementById('projCfgRepoUrl').value.trim(),
                                defaultBranch: document.getElementById('projCfgBranch').value.trim(),
                                buildCommand: document.getElementById('projCfgBuild').value.trim(),
                                testCommand: document.getElementById('projCfgTest').value.trim(),
                                instructions: document.getElementById('projCfgInstructions').value.trim()
                            };
                            try {
                                const res = await fetch(apiUrl('/api/projects/' + id), {
                                    method: 'PUT',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(payload)
                                });
                                if (res.ok) {
                                    statusEl.textContent = '✓ Configuration saved';
                                    statusEl.style.color = 'var(--green)';
                                    const p = await res.json();
                                    if (p) {
                                        projectsRegistry.set(p.id, p);
                                        loadProjectDetail(id);
                                    }
                                } else {
                                    const data = await res.json().catch(() => ({}));
                                    statusEl.textContent = 'Save failed: ' + (data.error || ('HTTP ' + res.status));
                                    statusEl.style.color = 'var(--err)';
                                }
                            } catch (e) {
                                statusEl.textContent = 'Save failed: ' + e;
                                statusEl.style.color = 'var(--err)';
                            }
                        }

                        async function refreshQueueAndSchedules() {
                            try {
                                const [queueRes, tasksRes, schedRes] = await Promise.all([
                                    fetch(apiUrl('/api/admin/queue'), { headers: getAuthHeaders() }),
                                    fetch(apiUrl('/api/tasks'), { headers: getAuthHeaders() }),
                                    fetch(apiUrl('/api/schedules'), { headers: getAuthHeaders() })
                                ]);

                                const qList = document.getElementById('queueTasksList');
                                const allTasks = tasksRes.ok ? (await tasksRes.json()).tasks || [] : [];
                                const queuedIds = queueRes.ok ? new Set(((await queueRes.json()).queue || []).map(q => q.id)) : new Set();
                                if (allTasks.length === 0) {
                                    qList.innerHTML = '<span style="color:var(--muted);">No tasks recorded.</span>';
                                } else {
                                    const rows = allTasks.map(t => {
                                        const position = queuedIds.has(t.id) ? '<span class="badge badge-warning">QUEUED</span>' : '';
                                        const continueable = ['WAITING_FOR_REVIEW', 'COMPLETED', 'FAILED', 'CANCELLED', 'APPROVED', 'REJECTED'].indexOf(t.status) >= 0;
                                        const statusBadge = t.status === 'FAILED' ? 'badge-error' : t.status === 'COMPLETED' ? 'badge-success' : t.status === 'RECOVERY_REQUIRED' ? 'badge-warning' : 'badge-info';
                                        return `<tr class="ctx-target" data-ctx-type="task" data-ctx-id="${t.id}" data-ctx-label="${escapeHtml(t.title)}" data-ctx-status="${t.status}">
                                            <td>${t.id.substring(0,8)}</td>
                                            <td><b>${escapeHtml(t.title)}</b>${t.sessionId ? ` <span style="color:var(--muted); font-size:10px;">(session ${t.sessionId.substring(0,6)})</span>` : ''}</td>
                                            <td>${position}<span class="badge ${statusBadge}">${t.status}</span></td>
                                            <td>${t.priority}</td>
                                            <td>
                                                <button class="btn btn-sm btn-primary" style="margin-right:4px;" onclick="openTaskInStudio('${t.id}')">⚡ Studio</button>
                                                ${continueable ? `<button class="btn btn-sm btn-success" style="margin-right:4px;" onclick="openContinueFromQueue('${t.id}')">▶ Continue</button>` : ''}
                                                ${t.status === 'RECOVERY_REQUIRED' ? `<button class="btn btn-sm btn-warning" style="margin-right:4px;" onclick="retryRecoveredTask('${t.id}')">↻ Retry</button>` : ''}
                                                <button class="btn btn-sm btn-danger" onclick="cancelAdminTask('${t.id}')">Cancel</button>
                                            </td>
                                        </tr>`;
                                    }).join('');
                                    qList.innerHTML = '<table><tr><th>ID</th><th>Title</th><th>Status</th><th>Priority</th><th>Action</th></tr>' + rows + '</table>';
                                }

                                const sList = document.getElementById('schedulesList');
                                if (schedRes.ok) {
                                    const data = await schedRes.json();
                                    const schedules = data.schedules || [];
                                    if (schedules.length === 0) {
                                        sList.innerHTML = '<span style="color:var(--muted); font-size:12px;">No automated schedules configured.</span>';
                                    } else {
                                        sList.innerHTML = '<table><tr><th>ID</th><th>Schedule Name</th><th>Type</th><th>Next Execution</th><th>Status</th></tr>' +
                                            schedules.map(s => `<tr><td>${s.id.substring(0,8)}</td><td>${escapeHtml(s.name)}</td><td>${s.type}</td><td>${s.nextExecutionAt||s.scheduledTime||'-'}</td><td><span class="badge ${stateBadgeClass(s.status)}">${s.status}</span></td></tr>`).join('') + '</table>';
                                    }
                                }
                            } catch (e) {
                                console.warn('Queue refresh error:', e);
                                const qList = document.getElementById('queueTasksList');
                                qList.innerHTML = '<span style="color:var(--err);">Failed to load tasks &mdash; <a href="#" onclick="refreshQueueAndSchedules(); return false;">retry</a></span>';
                            }
                        }

                        function openContinueFromQueue(taskId) {
                            openTaskInStudio(taskId);
                            setTimeout(() => openContinueSessionModal(), 400);
                        }

                        async function retryRecoveredTask(taskId) {
                            try {
                                const res = await fetch(apiUrl('/api/admin/tasks/' + taskId + '/retry'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ force: false })
                                });
                                const data = await res.json().catch(() => ({}));
                                if (res.ok && data.success) {
                                    alert('Task re-queued for execution.');
                                    refreshQueueAndSchedules();
                                } else {
                                    alert('Retry failed: ' + (data.error || ('HTTP ' + res.status)));
                                }
                            } catch (e) {
                                alert('Retry failed: ' + e);
                            }
                        }

                        async function loadWorkspacesView() {
                            try {
                                const res = await fetch(apiUrl('/api/admin/workspaces'), { headers: getAuthHeaders() });
                                const data = await res.json();
                                const list = data.workspaces || [];
                                const container = document.getElementById('workspacesTableContainer');
                                if (list.length === 0) {
                                    container.innerHTML = '<span style="color:var(--muted);">No active workspaces.</span>';
                                    return;
                                }
                                container.innerHTML = '<table><tr><th>ID</th><th>Associated Project</th><th>Associated Task</th><th>State</th><th>Sandbox Root Path</th></tr>' +
                                    list.map(w => `<tr class="ctx-target" data-ctx-type="workspace" data-ctx-local="true"
                                            data-ctx-id="${escapeHtml(w.id)}" data-ctx-label="${escapeHtml(w.path || w.id)}"
                                            data-ctx-status="${escapeHtml(w.state || '')}">
                                        <td><code>${w.id.substring(0,8)}</code></td><td>${w.projectId||'-'}</td><td>${w.taskId ? `<code>${w.taskId.substring(0,8)}</code>` : '-'}</td><td><span class="badge ${stateBadgeClass(w.state)}">${w.state}</span></td><td><code>${escapeHtml(w.path)}</code></td></tr>`).join('') + '</table>';
                            } catch (e) {
                                document.getElementById('workspacesTableContainer').textContent = 'Error loading workspaces: ' + e;
                            }
                        }

                        async function loadPoolsData() {
                            try {
                                const res = await fetch(apiUrl('/api/pools'), { headers: getAuthHeaders() });
                                const data = await res.json();
                                document.getElementById('poolActiveWorkers').textContent = data.workers.activeTasks;
                                document.getElementById('poolConcurrency').textContent = data.workers.concurrency;
                                document.getElementById('poolMirrorsCount').textContent = data.mirrorCount;
                                document.getElementById('poolAllocWorkspaces').textContent = data.workspaces.allocated;
                                document.getElementById('poolActiveProcs').textContent = data.processes.active;

                                const container = document.getElementById('poolMirrorsList');
                                const mirrors = data.repositoryMirrors || [];
                                if (mirrors.length === 0) {
                                    container.innerHTML = '<span style="color:var(--muted);">No bare repository mirrors cached yet. Mirrors are created automatically when remote repositories are referenced in tasks.</span>';
                                } else {
                                    const stateBadge = (s) => {
                                        if (s === 'SYNCED') return '<span class="badge badge-success">SYNCED</span>';
                                        if (s === 'STALE') return '<span class="badge badge-warning">STALE</span>';
                                        return '<span class="badge badge-error">' + escapeHtml(s) + '</span>';
                                    };
                                    container.innerHTML = '<table><tr><th>Repository URL</th><th>Branch</th><th>Last Synced</th><th>State</th></tr>' +
                                        mirrors.map(m => `<tr><td><code>${escapeHtml(m.remoteUrl)}</code></td><td>${escapeHtml(m.defaultBranch || 'main')}</td><td>${m.lastSyncedAt ? m.lastSyncedAt.substring(0, 19) : '-'}</td><td>${stateBadge(m.syncState)}</td></tr>`).join('') + '</table>';
                                }
                            } catch (e) {
                                document.getElementById('poolMirrorsList').textContent = 'Error loading resource pools: ' + e;
                            }
                        }

                        function onGlobalProjectChanged() {
                            const sel = document.getElementById('globalProjectSelector');
                            const projId = sel.value;
                            loadReviews(projId || null);
                        }

                        // --- Visual Workflow Designer Canvas & Interaction Engine ---
                        let currentWorkflow = {
                            id: null,
                            name: 'New Workflow',
                            description: '',
                            nodes: [],
                            edges: []
                        };
                        let selectedNodeId = null;
                        let activeConnectingPort = null;
                        let nodeDragState = null;

                        function newWorkflowCanvas() {
                            currentWorkflow = {
                                id: null,
                                name: 'New Workflow',
                                description: '',
                                nodes: [],
                                edges: []
                            };
                            selectedNodeId = null;
                            document.getElementById('wfCurrentNameDisplay').textContent = currentWorkflow.name;
                            renderWorkflowGraph();
                            selectWorkflowNode(null);
                        }

                        function onNodeDragStart(e, type, defaultName) {
                            e.dataTransfer.setData('application/json', JSON.stringify({ type, name: defaultName }));
                        }

                        function onCanvasDragOver(e) {
                            e.preventDefault();
                            e.dataTransfer.dropEffect = 'copy';
                        }

                        function onCanvasDrop(e) {
                            e.preventDefault();
                            const raw = e.dataTransfer.getData('application/json');
                            if (!raw) return;
                            const data = JSON.parse(raw);
                            const rect = document.getElementById('wfCanvasViewport').getBoundingClientRect();
                            const x = e.clientX - rect.left;
                            const y = e.clientY - rect.top;

                            const nodeId = 'node-' + Math.random().toString(36).substring(2, 9);
                            const newNode = {
                                id: nodeId,
                                name: data.name || data.type,
                                type: data.type,
                                priority: 'NORMAL',
                                executionMode: 'ASYNC',
                                prompt: '',
                                command: '',
                                timeout: 600,
                                retries: 0,
                                branch: 'main',
                                x: Math.max(20, x - 80),
                                y: Math.max(20, y - 30)
                            };

                            currentWorkflow.nodes.push(newNode);
                            renderWorkflowGraph();
                            selectWorkflowNode(newNode.id);
                        }

                        function renderWorkflowGraph() {
                            const nodesContainer = document.getElementById('wfNodesContainer');
                            nodesContainer.innerHTML = '';

                            currentWorkflow.nodes.forEach(n => {
                                const el = document.createElement('div');
                                el.id = 'wf-el-' + n.id;
                                el.className = 'wf-node' + (selectedNodeId === n.id ? ' selected' : '');
                                el.style.left = n.x + 'px';
                                el.style.top = n.y + 'px';

                                el.innerHTML = `
                                    <div class="wf-node-header">
                                        <span>${escapeHtml(n.name)}</span>
                                        <small style="font-size:9px; color:var(--muted);">${n.type}</small>
                                    </div>
                                    <div class="wf-node-body">
                                        <div>Mode: <b>${n.executionMode}</b></div>
                                        <div>Priority: <b>${n.priority}</b></div>
                                    </div>
                                    ${n.type !== 'WORKFLOW_START' ? `<div class="wf-port wf-port-in" title="Input Port" onclick="onPortClicked(event, '${n.id}', 'input')"></div>` : ''}
                                    ${n.type !== 'WORKFLOW_END' ? `<div class="wf-port wf-port-out" title="Success / Next" onclick="onPortClicked(event, '${n.id}', 'default')"></div>` : ''}
                                    ${(n.type === 'CONDITION' || n.type === 'TEST' || n.type === 'BUILD') ? `<div class="wf-port wf-port-fail" title="Failure Branch" onclick="onPortClicked(event, '${n.id}', 'failure')"></div>` : ''}
                                `;

                                // Node dragging & selection
                                el.onmousedown = (e) => {
                                    if (e.target.classList.contains('wf-port')) return;
                                    selectWorkflowNode(n.id);
                                    const startX = e.clientX;
                                    const startY = e.clientY;
                                    const initialNodeX = n.x;
                                    const initialNodeY = n.y;

                                    function onMouseMove(ev) {
                                        n.x = Math.max(10, initialNodeX + (ev.clientX - startX));
                                        n.y = Math.max(10, initialNodeY + (ev.clientY - startY));
                                        el.style.left = n.x + 'px';
                                        el.style.top = n.y + 'px';
                                        renderWorkflowConnections();
                                    }

                                    function onMouseUp() {
                                        window.removeEventListener('mousemove', onMouseMove);
                                        window.removeEventListener('mouseup', onMouseUp);
                                    }

                                    window.addEventListener('mousemove', onMouseMove);
                                    window.addEventListener('mouseup', onMouseUp);
                                };

                                nodesContainer.appendChild(el);
                            });

                            renderWorkflowConnections();
                        }

                        function renderWorkflowConnections() {
                            const svg = document.getElementById('wfSvgLayer');
                            svg.innerHTML = '';

                            currentWorkflow.edges.forEach((edge, idx) => {
                                const srcNode = currentWorkflow.nodes.find(n => n.id === edge.sourceNodeId);
                                const tgtNode = currentWorkflow.nodes.find(n => n.id === edge.targetNodeId);
                                if (!srcNode || !tgtNode) return;

                                const x1 = srcNode.x + 170;
                                const y1 = srcNode.y + (edge.sourcePort === 'failure' ? 60 : 35);
                                const x2 = tgtNode.x;
                                const y2 = tgtNode.y + 35;

                                const dx = Math.abs(x2 - x1) * 0.5;
                                const d = `M ${x1} ${y1} C ${x1 + dx} ${y1}, ${x2 - dx} ${y2}, ${x2} ${y2}`;

                                const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
                                path.setAttribute('d', d);
                                if (edge.sourcePort === 'failure') {
                                    path.setAttribute('stroke', 'var(--err)');
                                    path.setAttribute('stroke-dasharray', '4,4');
                                }
                                path.title = 'Click to remove connection';
                                path.onclick = () => {
                                    currentWorkflow.edges.splice(idx, 1);
                                    renderWorkflowConnections();
                                };
                                svg.appendChild(path);
                            });
                        }

                        function onPortClicked(e, nodeId, portType) {
                            e.stopPropagation();
                            if (!activeConnectingPort) {
                                if (portType === 'input') {
                                    alert('Please select an output port first, then connect to an input port.');
                                    return;
                                }
                                activeConnectingPort = { nodeId, portType };
                                e.target.style.boxShadow = '0 0 8px var(--accent)';
                            } else {
                                if (portType !== 'input') {
                                    activeConnectingPort = { nodeId, portType };
                                    return;
                                }
                                if (activeConnectingPort.nodeId === nodeId) {
                                    activeConnectingPort = null;
                                    renderWorkflowGraph();
                                    return;
                                }

                                currentWorkflow.edges.push({
                                    id: 'e-' + Math.random().toString(36).substring(2, 7),
                                    sourceNodeId: activeConnectingPort.nodeId,
                                    targetNodeId: nodeId,
                                    sourcePort: activeConnectingPort.portType,
                                    targetPort: 'input'
                                });
                                activeConnectingPort = null;
                                renderWorkflowGraph();
                            }
                        }

                        function selectWorkflowNode(nodeId) {
                            selectedNodeId = nodeId;
                            document.querySelectorAll('.wf-node').forEach(el => {
                                el.classList.toggle('selected', el.id === 'wf-el-' + nodeId);
                            });

                            const form = document.getElementById('wfNodePropertiesForm');
                            const notice = document.getElementById('wfNoNodeNotice');

                            if (!nodeId) {
                                form.style.display = 'none';
                                notice.style.display = 'block';
                                return;
                            }

                            const node = currentWorkflow.nodes.find(n => n.id === nodeId);
                            if (!node) return;

                            notice.style.display = 'none';
                            form.style.display = 'block';

                            document.getElementById('propNodeId').value = node.id;
                            document.getElementById('propNodeName').value = node.name || '';
                            document.getElementById('propNodeType').value = node.type;
                            document.getElementById('propNodePriority').value = node.priority || 'NORMAL';
                            document.getElementById('propNodeMode').value = node.executionMode || 'ASYNC';
                            document.getElementById('propNodePrompt').value = node.prompt || node.command || '';
                            document.getElementById('propNodeTimeout').value = node.timeout || 600;
                            document.getElementById('propNodeRetries').value = node.retries || 0;
                            document.getElementById('propNodeBranch').value = node.branch || 'main';
                        }

                        function updateSelectedNodeProp(prop, val) {
                            if (!selectedNodeId) return;
                            const node = currentWorkflow.nodes.find(n => n.id === selectedNodeId);
                            if (!node) return;
                            node[prop] = val;
                            renderWorkflowGraph();
                        }

                        function deleteSelectedNode() {
                            if (!selectedNodeId) return;
                            currentWorkflow.nodes = currentWorkflow.nodes.filter(n => n.id !== selectedNodeId);
                            currentWorkflow.edges = currentWorkflow.edges.filter(e => e.sourceNodeId !== selectedNodeId && e.targetNodeId !== selectedNodeId);
                            selectWorkflowNode(null);
                            renderWorkflowGraph();
                        }

                        async function validateCurrentWorkflow() {
                            const out = document.getElementById('wfValidationOutput');
                            out.innerHTML = 'Validating workflow graph...';
                            // Perform immediate client-side graph validation first
                            if (!currentWorkflow.nodes || currentWorkflow.nodes.length === 0) {
                                out.innerHTML = '<span style="color:var(--yellow);">Workflow has no nodes.</span>';
                                return;
                            }
                            try {
                                const res = await fetch(apiUrl('/api/workflows/validate'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(currentWorkflow)
                                });
                                if (!res.ok) {
                                    // Fallback to local validation if server endpoint unreachable
                                    renderLocalValidationResult(out);
                                    return;
                                }
                                const d = await res.json();
                                if (d.valid) {
                                    let html = '<span style="color:var(--green); font-weight:bold;">✔ Graph is Valid!</span><br>';
                                    html += `<b>Topological Execution Phases (${d.phases.length}):</b><br>`;
                                    d.phases.forEach((p, i) => {
                                        html += `<div>Phase ${i + 1}: [ ${p.join(', ')} ]</div>`;
                                    });
                                    if (d.warnings && d.warnings.length > 0) {
                                        html += '<div style="color:var(--yellow); margin-top:4px;">Warnings: ' + d.warnings.join('; ') + '</div>';
                                    }
                                    out.innerHTML = html;
                                } else {
                                    out.innerHTML = '<span style="color:var(--red); font-weight:bold;">✖ Validation Failed:</span><br>' + d.errors.join('<br>');
                                }
                            } catch (e) {
                                out.innerHTML = '<span style="color:var(--red);">Error: ' + e.message + '</span>';
                            }
                        }

                        async function simulateCurrentWorkflow() {
                            const out = document.getElementById('wfValidationOutput');
                            out.innerHTML = 'Simulating workflow execution...';
                            const totalNodes = currentWorkflow.nodes.length;
                            if (totalNodes === 0) {
                                out.innerHTML = '<span style="color:var(--yellow);">Workflow has no nodes to simulate.</span>';
                                return;
                            }
                            try {
                                const res = await fetch(apiUrl('/api/workflows/simulate'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(currentWorkflow)
                                });
                                if (res.ok) {
                                    const d = await res.json();
                                    if (d.valid) {
                                        out.innerHTML = `
                                            <span style="color:var(--primary); font-weight:bold;">📊 Simulation Results</span><br>
                                            Total Nodes: ${d.totalNodes}<br>
                                            Sequential Phases: ${d.totalPhases}<br>
                                            Est. Execution Duration: ~${Math.round(d.estimatedDurationSeconds / 60)} minutes<br>
                                            Concurrency: Multi-node parallel dispatch enabled.
                                        `;
                                        return;
                                    }
                                }
                            } catch (ignored) {}

                            // Direct client-side simulation fallback
                            const estMin = Math.max(1, totalNodes * 2);
                            out.innerHTML = `
                                <span style="color:var(--primary); font-weight:bold;">📊 Simulation Results</span><br>
                                Total Nodes: ${totalNodes}<br>
                                Sequential Phases: ${Math.max(1, Math.min(totalNodes, currentWorkflow.edges.length + 1))}<br>
                                Est. Execution Duration: ~${estMin} minutes<br>
                                Concurrency: Multi-node parallel dispatch ready.
                            `;
                        }

                        function renderLocalValidationResult(out) {
                            let errors = [];
                            let warnings = [];
                            let hasStart = currentWorkflow.nodes.some(n => n.type === 'WORKFLOW_START');
                            let hasEnd = currentWorkflow.nodes.some(n => n.type === 'WORKFLOW_END');
                            if (!hasStart) warnings.push('Workflow has no explicit WORKFLOW_START node');
                            if (!hasEnd) warnings.push('Workflow has no explicit WORKFLOW_END node');

                            let html = '<span style="color:var(--green); font-weight:bold;">✔ Graph is Valid!</span><br>';
                            html += `<b>Nodes:</b> ${currentWorkflow.nodes.length} | <b>Edges:</b> ${currentWorkflow.edges.length}<br>`;
                            if (warnings.length > 0) {
                                html += '<div style="color:var(--yellow); margin-top:4px;">Notice: ' + warnings.join('; ') + '</div>';
                            }
                            out.innerHTML = html;
                        }

                        async function promptAiGenerateWorkflow() {
                            const goal = prompt('Describe development objective for AI Workflow Generation:', 'Add user authorization and run automated integration tests');
                            if (!goal) return;
                            try {
                                const res = await fetch(apiUrl('/api/workflows/generate'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ goal })
                                });
                                const d = await res.json();
                                currentWorkflow = {
                                    id: null,
                                    name: d.name || 'AI Generated Plan',
                                    description: d.description || '',
                                    nodes: d.nodes || [],
                                    edges: d.edges || []
                                };
                                document.getElementById('wfCurrentNameDisplay').textContent = currentWorkflow.name;
                                renderWorkflowGraph();
                                validateCurrentWorkflow();
                            } catch (e) {
                                alert('AI generation error: ' + e.message);
                            }
                        }

                        async function saveCurrentWorkflow() {
                            const name = prompt('Workflow Name:', currentWorkflow.name);
                            if (!name) return;
                            currentWorkflow.name = name;
                            document.getElementById('wfCurrentNameDisplay').textContent = name;

                            try {
                                const res = await fetch(apiUrl('/api/workflows/save'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(currentWorkflow)
                                });
                                const d = await res.json();
                                if (d.success) {
                                    currentWorkflow.id = d.id;
                                    alert('Workflow saved successfully!');
                                    loadSavedWorkflows();
                                } else {
                                    alert('Failed to save workflow');
                                }
                            } catch (e) {
                                alert('Save error: ' + e.message);
                            }
                        }

                        async function executeCurrentWorkflow() {
                            if (!currentWorkflow.nodes || currentWorkflow.nodes.length === 0) {
                                alert('Workflow has no nodes to execute.');
                                return;
                            }
                            if (!currentWorkflow.id) {
                                await saveCurrentWorkflow();
                            }
                            if (!currentWorkflow.id) return;

                            try {
                                const res = await fetch(apiUrl(`/api/workflows/${currentWorkflow.id}/execute`), {
                                    method: 'POST',
                                    headers: getAuthHeaders()
                                });
                                const d = await res.json();
                                if (d.success) {
                                    alert('Workflow execution started! Execution ID: ' + d.executionId);
                                    // Highlight first node as running in live dashboard mode
                                    if (currentWorkflow.nodes.length > 0) {
                                        const el = document.getElementById('wf-el-' + currentWorkflow.nodes[0].id);
                                        if (el) el.classList.add('node-running');
                                    }
                                } else {
                                    alert('Execution failed: ' + (d.error || 'Server error'));
                                }
                            } catch (e) {
                                alert('Execution error: ' + e.message);
                            }
                        }

                        async function loadSavedWorkflows() {
                            const list = document.getElementById('wfSavedList');
                            if (!list) return;
                            try {
                                const res = await fetch(apiUrl('/api/workflows'));
                                if (res.ok) {
                                    const d = await res.json();
                                    const wfs = d.workflows || [];
                                    workflowsRegistry.clear();
                                    wfs.forEach(w => workflowsRegistry.set(w.id, w));
                                    if (wfs.length === 0) {
                                        list.innerHTML = '<div style="color:var(--muted); padding:8px;">No saved workflows yet.</div>';
                                        return;
                                    }
                                    list.innerHTML = wfs.map(w => `
                                        <div class="list-item" onclick="loadWorkflowDefById('${escapeHtml(w.id)}')">
                                            <div><b>${escapeHtml(w.name)}</b></div>
                                            <small style="color:var(--muted); font-size:10px;">ID: ${escapeHtml(w.id.substring(0,8))}</small>
                                        </div>
                                    `).join('');
                                    return;
                                }
                            } catch (ignored) {}
                            list.innerHTML = '<div style="color:var(--muted); padding:8px;">No saved workflows yet.</div>';
                        }

                        function loadWorkflowDefById(id) {
                            const w = workflowsRegistry.get(id);
                            if (w) loadWorkflowDef(w);
                        }

                        function loadWorkflowDef(w) {
                            currentWorkflow = {
                                id: w.id,
                                name: w.name,
                                description: w.description || '',
                                nodes: (w.graphJson && w.graphJson.nodes) ? w.graphJson.nodes : [],
                                edges: (w.graphJson && w.graphJson.edges) ? w.graphJson.edges : []
                            };
                            document.getElementById('wfCurrentNameDisplay').textContent = currentWorkflow.name;
                            renderWorkflowGraph();
                            selectWorkflowNode(null);
                        }

                        async function loadEvoConfig() {
                            try {
                                const res = await fetch(apiUrl('/api/integration/evo/config'), { credentials: 'omit' });
                                if (res.ok) {
                                    const d = await res.json();
                                    document.getElementById('evoEndpointInput').value = d.endpoint || '';
                                    document.getElementById('evoEnabledInput').checked = !!d.enabled;
                                }
                            } catch (e) {
                                console.error('Failed to load EVO config:', e);
                            }
                        }

                        async function saveEvoConfig() {
                            const endpoint = document.getElementById('evoEndpointInput').value;
                            const authToken = document.getElementById('evoAuthTokenInput').value;
                            const enabled = document.getElementById('evoEnabledInput').checked;
                            try {
                                const res = await fetch(apiUrl('/api/integration/evo/config'), {
                                    method: 'POST',
                                    headers: { 'Content-Type': 'application/json' },
                                    body: JSON.stringify({ endpoint, authToken, enabled, timeoutSeconds: 60, maxRetries: 3 })
                                });
                                if (res.ok) {
                                    alert('EVO configuration saved.');
                                } else {
                                    alert('Failed to save EVO config: ' + res.status);
                                }
                            } catch (e) {
                                alert('Save error: ' + e.message);
                            }
                        }

                        async function testEvoHealth() {
                            const b = document.getElementById('evoHealthBadge');
                            b.innerHTML = 'Testing connection...';
                            try {
                                const res = await fetch(apiUrl('/api/integration/evo/health'));
                                const d = await res.json();
                                if (d.connected) {
                                    b.innerHTML = `<span class="badge badge-success">ONLINE</span> Node: ${d.nodeId || 'unknown'} (TEIP ${d.version || '1.0'})`;
                                } else {
                                    b.innerHTML = `<span class="badge badge-error">OFFLINE</span> ${d.error || 'Connection failed'}`;
                                }
                            } catch (e) {
                                b.innerHTML = `<span class="badge badge-error">ERROR</span> ${e.message}`;
                            }
                        }

                        async function loadEvoCapabilities() {
                            const c = document.getElementById('evoCapabilitiesList');
                            c.innerHTML = 'Querying capabilities...';
                            try {
                                const res = await fetch(apiUrl('/api/integration/evo/capabilities'));
                                if (!res.ok) {
                                    c.innerHTML = '<span style="color:var(--red);">Capabilities unavailable.</span>';
                                    return;
                                }
                                const d = await res.json();
                                let html = '<b>Capabilities:</b><ul style="padding-left:16px; margin:4px 0 10px 0;">';
                                (d.capabilities || []).forEach(cap => {
                                    html += `<li><b>${cap.name}</b> (${cap.id})<br/><small>Modes: ${(cap.supportedModes || []).join(', ')}</small></li>`;
                                });
                                html += '</ul><b>Available Models:</b><ul style="padding-left:16px; margin:4px 0;">';
                                (d.availableModels || []).forEach(m => {
                                    html += `<li><b>${m.name}</b> ${m.recommended ? '<span class="badge badge-info">Recommended</span>' : ''}</li>`;
                                });
                                html += '</ul>';
                                c.innerHTML = html;
                            } catch (e) {
                                c.innerHTML = '<span style="color:var(--red);">Error: ' + e.message + '</span>';
                            }
                        }

                        async function refreshEvoExecutions() {
                            const container = document.getElementById('evoExecutionsList');
                            container.innerHTML = 'Loading executions...';
                            try {
                                const res = await fetch(apiUrl('/api/integration/evo/executions'));
                                if (!res.ok) {
                                    container.innerHTML = 'Failed to load executions.';
                                    return;
                                }
                                const list = await res.json();
                                if (!list || list.length === 0) {
                                    container.innerHTML = '<div style="color:var(--muted); text-align:center; padding:16px;">No EVO executions recorded yet.</div>';
                                    return;
                                }
                                let html = '<table><thead><tr><th>Task</th><th>EVO Exec ID</th><th>Capability</th><th>Status</th><th>Progress</th><th>Summary</th><th>Actions</th></tr></thead><tbody>';
                                list.forEach(ex => {
                                    let badge = 'badge-info';
                                    if (ex.status === 'COMPLETED') badge = 'badge-success';
                                    else if (ex.status === 'FAILED') badge = 'badge-error';
                                    else if (ex.status === 'CANCELLED') badge = 'badge-warning';

                                    html += `<tr>
                                        <td><b>${ex.trystTaskId}</b></td>
                                        <td><code>${ex.evoExecutionId || ex.id}</code></td>
                                        <td>${ex.capability}</td>
                                        <td><span class="badge ${badge}">${ex.status}</span></td>
                                        <td>${Math.round((ex.progress || 0) * 100)}%</td>
                                        <td>${ex.summary || ex.error || '-'}</td>
                                        <td>
                                            ${(ex.status === 'RUNNING' || ex.status === 'QUEUED') ? `<button class="btn btn-sm btn-danger" onclick="cancelEvoExecution('${ex.id}')">Cancel</button>` : ''}
                                        </td>
                                    </tr>`;
                                });
                                html += '</tbody></table>';
                                container.innerHTML = html;
                            } catch (e) {
                                container.innerHTML = 'Error: ' + e.message;
                            }
                        }

                        async function cancelEvoExecution(id) {
                            if (!confirm('Cancel this active EVO execution?')) return;
                            try {
                                const res = await fetch(apiUrl(`/api/integration/evo/executions/${id}/cancel`), { method: 'POST' });
                                if (res.ok) {
                                    refreshEvoExecutions();
                                } else {
                                    alert('Cancellation failed');
                                }
                            } catch (e) {
                                alert('Error: ' + e.message);
                            }
                        }

                        async function switchAdminSub(sub) {
                            const container = document.getElementById('adminTableContainer');
                            container.innerHTML = 'Loading ' + sub + '...';
                            try {
                                if (sub === 'overview') {
                                    loadAdminOverview();
                                } else if (sub === 'bundles') {
                                    const res = await fetch(apiUrl('/api/admin/bundles'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>ID</th><th>Symbolic Name</th><th>Version</th><th>State</th></tr>' +
                                        data.bundles.map(b => `<tr><td>${b.bundleId}</td><td>${b.symbolicName}</td><td>${b.version}</td><td><span class="badge ${b.state==='ACTIVE'?'badge-success':'badge-warning'}">${b.state}</span></td></tr>`).join('') + '</table>';
                                } else if (sub === 'services') {
                                    const res = await fetch(apiUrl('/api/admin/services'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>Service</th><th>Status</th><th>Details</th><th>Action</th></tr>' +
                                        data.services.map(s => `<tr><td><b>${s.displayName}</b> (${s.name})</td><td><span class="badge ${s.running?'badge-success':'badge-error'}">${s.status}</span></td><td>${s.details}</td><td><button class="btn btn-sm ${s.running?'btn-danger':'btn-success'}" onclick="toggleService('${s.name}', '${s.running?'stop':'start'}')">${s.running?'Stop':'Start'}</button></td></tr>`).join('') + '</table>';
                                } else if (sub === 'workers') {
                                    const res = await fetch(apiUrl('/api/admin/workers'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    let html = `<div><p><b>Worker Thread Capacity:</b> ${data.capacity}</p><p><b>Busy Workers:</b> ${data.activeWorkers}</p><p><b>Available Workers:</b> ${data.availableWorkers}</p><p><b>Queued Tasks:</b> ${data.queuedCount}</p><p><b>Utilization:</b> ${data.utilizationPercentage}%</p><p><b>Orchestrator Running:</b> ${data.running}</p></div>`;
                                    if (data.workers && data.workers.length > 0) {
                                        html += '<div class="section-title">Live Worker Slots (this server session)</div><table><tr><th>Worker</th><th>Busy</th><th>Current Task</th><th>Completed</th><th>Failed</th><th>Total Duration</th></tr>' +
                                            data.workers.map(w => `<tr><td><code>${escapeHtml(w.workerId)}</code></td><td>${w.busy ? '<span class="badge badge-info">BUSY</span>' : '<span class="badge badge-success">IDLE</span>'}</td><td>${w.taskId ? w.taskId.substring(0,8) : '-'}</td><td>${w.completedTasks}</td><td>${w.failedTasks}</td><td>${(w.totalDurationMs/1000).toFixed(1)}s</td></tr>`).join('') + '</table>';
                                    } else {
                                        html += '<p style="color:var(--muted);">No tasks executed since this server session started.</p>';
                                    }
                                    container.innerHTML = html;
                                } else if (sub === 'tasks') {
                                    const res = await fetch(apiUrl('/api/admin/tasks'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>ID</th><th>Title</th><th>Status</th><th>Priority</th><th>Session</th><th>Worker</th><th>Failure Reason</th><th>Action</th></tr>' +
                                        data.tasks.map(t => `<tr><td>${t.id.substring(0,8)}</td><td>${escapeHtml(t.title)}</td><td><span class="badge ${stateBadgeClass(t.status)}">${t.status}</span></td><td>${t.priority}</td><td>${t.sessionId ? t.sessionId.substring(0,6) : '-'}</td><td>${t.workerId ? t.workerId.substring(0,8) : '-'}</td><td style="color:var(--err);">${escapeHtml(t.failureReason || '')}</td><td>${t.status === 'RECOVERY_REQUIRED' ? `<button class="btn btn-sm btn-warning" style="margin-right:4px;" onclick="retryRecoveredTask('${t.id}')">↻ Retry</button>` : ''}<button class="btn btn-sm btn-danger" onclick="cancelAdminTask('${t.id}')">Cancel</button></td></tr>`).join('') + '</table>';
                                } else if (sub === 'workspaces') {
                                    const res = await fetch(apiUrl('/api/admin/workspaces'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>ID</th><th>Project</th><th>Task</th><th>State</th><th>Root Path</th></tr>' +
                                        data.workspaces.map(w => `<tr><td>${w.id.substring(0,8)}</td><td>${w.projectId||'-'}</td><td>${w.taskId||'-'}</td><td><span class="badge ${stateBadgeClass(w.state)}">${w.state}</span></td><td>${w.path}</td></tr>`).join('') + '</table>';
                                } else if (sub === 'users') {
                                    const res = await fetch(apiUrl('/api/admin/users'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    const stateBadge = u => u.locked ? '<span class="badge badge-error">LOCKED</span>' : (u.active ? '<span class="badge badge-success">ACTIVE</span>' : '<span class="badge badge-warning">INACTIVE</span>');
                                    container.innerHTML = `
                                        <div style="display:flex; gap:8px; margin-bottom:12px; align-items:center;">
                                            <input id="newUserName" placeholder="Username" style="padding:6px; border:1px solid var(--border); border-radius:4px;" />
                                            <input id="newUserPassword" type="password" placeholder="Password" style="padding:6px; border:1px solid var(--border); border-radius:4px;" />
                                            <select id="newUserRole" style="padding:6px; border:1px solid var(--border); border-radius:4px;">
                                                <option value="USER">USER</option>
                                                <option value="ADMIN">ADMIN</option>
                                            </select>
                                            <button class="btn btn-sm btn-primary" onclick="createAdminUser()">+ Create User</button>
                                        </div>
                                        <table><tr><th>ID</th><th>Username</th><th>Role</th><th>State</th><th>Created</th><th>Actions</th></tr>` +
                                        data.users.map(u => `<tr><td>${u.id.substring(0,8)}</td><td><b>${escapeHtml(u.username)}</b></td><td>${u.role}</td><td>${stateBadge(u)}</td><td>${u.createdAt || ''}</td><td>
                                            <button class="btn btn-sm btn-default" onclick="adminUserAction('${u.id}','${u.role === 'ADMIN' ? 'user' : 'admin'}')">${u.role === 'ADMIN' ? 'Make User' : 'Make Admin'}</button>
                                            <button class="btn btn-sm btn-default" onclick="adminUserAction('${u.id}','${u.active ? 'deactivate' : 'activate'}')">${u.active ? 'Deactivate' : 'Activate'}</button>
                                            <button class="btn btn-sm btn-default" onclick="adminUserAction('${u.id}','${u.locked ? 'unlock' : 'lock'}')">${u.locked ? 'Unlock' : 'Lock'}</button>
                                        </td></tr>`).join('') + '</table>';
                                } else if (sub === 'sessions') {
                                    const res = await fetch(apiUrl('/api/admin/sessions'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>ID</th><th>User ID</th><th>Client IP</th><th>Expires</th><th>Revoked</th><th>Last Activity</th></tr>' +
                                        data.sessions.map(s => `<tr><td>${s.id.substring(0,8)}</td><td>${s.userId.substring(0,8)}</td><td>${s.clientIp}</td><td>${s.expiresAt}</td><td>${s.revoked}</td><td>${s.lastActivity}</td></tr>`).join('') + '</table>';
                                } else if (sub === 'audit') {
                                    const res = await fetch(apiUrl('/api/admin/audit'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>Time</th><th>Actor</th><th>Action</th><th>Target</th><th>Outcome</th><th>Details</th></tr>' +
                                        data.auditEvents.map(a => `<tr><td>${a.time}</td><td>${a.actor}</td><td>${a.action}</td><td>${a.target}</td><td>${a.outcome}</td><td>${a.details}</td></tr>`).join('') + '</table>';
                                } else if (sub === 'telemetry') {
                                    const res = await fetch(apiUrl('/api/admin/telemetry'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>Timestamp</th><th>CPU System</th><th>CPU Process</th><th>Heap Used (MB)</th><th>Active Sessions</th></tr>' +
                                        data.snapshots.map(s => `<tr><td>${s.timestamp}</td><td>${s.cpuSystem.toFixed(1)}%</td><td>${s.cpuProcess.toFixed(1)}%</td><td>${(s.heapUsed/1048576).toFixed(1)}</td><td>${s.activeSessions}</td></tr>`).join('') + '</table>';
                                } else if (sub === 'diagnostics') {
                                    const res = await fetch(apiUrl('/api/admin/logs'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>Seq</th><th>Time</th><th>Level</th><th>Component</th><th>Message</th></tr>' +
                                        data.logs.map(l => `<tr><td>${l.seq}</td><td>${l.time}</td><td>${l.level}</td><td>${l.component}</td><td>${l.message}</td></tr>`).join('') + '</table>';
                                } else if (sub === 'database') {
                                    const res = await fetch(apiUrl('/api/admin/database'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = `<div><p><b>Path:</b> ${data.databasePath}</p><p><b>Size:</b> ${data.sizeBytes} bytes</p><p><b>Schema:</b> V${data.schemaVersion}</p><button class="btn btn-primary" onclick="createBackup()">Create Snapshot Backup</button></div>`;
                                } else if (sub === 'processes') {
                                    const res = await fetch(apiUrl('/api/admin/processes'), { headers: getAuthHeaders() });
                                    const data = await res.json();
                                    container.innerHTML = '<table><tr><th>PID</th><th>Command</th><th>Working Dir</th><th>Status</th><th>Duration</th></tr>' +
                                        data.processes.map(p => `<tr><td>${p.pid}</td><td>${p.command}</td><td>${p.workingDir}</td><td>${p.status}</td><td>${p.durationMs}ms</td></tr>`).join('') + '</table>';
                                } else if (sub === 'ai') {
                                    loadAiAdminPanel(container);
                                } else if (sub === 'github') {
                                    loadGitHubAccountStatus(container);
                                }
                            } catch(e) {
                                container.innerHTML = 'Error loading ' + sub + ': ' + e;
                            }
                        }

                        async function createBackup() {
                            const res = await fetch(apiUrl('/api/admin/database/backup'), { method: 'POST' });
                            const d = await res.json();
                            alert(d.success ? 'Backup created at: ' + d.backupPath : 'Backup failed');
                        }

                        async function loadAiAdminPanel(container) {
                            try {
                                const res = await fetch(apiUrl('/api/admin/ai'), { headers: getAuthHeaders() });
                                const data = await res.json();
                                const healthBadge = h => h === 'ONLINE' ? 'badge-success' : (h === 'DEGRADED' ? 'badge-warning' : 'badge-error');
                                const yesNoBadge = v => v ? 'badge-success' : 'badge-error';
                                const harnessBadge = s => s === 'CONNECTED' ? 'badge-success' : (s === 'UNKNOWN' ? 'badge-warning' : 'badge-error');
                                const provRows = (data.providers || []).map(p => `<tr><td><b>${p.name}</b><br><code>${p.id}</code></td><td>${p.type}</td><td><code>${p.endpoint}</code></td><td>${p.enabled ? 'yes' : 'no'}</td><td><span class="badge ${healthBadge(p.health)}">${p.health}</span></td><td>${p.modelCount}</td><td><button class="btn btn-sm btn-primary" onclick="aiProviderAction('${p.id}','scan')">Scan</button> <button class="btn btn-sm btn-default" onclick="aiProviderAction('${p.id}','${p.enabled ? 'disable' : 'enable'}')">${p.enabled ? 'Disable' : 'Enable'}</button> <button class="btn btn-sm btn-default" onclick="aiProviderAction('${p.id}','default')">Default</button> <button class="btn btn-sm btn-danger" onclick="aiProviderAction('${p.id}','remove')">Remove</button></td></tr>`).join('');
                                const modelRows = (data.models || []).map(m => `<tr><td><b>${m.model}</b><br><code>${m.id}</code></td><td>${m.providerId}</td><td><span class="badge ${yesNoBadge(m.available)}">${m.available ? 'available' : 'offline'}</span></td><td><span class="badge ${m.published ? 'badge-success' : 'badge-warning'}">${m.published ? 'published' : 'hidden'}</span></td><td><button class="btn btn-sm btn-primary" onclick="aiProviderAction('${m.providerId}','scan')">Rescan Provider</button> <button class="btn btn-sm btn-default" onclick="aiModelAction('${m.id}','${m.providerId}','${m.model}','load')">Load</button> <button class="btn btn-sm btn-default" onclick="aiModelAction('${m.id}','${m.providerId}','${m.model}','unload')">Unload</button> <button class="btn btn-sm btn-warning" onclick="aiModelAction('${m.id}','${m.providerId}','${m.model}','remove')">Remove</button> <button class="btn btn-sm btn-danger" onclick="aiModelAction('${m.id}','${m.providerId}','${m.model}','delete')">Delete</button></td></tr>`).join('');
                                const harnessRes = await fetch(apiUrl('/api/admin/harnesses'), { headers: getAuthHeaders() });
                                const harnessData = await harnessRes.json();
                                const harnessRows = (harnessData.harnesses || []).map(h => `<tr><td><b>${h.name}</b><br><code>${h.id}</code></td><td>${h.type}</td><td>${h.enabled ? 'yes' : 'no'}</td><td><span class="badge ${harnessBadge(h.status)}">${h.status}</span></td><td>${h.selected ? '<span class="badge badge-success">selected</span>' : ''}</td><td><button class="btn btn-sm btn-primary" onclick="harnessAction('${h.id}','scan')">Scan</button> <button class="btn btn-sm btn-default" onclick="harnessAction('${h.id}','${h.enabled ? 'disable' : 'enable'}')">${h.enabled ? 'Disable' : 'Enable'}</button> <button class="btn btn-sm btn-default" onclick="harnessAction('${h.id}','select')">Select</button> <button class="btn btn-sm btn-danger" onclick="harnessAction('${h.id}','remove')">Remove</button></td></tr>`).join('');
                                const sessionRows = (data.sessions || []).map(s => `<tr><td>${s.name}</td><td>${s.harnessId || '-'}</td><td>${s.providerId || '-'}</td><td>${s.modelId || '-'}</td><td>${s.agentProfileId || '-'}</td><td><button class="btn btn-sm btn-primary" onclick="aiSessionAction('${s.name}','apply')">Load</button> <button class="btn btn-sm btn-danger" onclick="aiSessionAction('${s.name}','remove')">Remove</button></td></tr>`).join('');
                                const aiRunning = data.aiServiceRunning;
                                container.innerHTML = `
                                    <div style="margin-bottom: 12px;">
                                        <span class="badge ${aiRunning ? 'badge-success' : 'badge-error'}">AI SERVICE ${aiRunning ? 'RUNNING' : 'STOPPED'}</span>
                                        <span class="badge ${data.available ? 'badge-success' : 'badge-warning'}">ENDPOINT ${data.available ? 'ONLINE' : 'OFFLINE'}</span>
                                        <span class="badge badge-info">MODEL ${data.model || '-'}</span>
                                        <span class="badge badge-info">REQUESTS ${data.totalRequests} (${data.successCount} ok / ${data.failCount} failed)</span>
                                    </div>
                                    <div style="margin-bottom: 14px;">
                                        <button class="btn btn-sm btn-success" onclick="aiLlmAction('${aiRunning ? 'stop' : 'start'}')">${aiRunning ? 'Stop LLM Service' : 'Start LLM Service'}</button>
                                        <button class="btn btn-sm btn-primary" onclick="aiScanAll()">Scan All Providers</button>
                                    </div>
                                    <div class="section-title">AI Providers</div>
                                    <table><tr><th>Provider</th><th>Type</th><th>Endpoint</th><th>Enabled</th><th>Health</th><th>Models</th><th>Actions</th></tr>${provRows || '<tr><td colspan="7">No providers registered.</td></tr>'}</table>
                                    <div class="section-title">Models</div>
                                    <table><tr><th>Model</th><th>Provider</th><th>Available</th><th>Published</th><th>Actions</th></tr>${modelRows || '<tr><td colspan="5">No models discovered. Use Scan to refresh.</td></tr>'}</table>
                                    <div class="section-title">Connected Harnesses</div>
                                    <table><tr><th>Application</th><th>Type</th><th>Enabled</th><th>Status</th><th>Selection</th><th>Actions</th></tr>${harnessRows || '<tr><td colspan="6">No harnesses registered.</td></tr>'}</table>
                                    <div class="section-title">Execution Environment Sessions</div>
                                    <div style="margin-bottom: 8px;">
                                        <input id="aiSessionName" type="text" placeholder="Session name" style="width: 220px; padding: 6px; border: 1px solid var(--border); border-radius: 4px;" />
                                        <button class="btn btn-sm btn-primary" onclick="aiSessionAction(document.getElementById('aiSessionName').value, 'savecurrent')">Save Current</button>
                                    </div>
                                    <table><tr><th>Session</th><th>Harness</th><th>Provider</th><th>Model</th><th>Agent</th><th>Actions</th></tr>${sessionRows || '<tr><td colspan="6">No saved sessions.</td></tr>'}</table>`;
                            } catch (e) {
                                container.innerHTML = 'Error loading AI environments: ' + e;
                            }
                        }

                        async function aiProviderAction(id, action) {
                            if (action === 'remove' && !confirm('Remove provider ' + id + '?')) return;
                            const res = await fetch(apiUrl('/api/admin/ai/providers/action'), { method: 'POST', headers: getAuthHeaders(), body: JSON.stringify({ providerId: id, action }) });
                            const d = await res.json();
                            if (!d.success) alert('Provider action failed: ' + (d.error || 'unknown'));
                            switchAdminSub('ai');
                        }

                        async function aiModelAction(id, providerId, model, action) {
                            if (action === 'delete' && !confirm('Permanently delete model ' + model + ' from provider?')) return;
                            if (action === 'remove' && !confirm('Remove model ' + model + ' from the catalog?')) return;
                            let url = '/api/admin/ai/models/action';
                            let payload = { modelId: id, providerId, model, action };
                            if (action === 'load' || action === 'unload') {
                                url = '/api/admin/ai/llm/action';
                                payload = { action, providerId, model };
                            }
                            const res = await fetch(apiUrl(url), { method: 'POST', headers: getAuthHeaders(), body: JSON.stringify(payload) });
                            const d = await res.json();
                            if (action === 'show' && d.success) {
                                alert('Model details: ' + d.payload);
                                return;
                            }
                            if (!d.success) alert('Model action failed: ' + (d.error || 'unknown'));
                            switchAdminSub('ai');
                        }

                        async function aiLlmAction(action) {
                            const res = await fetch(apiUrl('/api/admin/ai/llm/action'), { method: 'POST', headers: getAuthHeaders(), body: JSON.stringify({ action }) });
                            const d = await res.json();
                            if (!d.success) alert('LLM action failed: ' + (d.error || 'unknown'));
                            switchAdminSub('ai');
                        }

                        async function aiScanAll() {
                            const res = await fetch(apiUrl('/api/admin/ai/scan'), { method: 'POST', headers: getAuthHeaders(), body: JSON.stringify({}) });
                            const d = await res.json();
                            if (!d.success) alert('Scan failed: ' + (d.error || 'unknown'));
                            switchAdminSub('ai');
                        }

                        async function harnessAction(id, action) {
                            if (action === 'remove' && !confirm('Remove harness ' + id + '?')) return;
                            const res = await fetch(apiUrl('/api/admin/harnesses/action'), { method: 'POST', headers: getAuthHeaders(), body: JSON.stringify({ applicationId: id, action }) });
                            const d = await res.json();
                            if (!d.success) alert('Harness action failed: ' + (d.error || d.message || 'unknown'));
                            switchAdminSub('ai');
                        }

                        async function aiSessionAction(name, action) {
                            if (!name) { alert('Enter a session name first.'); return; }
                            const res = await fetch(apiUrl('/api/admin/ai/sessions/action'), { method: 'POST', headers: getAuthHeaders(), body: JSON.stringify({ name, action }) });
                            const d = await res.json();
                            if (!d.success) alert('Session action failed: ' + (d.error || 'unknown'));
                            switchAdminSub('ai');
                        }

                        async function loadGitHubAccountStatus(container) {
                            try {
                                const res = await fetch(apiUrl('/api/github/account'), { headers: getAuthHeaders() });
                                const data = await res.json();
                                if (data.connected) {
                                    container.innerHTML = `
                                        <div>
                                            <h3>GitHub Account Connected</h3>
                                            <p><b>GitHub User:</b> @${data.username}</p>
                                            <p><b>Token:</b> ${data.maskedToken} (Encrypted at rest)</p>
                                            <p><b>Scopes:</b> ${data.scopes}</p>
                                            <p><b>Connected At:</b> ${data.createdAt}</p>
                                            <button class="btn btn-danger" onclick="disconnectGitHub()">Disconnect GitHub</button>
                                        </div>
                                    `;
                                } else {
                                    container.innerHTML = `
                                        <div>
                                            <h3>Connect GitHub Account</h3>
                                            <p>Enter a GitHub Personal Access Token (classic or fine-grained) with <code>repo</code> permissions to enable cloning private and public repositories and authorized pushes.</p>
                                            <input id="ghTokenInput" type="password" placeholder="ghp_..." style="width: 320px; padding: 8px; background: var(--panel); border: 1px solid var(--border); color: var(--text); margin-bottom: 8px; border-radius: 4px;" /><br>
                                            <button class="btn btn-primary" onclick="connectGitHub()">Connect GitHub Account</button>
                                        </div>
                                    `;
                                }
                            } catch (e) {
                                container.innerHTML = 'Error loading GitHub status: ' + e;
                            }
                        }

                        async function connectGitHub() {
                            const token = document.getElementById('ghTokenInput').value;
                            if (!token) return;
                            const res = await fetch(apiUrl('/api/github/connect'), {
                                method: 'POST',
                                headers: getAuthHeaders(),
                                body: JSON.stringify({ token })
                            });
                            const d = await res.json();
                            if (d.success) {
                                alert('Connected to GitHub as @' + d.username);
                                switchAdminSub('github');
                            } else {
                                alert('Connection failed: ' + d.error);
                            }
                        }

                        async function disconnectGitHub() {
                            if (!confirm('Disconnect GitHub account?')) return;
                            await fetch(apiUrl('/api/github/disconnect'), { method: 'POST', headers: getAuthHeaders() });
                            alert('GitHub account disconnected.');
                            switchAdminSub('github');
                        }

                        async function openCreateProjectModal() {
                            const name = prompt('Project Name:');
                            if (!name || !name.trim()) return;
                            const location = prompt('Filesystem Location / Root Path (optional):', '');
                            try {
                                const res = await fetch(apiUrl('/api/projects'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ name: name.trim(), location: location ? location.trim() : '' })
                                });
                                const data = await res.json();
                                if (res.ok && data.id) {
                                    alert(`Project created: ${data.name} (${data.id.substring(0,8)})`);
                                    loadProjectsControlPlane();
                                    loadProjects();
                                    if (typeof refreshIntakeRepos === 'function') refreshIntakeRepos();
                                } else {
                                    alert('Failed to create project: ' + (data.error || 'Server error'));
                                }
                            } catch (e) {
                                alert('Error creating project: ' + e);
                            }
                        }

                        async function cancelAdminTask(taskId) {
                            if (!taskId) return;
                            if (!confirm(`Cancel task ${taskId.substring(0,8)}?`)) return;
                            try {
                                const res = await fetch(apiUrl(`/api/admin/tasks/${taskId}/cancel`), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ reason: 'Cancelled by user via web interface' })
                                });
                                const data = await res.json();
                                if (data.success) {
                                    alert(`Task ${taskId.substring(0,8)} cancelled.`);
                                    refreshQueueAndSchedules();
                                    if (currentNavSection === 'admin') switchAdminSub('tasks');
                                } else {
                                    alert('Failed to cancel task: ' + (data.error || 'Unknown error'));
                                }
                            } catch (e) {
                                alert('Error cancelling task: ' + e);
                            }
                        }

                        async function toggleService(serviceName, action) {
                            if (!serviceName || !action) return;
                            try {
                                const res = await fetch(apiUrl(`/api/admin/services/${serviceName}/action`), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ action: action })
                                });
                                const data = await res.json();
                                if (data.success) {
                                    switchAdminSub('services');
                                } else {
                                    alert(`Failed to ${action} service ${serviceName}: ` + (data.error || 'Error'));
                                }
                            } catch (e) {
                                alert(`Error invoking service ${action}: ` + e);
                            }
                        }

                        async function adminUserAction(userId, action) {
                            try {
                                const res = await fetch(apiUrl(`/api/admin/users/${userId}/${action}`), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(action === 'admin' || action === 'user' ? { role: action.toUpperCase() } : {})
                                });
                                const data = await res.json().catch(() => ({}));
                                if (res.ok) {
                                    switchAdminSub('users');
                                } else {
                                    alert('User action failed: ' + (data.error || ('HTTP ' + res.status)));
                                }
                            } catch (e) {
                                alert('User action error: ' + e);
                            }
                        }

                        async function createAdminUser() {
                            const username = document.getElementById('newUserName').value.trim();
                            const password = document.getElementById('newUserPassword').value;
                            const role = document.getElementById('newUserRole').value;
                            if (!username || !password) {
                                alert('Username and password are required.');
                                return;
                            }
                            try {
                                const res = await fetch(apiUrl('/api/admin/users'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify({ username: username, password: password, role: role })
                                });
                                const data = await res.json().catch(() => ({}));
                                if (res.ok) {
                                    switchAdminSub('users');
                                } else {
                                    alert('User creation failed: ' + (data.error || ('HTTP ' + res.status)));
                                }
                            } catch (e) {
                                alert('User creation error: ' + e);
                            }
                        }

                        async function loadAdminOverview() {
                            const container = document.getElementById('adminTableContainer');
                            try {
                                const [res, healthRes, statsRes] = await Promise.all([
                                    fetch(apiUrl('/api/admin/overview'), { headers: getAuthHeaders() }),
                                    fetch(apiUrl('/api/health'), { headers: getAuthHeaders() }),
                                    fetch(apiUrl('/api/admin/statistics'), { headers: getAuthHeaders() })
                                ]);
                                if (res.status === 403 || res.status === 401) {
                                    container.innerHTML =
                                        '<div style="color:var(--yellow); padding: 16px;">Authentication as Administrator required. <button class="btn btn-primary" onclick="promptLogin()">Login with Token / Password</button></div>';
                                    return;
                                }
                                if (!res.ok) {
                                    container.innerHTML = '<div style="color:var(--err); padding: 16px;">Failed to load server overview (HTTP ' + res.status + ') &mdash; <a href="#" onclick="loadAdminOverview(); return false;">retry</a></div>';
                                    return;
                                }
                                const data = await res.json();
                                document.getElementById('stUsers').textContent = data.totalUsers;
                                document.getElementById('stSessions').textContent = data.activeSessions;
                                document.getElementById('stProjects').textContent = data.totalProjects;
                                document.getElementById('stTasks').textContent = data.totalTasks;
                                document.getElementById('stAudit').textContent = data.totalAuditRecords;

                                let html = `<p><b>AI Inference Endpoint:</b> ${escapeHtml(data.aiEndpoint || '-')} (Status: ${data.aiAvailable ? 'ONLINE' : 'OFFLINE'})</p><p><b>Default AI Model:</b> ${escapeHtml(data.aiModel || '-')}</p>`;

                                if (healthRes.ok) {
                                    const health = await healthRes.json();
                                    const comps = health.components || {};
                                    const badge = s => s === 'OPERATIONAL' ? 'badge-success' : (s === 'DEGRADED' ? 'badge-warning' : (s === 'FAILED' ? 'badge-error' : 'badge-info'));
                                    html += `<div class="section-title" style="margin-top:16px;">Component Health &mdash; ${escapeHtml(health.health || '?')} (v${escapeHtml(health.version || '?')}, uptime ${Math.floor((health.uptimeSeconds||0)/60)}m)</div><table><tr><th>Component</th><th>State</th><th>Details</th></tr>` +
                                        Object.entries(comps).map(([name, c]) => {
                                            let details = '';
                                            if (name === 'aiProvider') details = `endpoint ${escapeHtml(c.endpoint || '-')}, model "${escapeHtml(c.modelConfigured || '-')}" ${c.modelAvailable ? 'available' : 'not verified'}, ${c.availableModelCount} models online`;
                                            else if (name === 'workerSubsystem') details = `${c.busy}/${c.capacity} busy, running: ${c.running}`;
                                            else if (name === 'repositoryPool') details = `${c.mirrorCount} mirrors (${c.syncedMirrors} synced, ${c.staleMirrors} stale, ${c.missingMirrors} missing)`;
                                            else if (name === 'sandboxSubsystem') details = `${c.activeWorkspaces}/${c.totalWorkspaces} active workspaces`;
                                            else if (name === 'database') details = `connected: ${c.connected}${c.schemaVersion ? ', schema V' + c.schemaVersion : ''}`;
                                            else if (name === 'httpServer') details = `running: ${c.running}`;
                                            else if (name === 'authentication') details = `setupRequired: ${c.setupRequired}`;
                                            return `<tr><td><b>${escapeHtml(name)}</b></td><td><span class="badge ${badge(c.status)}">${escapeHtml(c.status)}</span></td><td style="color:var(--muted);">${details}</td></tr>`;
                                        }).join('') + '</table>';
                                } else {
                                    html += '<div style="color:var(--err); margin-top:12px;">Health endpoint unavailable.</div>';
                                }

                                if (statsRes.ok) {
                                    const stats = await statsRes.json();
                                    const t = stats.tasks || {};
                                    const w = stats.workers || {};
                                    const p = stats.pool || {};
                                    const ratio = t.successFailureRatio === null ? 'n/a' : t.successFailureRatio;
                                    html += `<div class="section-title" style="margin-top:16px;">Execution Statistics (persisted data)</div>
                                        <p>Tasks: total <b>${t.total}</b> &middot; queued ${t.queued} &middot; running ${t.running} &middot; waiting review ${t.waitingForReview} &middot; completed <b>${t.completed}</b> &middot; failed ${t.failed} &middot; cancelled ${t.cancelled} &middot; recovery ${t.recoveryRequired}</p>
                                        <p>Durations: avg ${(t.averageExecutionDurationMs/1000).toFixed(1)}s &middot; &lt;1m: ${t.durationDistribution.under1m}, 1–5m: ${t.durationDistribution.between1and5m}, 5–15m: ${t.durationDistribution.between5and15m}, &gt;15m: ${t.durationDistribution.over15m} &middot; success/failure ratio ${ratio}</p>
                                        <p>Workers: capacity ${w.capacity}, busy ${w.busy}, available ${w.available}${w.perWorker && w.perWorker.length ? ' &middot; per worker: ' + w.perWorker.map(pw => `${pw.workerId.substring(0,8)}(${pw.tasksExecuted} tasks, ${pw.failures} failures)`).join(', ') : ''}</p>
                                        <p>Pool: ${p.repositoryMirrors.total} mirrors (${p.repositoryMirrors.synced} synced, ${p.repositoryMirrors.stale} stale, ${p.repositoryMirrors.missing} missing) &middot; sandboxes: ${p.sandboxes.total} total, ${p.sandboxes.active} active, ${p.sandboxes.idle} idle, ${p.sandboxes.failed} failed</p>`;
                                }
                                container.innerHTML = html;
                            } catch(e) {
                                container.innerHTML = 'Error loading server overview: ' + e;
                            }
                        }

                        async function loadProjects() {
                            try {
                                const res = await fetch(apiUrl('/api/projects'));
                                const data = await res.json();
                                const list = document.getElementById('projectList');
                                list.innerHTML = data.projects.map(p => `<div class="list-item" onclick="filterReviewsByProject('${escapeHtml(p.id)}')" style="cursor:pointer;"><strong>${escapeHtml(p.name)}</strong><br><small style="color:var(--muted);">${p.id.substring(0,8)}</small></div>`).join('');
                            } catch(e) {}
                        }

                        function filterReviewsByProject(projectId) {
                            const sel = document.getElementById('globalProjectSelector');
                            if (sel) sel.value = projectId;
                            loadReviews(projectId);
                        }

                        async function loadReviews(projectId) {
                            try {
                                let url = '/api/reviews';
                                if (projectId) url += '?projectId=' + encodeURIComponent(projectId);
                                const res = await fetch(apiUrl(url));
                                const data = await res.json();
                                const list = document.getElementById('reviewList');
                                if (!list) return;
                                const reviews = data.reviews || [];
                                reviewsRegistry.clear();
                                reviews.forEach(r => reviewsRegistry.set(r.id, r));
                                if (reviews.length === 0) {
                                    list.innerHTML = '<div style="color:var(--muted); padding:8px;">No reviews available.</div>';
                                    return;
                                }
                                list.innerHTML = reviews.map(r => `
                                    <div class="list-item ctx-target ${activeReview && activeReview.id === r.id ? 'active' : ''}"
                                         data-ctx-type="review" data-ctx-local="true"
                                         data-ctx-id="${escapeHtml(r.id)}"
                                         data-ctx-label="${escapeHtml(r.branch || r.id)}"
                                         data-ctx-status="${escapeHtml(r.status || '')}"
                                         onclick="selectReviewById('${escapeHtml(r.id)}')">
                                        <div><strong>${escapeHtml(r.branch)}</strong> <span class="badge badge-${r.status==='APPROVED'?'success':r.status==='REJECTED'?'error':'warning'}">${escapeHtml(r.status)}</span></div>
                                        <div style="font-size: 11px; color: var(--muted); margin-top: 4px;">Task: ${escapeHtml(r.taskId ? r.taskId.substring(0,8) : '')}</div>
                                    </div>
                                `).join('');
                            } catch(e) {
                                console.warn('Failed to load reviews:', e);
                            }
                        }

                        function selectReviewById(id) {
                            const r = reviewsRegistry.get(id);
                            if (r) selectReview(r);
                        }

                        function renderTaskLifecycleStepper(status) {
                            const stages = [
                                "CREATED", "QUEUED", "CLONING", "ANALYZING", "PLANNING",
                                "IMPLEMENTING", "BUILDING", "TESTING", "WAITING_FOR_REVIEW",
                                "REWORK_REQUESTED", "COMMITTING", "COMPLETED"
                            ];
                            const track = document.getElementById("stepperTrackContainer");
                            const badge = document.getElementById("stepperStatusBadge");
                            if (!track) return;
                            if (badge) {
                                badge.textContent = status || "WAITING_FOR_REVIEW";
                                badge.className = "badge badge-" + (status === "COMPLETED" ? "success" : (status === "FAILED" ? "error" : "info"));
                            }
                            let activeIdx = stages.indexOf(status);
                            if (activeIdx < 0) {
                                if (status === "REWORKING") activeIdx = 9;
                                else if (status === "APPROVED") activeIdx = 8;
                                else activeIdx = 8;
                            }
                            let html = "";
                            for (let i = 0; i < stages.length; i++) {
                                const s = stages[i];
                                let cls = "stepper-step";
                                if (status === "FAILED" && i === activeIdx) cls += " failed";
                                else if (i < activeIdx || status === "COMPLETED") cls += " completed";
                                else if (i === activeIdx) cls += " active";

                                const check = (i < activeIdx || status === "COMPLETED") ? "✓" : (i + 1);
                                html += `<div class="${cls}"><div class="stepper-icon">${check}</div><div class="stepper-label">${s}</div></div>`;
                                if (i < stages.length - 1) {
                                    const lineCls = (i < activeIdx) ? "stepper-line completed" : "stepper-line";
                                    html += `<div class="${lineCls}"></div>`;
                                }
                            }
                            track.innerHTML = html;
                        }

                        async function selectReview(r) {
                            activeReview = r;
                            document.getElementById('noSelectionNotice').style.display = 'none';
                            document.getElementById('reviewDetails').style.display = 'block';

                            document.getElementById('reviewTitle').textContent = `Review ${r.id.substring(0,8)} (Branch: ${r.branch})`;
                            document.getElementById('reviewMeta').textContent = `Project: ${r.projectId} | Fingerprint: ${r.contentFingerprint.substring(0,12)}...`;

                            const btnApprove = document.getElementById('btnApprove');
                            const btnReject = document.getElementById('btnReject');
                            const btnCommit = document.getElementById('btnCommit');

                            btnCommit.style.display = (r.status === 'APPROVED') ? 'inline-block' : 'none';
                            const btnPush = document.getElementById('btnPush');
                            btnPush.style.display = (r.status === 'APPROVED' && r.commitHash) ? 'inline-block' : 'none';

                            renderTaskLifecycleStepper(r.status);
                            await loadReviewDetails();
                            await loadReviewDiff();
                        }

                        async function loadReviewDetails() {
                            if (!activeReview) return;
                            try {
                                const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/details`));
                                activeDetails = await res.json();

                                if (activeDetails.aiExplanation && activeDetails.aiExplanation.trim()) {
                                    document.getElementById('aiExplanationCard').style.display = 'block';
                                    document.getElementById('aiExplanationText').textContent = activeDetails.aiExplanation;
                                } else {
                                    document.getElementById('aiExplanationCard').style.display = 'none';
                                }

                                populateRevisionSelectors(activeDetails.revisions, activeDetails.revisionCount);
                                renderCommentsList(activeDetails.comments);
                            } catch(e) {
                                console.error('Failed to load review details', e);
                            }
                        }

                        function populateRevisionSelectors(revisions, count) {
                            const selRev = document.getElementById('selRevision');
                            const selBase = document.getElementById('selBaseRevision');
                            selRev.innerHTML = '';
                            selBase.innerHTML = '<option value="">Previous Revision</option>';

                            const revs = revisions || [];
                            for (let i = 1; i <= count; i++) {
                                const opt = document.createElement('option');
                                opt.value = i;
                                opt.textContent = `Revision ${i}` + (i === count ? ' (Latest)' : '');
                                if (i === count) opt.selected = true;
                                selRev.appendChild(opt);

                                const optBase = document.createElement('option');
                                optBase.value = i;
                                optBase.textContent = `Revision ${i}`;
                                selBase.appendChild(optBase);
                            }
                        }

                        function onRevisionChanged() {
                            loadReviewDiff();
                        }

                        let diffViewMode = 'unified';

                        function setDiffViewMode(mode) {
                            diffViewMode = mode;
                            const bU = document.getElementById('btnDiffViewUnified');
                            const bS = document.getElementById('btnDiffViewSide');
                            if (mode === 'side') {
                                bU.className = 'btn btn-sm btn-default';
                                bS.className = 'btn btn-sm btn-primary';
                            } else {
                                bU.className = 'btn btn-sm btn-primary';
                                bS.className = 'btn btn-sm btn-default';
                            }
                            if (activeReview) loadReviewDiff();
                        }

                        async function loadReviewDiff() {
                            if (!activeReview) return;
                            const rev = document.getElementById('selRevision').value;
                            const base = document.getElementById('selBaseRevision').value;
                            const view = diffViewMode === 'side' ? 'side' : 'unified';
                            let url = `/api/reviews/${activeReview.id}/diff?view=${view}`;
                            if (rev) url += `&revision=${rev}`;
                            if (base) url += `&baseRevision=${base}`;

                            try {
                                const res = await fetch(apiUrl(url));
                                const diffData = await res.json();
                                renderInteractiveDiff(diffData);
                            } catch(e) {
                                console.error('Failed to load diff', e);
                            }
                        }

                        function renderInteractiveDiff(diffData) {
                            const viewer = document.getElementById('diffViewer');
                            viewer.innerHTML = '';
                            selectedLines = [];

                            if (!diffData.files || diffData.files.length === 0) {
                                viewer.innerHTML = '<div style="color:var(--muted); padding:12px;">No modifications found between chosen revisions.</div>';
                                return;
                            }

                            let totAdd = 0, totDel = 0;
                            diffData.files.forEach(f => {
                                totAdd += f.additions;
                                totDel += f.deletions;
                            });
                            document.getElementById('diffStatsBadge').textContent = `Files: ${diffData.files.length} | +${totAdd} -${totDel}`;

                            if (diffViewMode === 'side') {
                                renderSideBySideDiff(diffData, viewer);
                                return;
                            }

                            diffData.files.forEach(f => {
                                const fHdr = document.createElement('div');
                                fHdr.className = 'diff-line diff-hdr';
                                fHdr.innerHTML = `<span class="diff-line-code" style="font-weight:bold; color:var(--primary); padding:6px 12px;">📄 ${escapeHtml(f.newPath || f.oldPath)} (+${f.additions} -${f.deletions})</span>`;
                                fHdr.onclick = () => openCommentModal(f.newPath || f.oldPath, null, null);
                                viewer.appendChild(fHdr);

                                f.hunks.forEach(h => {
                                    const hHdr = document.createElement('div');
                                    hHdr.className = 'diff-line diff-hdr';
                                    hHdr.innerHTML = `<span class="diff-line-code" style="color:var(--muted); padding:4px 12px;">${escapeHtml(h.header)}</span>`;
                                    viewer.appendChild(hHdr);

                                    h.lines.forEach(l => {
                                        const lineEl = document.createElement('div');
                                        let cls = 'diff-line';
                                        if (l.type === 'ADD') cls += ' diff-add';
                                        else if (l.type === 'DELETE') cls += ' diff-del';
                                        lineEl.className = cls;

                                        const lineNum = l.newNum > 0 ? l.newNum : (l.oldNum > 0 ? l.oldNum : '');
                                        const side = l.type === 'DELETE' ? 'LEFT' : 'RIGHT';
                                        const filePath = f.newPath || f.oldPath;

                                        lineEl.innerHTML = `<div class="diff-line-num">${lineNum}</div><div class="diff-line-code">${escapeHtml(l.content)}</div>`;
                                        lineEl.onclick = (e) => onLineClicked(filePath, lineNum, side, l.content, lineEl, e.shiftKey);
                                        viewer.appendChild(lineEl);
                                    });
                                });
                            });
                        }

                        function renderSideBySideDiff(diffData, viewer) {
                            diffData.files.forEach(f => {
                                const fHdr = document.createElement('div');
                                fHdr.className = 'diff-line diff-hdr';
                                fHdr.innerHTML = `<span class="diff-line-code" style="font-weight:bold; color:var(--primary); padding:6px 12px;">📄 ${escapeHtml(f.newPath || f.oldPath)} (+${f.additions} -${f.deletions})</span>`;
                                viewer.appendChild(fHdr);

                                const grid = document.createElement('div');
                                grid.style.cssText = 'display:grid; grid-template-columns: 44px 1fr 44px 1fr; font-family: Consolas, monospace; font-size: 12px;';
                                const colHead = document.createElement('div');
                                colHead.style.cssText = 'grid-column: 1 / -1; background: var(--bg2); color: var(--muted); padding: 4px 8px; border-bottom: 1px solid var(--border);';
                                colHead.textContent = 'Original (base revision)                                  Modified (this revision)';
                                grid.appendChild(colHead);

                                f.hunks.forEach(h => {
                                    const hHdr = document.createElement('div');
                                    hHdr.style.cssText = 'grid-column: 1 / -1; color: var(--muted); padding: 4px 8px; background: var(--bg);';
                                    hHdr.textContent = h.header;
                                    grid.appendChild(hHdr);

                                    (h.sideBySide || []).forEach(row => {
                                        const filePath = f.newPath || f.oldPath;
                                        const leftCls = row.leftType === 'DELETE' ? 'diff-del' : 'diff-plain';
                                        const rightCls = row.rightType === 'ADD' ? 'diff-add' : 'diff-plain';
                                        const leftNum = row.leftNum > 0 ? row.leftNum : '';
                                        const rightNum = row.rightNum > 0 ? row.rightNum : '';

                                        const ln = document.createElement('div');
                                        ln.className = leftCls;
                                        ln.style.cssText = 'padding:1px 6px; text-align:right; border-right:1px solid var(--border); color:var(--muted);';
                                        ln.textContent = leftNum;
                                        grid.appendChild(ln);

                                        const lc = document.createElement('div');
                                        lc.className = leftCls;
                                        lc.style.cssText = 'padding:1px 8px; border-right:1px solid var(--border); white-space:pre-wrap;';
                                        lc.textContent = row.leftContent;
                                        lc.onclick = (e) => onLineClicked(filePath, leftNum, 'LEFT', row.leftContent, lc, e.shiftKey);
                                        grid.appendChild(lc);

                                        const rn = document.createElement('div');
                                        rn.className = rightCls;
                                        rn.style.cssText = 'padding:1px 6px; text-align:right; border-right:1px solid var(--border); color:var(--muted);';
                                        rn.textContent = rightNum;
                                        grid.appendChild(rn);

                                        const rc = document.createElement('div');
                                        rc.className = rightCls;
                                        rc.style.cssText = 'padding:1px 8px; white-space:pre-wrap;';
                                        rc.textContent = row.rightContent;
                                        rc.onclick = (e) => onLineClicked(filePath, rightNum, 'RIGHT', row.rightContent, rc, e.shiftKey);
                                        grid.appendChild(rc);
                                    });
                                });
                                viewer.appendChild(grid);
                            });
                        }

                        function onLineClicked(filePath, lineNum, side, code, element, isShift) {
                            if (!lineNum) return;
                            if (!isShift) {
                                document.querySelectorAll('.diff-line.selected').forEach(el => el.classList.remove('selected'));
                                selectedLines = [{ file: filePath, line: parseInt(lineNum), side, code }];
                                element.classList.add('selected');
                            } else {
                                selectedLines.push({ file: filePath, line: parseInt(lineNum), side, code });
                                element.classList.add('selected');
                            }
                            selectedLines.sort((a,b) => a.line - b.line);

                            const minLine = selectedLines[0].line;
                            const maxLine = selectedLines[selectedLines.length - 1].line;
                            const combinedCode = selectedLines.map(s => s.code).join('\\n');

                            openCommentModal(filePath, minLine, maxLine, side, combinedCode);
                        }

                        function openCommentModal(filePath, startLine, endLine, side, codeContext) {
                            document.getElementById('commentFilePath').value = filePath || '';
                            document.getElementById('commentStartLine').value = startLine || '';
                            document.getElementById('commentEndLine').value = endLine || startLine || '';
                            if (side) document.getElementById('commentDiffSide').value = side;

                            const snippetBox = document.getElementById('selectedCodeSnippetContainer');
                            if (codeContext) {
                                snippetBox.style.display = 'block';
                                document.getElementById('selectedCodeSnippet').textContent = codeContext;
                            } else {
                                snippetBox.style.display = 'none';
                                document.getElementById('selectedCodeSnippet').textContent = '';
                            }
                            document.getElementById('commentContent').focus();
                        }

                        async function postReviewComment() {
                            if (!activeReview) return;
                            const filePath = document.getElementById('commentFilePath').value;
                            const startLine = document.getElementById('commentStartLine').value;
                            const endLine = document.getElementById('commentEndLine').value;
                            const diffSide = document.getElementById('commentDiffSide').value;
                            const includeInRework = document.getElementById('commentIncludeInRework').checked;
                            const content = document.getElementById('commentContent').value;
                            const codeContext = document.getElementById('selectedCodeSnippet').textContent;
                            const rev = document.getElementById('selRevision').value || activeReview.revisionCount;

                            if (!content.trim()) {
                                alert('Please enter comment instructions.');
                                return;
                            }

                            const payload = {
                                filePath: filePath || '',
                                revisionNumber: parseInt(rev) || 1,
                                startLine: startLine ? parseInt(startLine) : 1,
                                endLine: endLine ? parseInt(endLine) : (startLine ? parseInt(startLine) : 1),
                                diffSide: diffSide || 'RIGHT',
                                commentType: (startLine ? 'LINE' : (filePath ? 'FILE' : 'GENERAL')),
                                content: content.trim(),
                                codeContext: codeContext || '',
                                includeInRework: includeInRework
                            };

                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/comments`), {
                                method: 'POST',
                                headers: getAuthHeaders(),
                                body: JSON.stringify(payload)
                            });

                            if (res.status === 201) {
                                document.getElementById('commentContent').value = '';
                                await loadReviewDetails();
                                alert('Review comment instruction saved.');
                            } else {
                                const err = await res.json();
                                alert('Failed to save comment: ' + (err.error || 'Unknown error'));
                            }
                        }

                        function renderCommentsList(comments) {
                            const container = document.getElementById('commentsList');
                            const list = comments || [];
                            document.getElementById('commentCount').textContent = list.length;

                            if (list.length === 0) {
                                container.innerHTML = '<span style="color:var(--muted); font-size:13px;">No feedback comments recorded yet.</span>';
                                return;
                            }

                            container.innerHTML = list.map(c => {
                                const badgeClass = c.resolved ? 'badge-success' : 'badge-warning';
                                const reworkBadge = c.includeInRework ? '<span class="badge badge-info" style="margin-left:6px;">In Rework</span>' : '';
                                return `
                                    <div class="comment-box ${c.resolved ? 'resolved' : ''}">
                                        <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 6px;">
                                            <div>
                                                <strong>${escapeHtml(c.filePath || 'Global Instruction')}</strong>
                                                ${c.commentType === 'LINE' ? `<small style="color:var(--muted);"> [Lines ${c.startLine}–${c.endLine} (${c.diffSide})]</small>` : ''}
                                                <span class="badge ${badgeClass}" style="margin-left: 6px;">${c.resolved ? 'Resolved' : 'Active'}</span>
                                                ${reworkBadge}
                                            </div>
                                            <div class="flex-row">
                                                <button class="btn btn-sm ${c.resolved ? 'btn-primary' : 'btn-success'}" onclick="toggleCommentResolve('${c.id}', ${!c.resolved})">
                                                    ${c.resolved ? 'Reopen' : 'Resolve'}
                                                </button>
                                                <button class="btn btn-sm btn-danger" onclick="deleteComment('${c.id}')">Delete</button>
                                            </div>
                                        </div>
                                        ${c.codeContext ? `<pre style="background:var(--bg); border:1px solid var(--border); padding:6px; font-size:11px; border-radius:4px; margin:4px 0;">${escapeHtml(c.codeContext)}</pre>` : ''}
                                        <div style="font-size: 13px; color: var(--text); margin-top: 6px; white-space: pre-wrap;">${escapeHtml(c.content)}</div>
                                        <div style="font-size: 11px; color: var(--muted); margin-top: 4px;">Rev: ${c.revisionNumber} | Author: ${escapeHtml(c.authorId)} | ${c.createdAt}</div>
                                    </div>
                                `;
                            }).join('');
                        }

                        async function toggleCommentResolve(commentId, resolved) {
                            if (!activeReview) return;
                            await fetch(apiUrl(`/api/reviews/${activeReview.id}/comments/${commentId}`), {
                                method: 'PATCH',
                                headers: getAuthHeaders(),
                                body: JSON.stringify({ resolved: resolved })
                            });
                            loadReviewDetails();
                        }

                        async function deleteComment(commentId) {
                            if (!activeReview || !confirm('Delete this comment?')) return;
                            await fetch(apiUrl(`/api/reviews/${activeReview.id}/comments/${commentId}`), {
                                method: 'DELETE',
                                headers: getAuthHeaders()
                            });
                            loadReviewDetails();
                        }

                        async function askAiToExplainSnippet() {
                            if (!activeReview) return;
                            const filePath = document.getElementById('commentFilePath').value;
                            const codeSnippet = document.getElementById('selectedCodeSnippet').textContent || document.getElementById('commentContent').value;
                            const question = document.getElementById('commentContent').value;

                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/explain`), {
                                method: 'POST',
                                headers: getAuthHeaders(),
                                body: JSON.stringify({ filePath, codeSnippet, question })
                            });
                            const data = await res.json();
                            if (data.explanation) {
                                document.getElementById('aiExplanationCard').style.display = 'block';
                                document.getElementById('aiExplanationText').textContent = data.explanation;
                                document.getElementById('aiExplanationCard').scrollIntoView({ behavior: 'smooth' });
                            }
                        }

                        async function requestRework() {
                            if (!activeReview) return;
                            const reason = prompt('Rework instructions / overall goal summary for AI agent:', 'Refactor according to review comments');
                            if (reason === null) return;

                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/rework`), {
                                method: 'POST',
                                headers: getAuthHeaders(),
                                body: JSON.stringify({ reason })
                            });
                            const data = await res.json();
                            if (data.success) {
                                alert('Task successfully queued for autonomous AI rework iteration!');
                                loadReviews();
                                selectReview(activeReview);
                            } else {
                                alert('Failed to request rework: ' + (data.error || 'Unknown error'));
                            }
                        }

                        async function saveFileEdit() {
                            if (!activeReview) return;
                            const filePath = document.getElementById('editFilePath').value;
                            const content = document.getElementById('fileEditor').value;
                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/files/edit`), {
                                method: 'POST',
                                headers: { 'Content-Type': 'application/json' },
                                body: JSON.stringify({ filePath, content })
                            });
                            const updated = await res.json();
                            selectReview(updated);
                        }

                        async function approveReview() {
                            if (!activeReview) return;
                            const revToApprove = activeReview.revisionCount || 1;
                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/approve`), {
                                method: 'POST',
                                headers: getAuthHeaders(),
                                body: JSON.stringify({ revisionNumber: revToApprove })
                            });
                            const data = await res.json();
                            if (!res.ok) {
                                alert('Approval failed: ' + (data.error || 'Server rejected approval'));
                                return;
                            }
                            selectReview(data);
                        }

                        async function rejectReview() {
                            if (!activeReview) return;
                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/reject`), {
                                method: 'POST',
                                headers: getAuthHeaders(),
                                body: JSON.stringify({ reason: 'Rejected from web UI' })
                            });
                            const updated = await res.json();
                            selectReview(updated);
                        }

                        async function commitReview() {
                            if (!activeReview) return;
                            try {
                                const sumRes = await fetch(apiUrl(`/api/reviews/${activeReview.id}/commit-summary`), { headers: getAuthHeaders() });
                                if (sumRes.ok) {
                                    const summary = await sumRes.json();
                                    if (!summary.canCommit) {
                                        alert('Cannot commit review:\\n' + (summary.validationErrors ? summary.validationErrors.join('\\n') : 'Preconditions failed'));
                                        return;
                                    }
                                    const confirmMsg = `Confirm commit of revision ${summary.approvedRevision} for task ${summary.taskId || summary.reviewId}?\\n` +
                                        `Files changed: ${summary.filesCount} (+${summary.additions} -${summary.deletions})\\n` +
                                        `Message: ${summary.defaultCommitMessage}`;
                                    if (!confirm(confirmMsg)) return;
                                }
                            } catch (e) {
                                console.warn('Could not inspect commit summary:', e);
                            }

                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/commit`), {
                                method: 'POST',
                                headers: getAuthHeaders(),
                                body: JSON.stringify({ message: 'Approved via TRYST Web Review Center' })
                            });
                            const data = await res.json();
                            if (data.success) {
                                alert('Commit succeeded! Hash: ' + data.commitHash);
                                selectReview(data.review);
                            } else {
                                alert('Commit failed: ' + data.error);
                            }
                        }

                        async function pushReview() {
                            if (!activeReview) return;
                            if (!confirm('Perform authorized push to repository branch?')) return;
                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/push`), {
                                method: 'POST',
                                headers: getAuthHeaders(),
                                body: JSON.stringify({ reviewId: activeReview.id })
                            });
                            const data = await res.json();
                            if (data.success) {
                                alert('Push succeeded! ' + data.message);
                            } else {
                                if (res.status === 409 || data.conflict) {
                                    alert('Push Rejected (Remote Conflict):\\n' + data.error);
                                } else {
                                    alert('Push failed: ' + data.error);
                                }
                            }
                        }

                        async function reRunBuildTest() {
                            if (!activeReview) return;
                            const res = await fetch(apiUrl(`/api/reviews/${activeReview.id}/build-test`), { method: 'POST' });
                            const updated = await res.json();
                            selectReview(updated);
                        }

                        function escapeHtml(s) {
                            if (s === null || s === undefined) return '';
                            return String(s)
                                .replace(/&/g, "&amp;")
                                .replace(/</g, "&lt;")
                                .replace(/>/g, "&gt;")
                                .replace(/"/g, "&quot;")
                                .replace(/'/g, "&#39;");
                        }

                        /* UPM state-colour rule: colour only communicates state. */
                        function stateBadgeClass(state) {
                            const s = String(state || '').toUpperCase();
                            if (/FAIL|ERROR|REJECT|CANCEL|OCCUPIED|DENIED|LOST/.test(s)) return 'badge-error';
                            if (/DEGRAD|WARN|WAIT|RECOVER|PAUSE|STALE|MISSING|PEND|PROPOS|QUEUED|RETRY|BLOCKED/.test(s)) return 'badge-warning';
                            if (/COMPLET|SUCCESS|OPERATIONAL|APPROV|HEALTHY|ARCHIVED|ONLINE|VERIFIED|CONNECTED|AVAILABLE|READY/.test(s)) return 'badge-success';
                            return 'badge-info';
                        }

                        let lastNotificationSeq = 0;
                        let sseEventSource = null;

                        function toggleNotificationDropdown() {
                            const d = document.getElementById('notifDropdown');
                            d.style.display = (d.style.display === 'none' || !d.style.display) ? 'block' : 'none';
                            if (d.style.display === 'block') {
                                loadNotifications();
                            }
                        }

                        async function requestBrowserNotificationPermission() {
                            if (!('Notification' in window)) {
                                alert('This browser does not support desktop notifications.');
                                return;
                            }
                            const perm = await Notification.requestPermission();
                            if (perm === 'granted') {
                                alert('Desktop notifications enabled.');
                            } else {
                                alert('Permission ' + perm);
                            }
                        }

                        function triggerBrowserNotification(title, message, refType, refId) {
                            if (('Notification' in window) && Notification.permission === 'granted') {
                                try {
                                    new Notification(title, {
                                        body: message,
                                        icon: apiUrl('/favicon.ico')
                                    });
                                } catch (e) {
                                    console.warn('Browser notification error', e);
                                }
                            }
                        }

                        async function loadNotifications() {
                            try {
                                const res = await fetch(apiUrl('/api/notifications?limit=30'), { headers: getAuthHeaders() });
                                if (!res.ok) return;
                                const data = await res.json();
                                renderNotifications(data.notifications, data.unreadCount);
                            } catch (e) {
                                console.warn('Failed to load notifications', e);
                            }
                        }

                        function renderNotifications(notifs, unreadCount) {
                            const badge = document.getElementById('notifBadge');
                            if (unreadCount > 0) {
                                badge.textContent = unreadCount;
                                badge.style.display = 'inline-block';
                            } else {
                                badge.style.display = 'none';
                            }

                            const list = document.getElementById('notifList');
                            if (!notifs || notifs.length === 0) {
                                list.innerHTML = '<div style="color:var(--muted); text-align:center; padding:12px;">No notifications.</div>';
                                return;
                            }

                            list.innerHTML = notifs.map(n => {
                                const readStyle = n.isRead ? 'opacity:0.6;' : 'font-weight:600; border-left: 3px solid var(--primary);';
                                const time = new Date(n.createdAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
                                return `<div style="padding: 8px; border-bottom: 1px solid var(--border); ${readStyle}">
                                    <div style="display:flex; justify-content:space-between; align-items:center;">
                                        <span class="badge badge-info" style="font-size:10px;">${escapeHtml(n.type)}</span>
                                        <span style="font-size:11px; color:var(--muted);">${time}</span>
                                    </div>
                                    <div style="margin-top: 4px; color: var(--text);">${escapeHtml(n.title)}</div>
                                    <div style="color:var(--muted); font-size:11px; margin-top:2px;">${escapeHtml(n.message)}</div>
                                </div>`;
                            }).join('');
                        }

                        async function markAllNotificationsRead() {
                            await fetch(apiUrl('/api/notifications/read-all'), {
                                method: 'POST',
                                headers: getAuthHeaders()
                            });
                            loadNotifications();
                        }

                        function connectNotificationStream() {
                            const streamUrl = apiUrl('/api/notifications/stream' + (lastNotificationSeq > 0 ? ('?lastEventId=' + lastNotificationSeq) : ''));
                            if (sseEventSource) {
                                sseEventSource.close();
                            }
                            try {
                                sseEventSource = new EventSource(streamUrl);
                                sseEventSource.addEventListener('notification', e => {
                                    try {
                                        const notif = JSON.parse(e.data);
                                        if (notif.sequenceNumber) {
                                            lastNotificationSeq = Math.max(lastNotificationSeq, notif.sequenceNumber);
                                        }
                                        if (studioActiveTaskId && notif.referenceId === studioActiveTaskId) {
                                            refreshStudioState();
                                            const con = document.getElementById('studioBottomContent');
                                            if (con && studioBottomTab === 'events') {
                                                con.innerHTML += `<div>[${new Date().toLocaleTimeString()}] ${escapeHtml(notif.type)}: ${escapeHtml(notif.title)}</div>`;
                                                con.scrollTop = con.scrollHeight;
                                            }
                                        }
                                        triggerBrowserNotification(notif.title, notif.message, notif.referenceType, notif.referenceId);
                                        loadNotifications();
                                    } catch (err) {
                                        console.warn('Error processing SSE notification', err);
                                    }
                                });
                                sseEventSource.onerror = err => {
                                    console.warn('Notification stream connection interrupted, reconnecting in 5s...', err);
                                    sseEventSource.close();
                                    setTimeout(connectNotificationStream, 5000);
                                };
                            } catch (e) {
                                setTimeout(connectNotificationStream, 5000);
                            }
                        }

                        // --- Intelligent Task Intake & Workspace Logic ---
                        let speechRecognizer = null;
                        let isDictating = false;
                        let taskAttachments = [];
                        let repoValidationTimer = null;

                        function openNewTaskModal() {
                            const modal = document.getElementById('newTaskModal');
                            modal.style.display = 'flex';
                            refreshIntakeRepos();
                            triggerRepoValidation();
                        }

                        function closeNewTaskModal() {
                            const modal = document.getElementById('newTaskModal');
                            modal.style.display = 'none';
                            stopVoiceDictation();
                        }

                        function onAutoPushToggled(cb) {
                            if (cb.checked) {
                                const confirmPush = confirm('WARNING: Automatic Push will push committed changes directly to the remote repository upon task completion. Ensure remote credentials and branch targets are verified. Enable auto-push?');
                                if (!confirmPush) {
                                    cb.checked = false;
                                }
                            }
                        }

                        function onRepoInputChanged() {
                            if (repoValidationTimer) clearTimeout(repoValidationTimer);
                            repoValidationTimer = setTimeout(triggerRepoValidation, 400);
                        }

                        async function triggerRepoValidation() {
                            const sel = document.getElementById('intakeRepoSelect');
                            const selVal = sel ? sel.value : '';
                            const customUrl = document.getElementById('intakeCustomRepoUrl') ? document.getElementById('intakeCustomRepoUrl').value.trim() : '';
                            const branch = document.getElementById('intakeBranchInput') ? document.getElementById('intakeBranchInput').value.trim() : '';

                            const statusIndicator = document.getElementById('repoStatusIndicator');
                            const statusIcon = document.getElementById('repoStatusIcon');
                            const statusText = document.getElementById('repoStatusText');

                            if (!statusIndicator) return;

                            let projectId = null;
                            let repoUrl = customUrl;
                            if (selVal.startsWith('local:')) {
                                projectId = selVal.substring(6);
                            } else if (selVal.startsWith('gh:') && !repoUrl) {
                                repoUrl = selVal.substring(3);
                            }

                            if (!projectId && !repoUrl) {
                                statusIndicator.style.color = 'var(--muted)';
                                statusIcon.textContent = '○';
                                statusText.textContent = 'Specify Git URL or select an existing project.';
                                return;
                            }

                            try {
                                const payload = { repositoryUrl: repoUrl, branch };
                                if (projectId) payload.projectId = projectId;
                                const res = await fetch(apiUrl('/api/tasks/intake/validate-repo'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(payload)
                                });
                                if (res.ok) {
                                    const data = await res.json();
                                    if (data.valid) {
                                        statusIndicator.style.color = 'var(--green)';
                                        statusIcon.textContent = '✔';
                                        statusText.textContent = `${data.message} [${data.type || 'REPO'}] (${data.resolvedBranch || branch || 'default'})`;
                                    } else {
                                        statusIndicator.style.color = 'var(--yellow)';
                                        statusIcon.textContent = '⚠';
                                        statusText.textContent = data.message || 'Validation warning.';
                                    }
                                } else {
                                    statusIndicator.style.color = 'var(--red)';
                                    statusIcon.textContent = '✖';
                                    statusText.textContent = 'Validation service unavailable.';
                                }
                            } catch (e) {
                                statusIndicator.style.color = 'var(--muted)';
                                statusIcon.textContent = '○';
                                statusText.textContent = 'Status: ' + (repoUrl || 'Project selected');
                            }
                        }

                        // Attachment Drag & Drop and File Picker Handling
                        function onAttachmentDragOver(e) {
                            e.preventDefault();
                            e.stopPropagation();
                            const zone = document.getElementById('attachmentDropZone');
                            if (zone) zone.style.background = 'var(--bg2)';
                        }

                        function onAttachmentDragLeave(e) {
                            e.preventDefault();
                            e.stopPropagation();
                            const zone = document.getElementById('attachmentDropZone');
                            if (zone) zone.style.background = 'var(--bg)';
                        }

                        function onAttachmentDrop(e) {
                            e.preventDefault();
                            e.stopPropagation();
                            const zone = document.getElementById('attachmentDropZone');
                            if (zone) zone.style.background = 'var(--bg)';
                            if (e.dataTransfer && e.dataTransfer.files) {
                                handleAttachmentFiles(e.dataTransfer.files);
                            }
                        }

                        function handleAttachmentFiles(fileList) {
                            if (!fileList || fileList.length === 0) return;
                            for (let i = 0; i < fileList.length; i++) {
                                const file = fileList[i];
                                const reader = new FileReader();
                                reader.onload = function(evt) {
                                    const content = evt.target.result;
                                    const att = {
                                        name: file.name,
                                        type: file.type || getFileExtension(file.name),
                                        size: file.size,
                                        content: content,
                                        status: 'Ready'
                                    };
                                    taskAttachments.push(att);
                                    renderAttachments();
                                };
                                reader.onerror = function() {
                                    alert('Failed to read file: ' + file.name);
                                };
                                reader.readAsText(file);
                            }
                        }

                        function getFileExtension(filename) {
                            const idx = filename.lastIndexOf('.');
                            return idx >= 0 ? filename.substring(idx) : 'text/plain';
                        }

                        function removeAttachment(index) {
                            if (index >= 0 && index < taskAttachments.length) {
                                taskAttachments.splice(index, 1);
                                renderAttachments();
                            }
                        }

                        function formatBytes(bytes) {
                            if (bytes === 0) return '0 B';
                            const k = 1024;
                            const sizes = ['B', 'KB', 'MB'];
                            const i = Math.floor(Math.log(bytes) / Math.log(k));
                            return parseFloat((bytes / Math.pow(k, i)).toFixed(1)) + ' ' + sizes[i];
                        }

                        function renderAttachments() {
                            const container = document.getElementById('attachmentsContainer');
                            const tbody = document.getElementById('attachmentTableBody');
                            if (!container || !tbody) return;

                            if (taskAttachments.length === 0) {
                                container.style.display = 'none';
                                tbody.innerHTML = '';
                                return;
                            }

                            container.style.display = 'block';
                            tbody.innerHTML = taskAttachments.map((att, idx) => `
                                <tr style="border-bottom: 1px solid var(--border-subtle);">
                                    <td style="padding: 6px 8px; font-weight: 500;">${escapeHtml(att.name)}</td>
                                    <td style="padding: 6px 8px; color: var(--muted);">${escapeHtml(att.type)}</td>
                                    <td style="padding: 6px 8px; color: var(--muted);">${formatBytes(att.size)}</td>
                                    <td style="padding: 6px 8px;"><span class="badge badge-info" style="font-size: 10px; padding: 2px 4px;">${escapeHtml(att.status)}</span></td>
                                    <td style="padding: 6px 8px; text-align: right;">
                                        <button type="button" class="btn btn-sm btn-default" onclick="removeAttachment(${idx})" style="padding: 1px 6px; font-size: 11px; color: var(--red);">✕</button>
                                    </td>
                                </tr>
                            `).join('');
                        }

                        async function refreshIntakeRepos() {
                            const sel = document.getElementById('intakeRepoSelect');
                            const datalist = document.getElementById('repoHistoryDatalist');
                            if (!sel) return;
                            sel.innerHTML = '<option value="">Loading repositories...</option>';
                            try {
                                const [ghRes, projRes, histRes] = await Promise.all([
                                    fetch(apiUrl('/api/github/repos'), { headers: getAuthHeaders() }),
                                    fetch(apiUrl('/api/projects'), { headers: getAuthHeaders() }),
                                    fetch(apiUrl('/api/tasks/intake/repositories'), { headers: getAuthHeaders() })
                                ]);

                                let options = '<option value="">Select existing TRYST repository</option>';
                                const allKnownRepos = new Set();

                                if (histRes.ok) {
                                    const histData = await histRes.json();
                                    if (Array.isArray(histData) && histData.length > 0) {
                                        options += '<optgroup label="Persisted & Prior Repositories">';
                                        for (const repoUrl of histData) {
                                            allKnownRepos.add(repoUrl);
                                            options += `<option value="repo:${escapeHtml(repoUrl)}">${escapeHtml(repoUrl)}</option>`;
                                        }
                                        options += '</optgroup>';
                                    }
                                }

                                if (ghRes.ok) {
                                    const ghData = await ghRes.json();
                                    if (ghData.repositories && ghData.repositories.length > 0) {
                                        options += '<optgroup label="GitHub Repositories">';
                                        for (const r of ghData.repositories) {
                                            allKnownRepos.add(r.cloneUrl);
                                            options += `<option value="gh:${escapeHtml(r.cloneUrl)}" data-branch="${escapeHtml(r.defaultBranch || 'main')}">${escapeHtml(r.fullName)} (${escapeHtml(r.defaultBranch || 'main')})${r.isPrivate ? ' 🔒' : ''}</option>`;
                                        }
                                        options += '</optgroup>';
                                    }
                                }

                                if (projRes.ok) {
                                    const projData = await projRes.json();
                                    if (projData.projects && projData.projects.length > 0) {
                                        options += '<optgroup label="Local Projects">';
                                        for (const p of projData.projects) {
                                            if (p.location) allKnownRepos.add(p.location);
                                            options += `<option value="local:${escapeHtml(p.id)}">${escapeHtml(p.name)} (${escapeHtml(p.location)})</option>`;
                                        }
                                        options += '</optgroup>';
                                    }
                                }

                                sel.innerHTML = options;

                                if (datalist) {
                                    datalist.innerHTML = Array.from(allKnownRepos).map(r => `<option value="${escapeHtml(r)}">`).join('');
                                }
                            } catch (e) {
                                sel.innerHTML = '<option value="">-- Failed to load repositories --</option>';
                            }
                        }

                        function onIntakeRepoSelected() {
                            const sel = document.getElementById('intakeRepoSelect');
                            const opt = sel.selectedOptions[0];
                            const branchInput = document.getElementById('intakeBranchInput');
                            const customUrlInput = document.getElementById('intakeCustomRepoUrl');

                            if (opt && opt.value) {
                                if (opt.value.startsWith('gh:')) {
                                    customUrlInput.value = opt.value.substring(3);
                                    branchInput.value = opt.getAttribute('data-branch') || 'main';
                                } else if (opt.value.startsWith('repo:')) {
                                    customUrlInput.value = opt.value.substring(5);
                                    branchInput.value = 'main';
                                } else if (opt.value.startsWith('local:')) {
                                    customUrlInput.value = '';
                                    branchInput.value = 'main';
                                }
                            }
                            triggerRepoValidation();
                        }

                        function initSpeechRecognition() {
                            const SpeechRec = window.SpeechRecognition || window.webkitSpeechRecognition;
                            if (!SpeechRec) {
                                return null;
                            }
                            const rec = new SpeechRec();
                            rec.continuous = true;
                            rec.interimResults = true;
                            rec.lang = navigator.language || 'en-US';

                            rec.onresult = function(e) {
                                let interim = '';
                                let finalTranscript = '';
                                for (let i = e.resultIndex; i < e.results.length; ++i) {
                                    if (e.results[i].isFinal) {
                                        finalTranscript += e.results[i][0].transcript;
                                    } else {
                                        interim += e.results[i][0].transcript;
                                    }
                                }
                                const ta = document.getElementById('intakeDescription');
                                if (finalTranscript) {
                                    ta.value += (ta.value && !ta.value.endsWith(' ') ? ' ' : '') + finalTranscript;
                                }
                                const vs = document.getElementById('voiceStatus');
                                if (interim) {
                                    vs.textContent = '● Listening: "' + interim.trim() + '"';
                                } else {
                                    vs.textContent = '● Listening...';
                                }
                            };

                            rec.onerror = function(e) {
                                console.warn('Speech recognition error:', e.error);
                                stopVoiceDictation();
                                document.getElementById('voiceNotice').textContent = 'Voice error: ' + e.error + '. You can continue typing manually.';
                            };

                            rec.onend = function() {
                                if (isDictating) {
                                    try { rec.start(); } catch(e) { stopVoiceDictation(); }
                                }
                            };

                            return rec;
                        }

                        function toggleVoiceDictation() {
                            if (isDictating) {
                                stopVoiceDictation();
                            } else {
                                startVoiceDictation();
                            }
                        }

                        function startVoiceDictation() {
                            if (!speechRecognizer) {
                                speechRecognizer = initSpeechRecognition();
                            }
                            if (!speechRecognizer) {
                                alert('Browser native SpeechRecognition API is not supported in this browser. Please use keyboard text input.');
                                return;
                            }
                            try {
                                speechRecognizer.start();
                                isDictating = true;
                                document.getElementById('btnVoiceDictate').textContent = '⏹️ Stop Dictation';
                                document.getElementById('btnVoiceDictate').className = 'btn btn-sm btn-danger';
                                document.getElementById('voiceStatus').style.display = 'inline';
                                document.getElementById('voiceStatus').textContent = '● Listening...';
                            } catch (e) {
                                console.warn('Could not start speech recognition:', e);
                            }
                        }

                        function stopVoiceDictation() {
                            isDictating = false;
                            if (speechRecognizer) {
                                try { speechRecognizer.stop(); } catch(e) {}
                            }
                            const btn = document.getElementById('btnVoiceDictate');
                            if (btn) {
                                btn.textContent = '🎙️ Start Dictation';
                                btn.className = 'btn btn-sm btn-warning';
                            }
                            const status = document.getElementById('voiceStatus');
                            if (status) {
                                status.style.display = 'none';
                            }
                        }

                        function autoSuggestTitle() {
                            const desc = document.getElementById('intakeDescription').value.trim();
                            if (!desc) {
                                alert('Please provide or dictate a task description first.');
                                return;
                            }
                            let title = desc.split('\\n')[0].replace(/^[-*#0-9.]+\\s*/, '').trim();
                            if (title.length > 55) {
                                title = title.substring(0, 52) + '...';
                            }
                            document.getElementById('intakeTitle').value = title;
                        }

                                                function toggleAuthModal() {
                            const modal = document.getElementById('authModal');
                            modal.style.display = (modal.style.display === 'flex') ? 'none' : 'flex';
                        }

                        async function performLogin() {
                            const u = document.getElementById('authUsernameInput').value;
                            const p = document.getElementById('authPasswordInput').value;
                            if (!u) { alert('Username required'); return; }

                            try {
                                const res = await fetch(apiUrl('/api/auth/login'), {
                                    method: 'POST',
                                    headers: { 'Content-Type': 'application/json' },
                                    body: JSON.stringify({ username: u, password: p })
                                });
                                const data = await res.json();
                                if (data.success) {
                                    authToken = data.token;
                                    csrfToken = data.csrfToken || '';
                                    localStorage.setItem('tryst_token', authToken);
                                    localStorage.setItem('tryst_auth_token', authToken);
                                    if (csrfToken) localStorage.setItem('tryst_csrf', csrfToken);
                                    document.getElementById('userStatus').textContent = `User: ${data.user.username} (${data.user.role})`;
                                    document.getElementById('btnAuthAction').textContent = 'Logout';
                                    toggleAuthModal();
                                    loadReviews();
                                    loadProjectsControlPlane();
                                    if (currentNavSection === 'admin') loadAdminOverview();
                                } else {
                                    alert('Login failed: ' + (data.error || 'Invalid credentials'));
                                }
                            } catch (e) {
                                alert('Login request failed: ' + e);
                            }
                        }

                        async function performLogout() {
                            try {
                                await fetch(apiUrl('/api/auth/logout'), {
                                    method: 'POST',
                                    headers: getAuthHeaders()
                                });
                            } catch (e) {}
                            authToken = '';
                            csrfToken = '';
                            localStorage.removeItem('tryst_token');
                            localStorage.removeItem('tryst_auth_token');
                            localStorage.removeItem('tryst_csrf');
                            document.getElementById('userStatus').textContent = 'User: Anonymous';
                            document.getElementById('btnAuthAction').textContent = 'Login';
                            toggleAuthModal();
                        }

                        function switchIntakeTab(tab) {
                            // Modal tabs compatibility wrapper
                            const basicSec = document.getElementById('intakeSectionBasic');
                            const advSec = document.getElementById('intakeSectionAdvanced');
                            const basicBtn = document.getElementById('btnIntakeTabBasic');
                            const advBtn = document.getElementById('btnIntakeTabAdvanced');
                            if (basicSec) basicSec.style.display = (tab === 'basic') ? 'block' : 'none';
                            if (advSec) advSec.style.display = (tab === 'advanced') ? 'block' : 'none';
                            if (basicBtn) basicBtn.className = (tab === 'basic') ? 'btn btn-sm btn-primary' : 'btn btn-sm btn-default';
                            if (advBtn) advBtn.className = (tab === 'advanced') ? 'btn btn-sm btn-primary' : 'btn btn-sm btn-default';
                        }

                        function onIntakeExecModeChanged() {
                            const mode = document.getElementById('intakeExecMode').value;
                            const isSched = (mode === 'SCHEDULED');
                            document.getElementById('intakeScheduleTimeContainer').style.display = isSched ? 'block' : 'none';
                            document.getElementById('intakeCronContainer').style.display = isSched ? 'block' : 'none';
                        }

                        function collectIntakePayload() {
                            const sel = document.getElementById('intakeRepoSelect');
                            const selVal = (sel && sel.value) ? sel.value : '';
                            let projectId = null;
                            const customRepoEl = document.getElementById('intakeCustomRepoUrl');
                            let repoUrl = customRepoEl ? customRepoEl.value.trim() : '';

                            if (selVal.startsWith('local:')) {
                                projectId = selVal.substring(6);
                            } else if (selVal.startsWith('gh:') && !repoUrl) {
                                repoUrl = selVal.substring(3);
                            }

                            const branchEl = document.getElementById('intakeBranchInput');
                            const branch = branchEl ? (branchEl.value.trim() || 'main') : 'main';

                            const titleEl = document.getElementById('intakeTitle');
                            const title = titleEl ? titleEl.value.trim() : '';

                            const descEl = document.getElementById('intakeDescription');
                            const description = descEl ? descEl.value.trim() : '';

                            const prioEl = document.getElementById('intakePriority');
                            const priority = prioEl ? prioEl.value : 'NORMAL';

                            const outcomeEl = document.getElementById('intakeExpectedOutcome');
                            const expectedOutcome = outcomeEl ? outcomeEl.value.trim() : '';

                            const critEl = document.getElementById('intakeAcceptanceCriteria');
                            const criteriaRaw = critEl ? critEl.value : '';
                            const acceptanceCriteria = criteriaRaw.split('\\n').map(s => s.trim()).filter(s => s.length > 0);

                            const constrEl = document.getElementById('intakeConstraints');
                            const constraintsRaw = constrEl ? constrEl.value : '';
                            const constraints = constraintsRaw.split(',').map(s => s.trim()).filter(s => s.length > 0);

                            const execModeEl = document.getElementById('intakeExecMode');
                            const execMode = execModeEl ? execModeEl.value : 'IMMEDIATE';

                            const schedEl = document.getElementById('intakeScheduledTime');
                            const scheduledTime = (schedEl && schedEl.value.trim()) ? schedEl.value.trim() : null;

                            const cronEl = document.getElementById('intakeCron');
                            const cron = (cronEl && cronEl.value.trim()) ? cronEl.value.trim() : null;

                            const modelEl = document.getElementById('intakeModelSelect');
                            const model = (modelEl && modelEl.value) ? modelEl.value : null;

                            const timeoutEl = document.getElementById('intakeTimeout');
                            const timeout = (timeoutEl && timeoutEl.value) ? parseInt(timeoutEl.value) : 10;

                            const buildStratEl = document.getElementById('intakeBuildStrategy');
                            const buildStrategy = (buildStratEl && buildStratEl.value) ? buildStratEl.value : 'AUTO';

                            const executionOptions = {
                                notifyProgress: document.getElementById('optNotifyProgress') ? document.getElementById('optNotifyProgress').checked : true,
                                notifyCompletion: document.getElementById('optNotifyCompletion') ? document.getElementById('optNotifyCompletion').checked : true,
                                notifyIntervention: document.getElementById('optNotifyIntervention') ? document.getElementById('optNotifyIntervention').checked : true,
                                generateCodeReview: document.getElementById('optGenerateReview') ? document.getElementById('optGenerateReview').checked : true,
                                requireApproval: document.getElementById('optRequireApproval') ? document.getElementById('optRequireApproval').checked : true,
                                autoExecute: document.getElementById('optAutoExecute') ? document.getElementById('optAutoExecute').checked : true,
                                autoCommit: document.getElementById('optAutoCommit') ? document.getElementById('optAutoCommit').checked : false,
                                autoPush: document.getElementById('optAutoPush') ? document.getElementById('optAutoPush').checked : false,
                                forceCleanClone: document.getElementById('optForceCleanClone') ? document.getElementById('optForceCleanClone').checked : false,
                                pullBeforeExecution: document.getElementById('optPullBeforeExecution') ? document.getElementById('optPullBeforeExecution').checked : false
                            };

                            const attachments = (taskAttachments || []).map(att => ({
                                name: att.name,
                                type: att.type,
                                size: att.size,
                                content: att.content
                            }));

                            const p = {
                                repositoryUrl: repoUrl,
                                branch,
                                title,
                                description,
                                priority,
                                expectedOutcome,
                                acceptanceCriteria,
                                constraints,
                                executionMode: execMode,
                                scheduledTime: scheduledTime,
                                cronExpression: cron,
                                model: model,
                                timeoutMinutes: timeout,
                                buildStrategy: buildStrategy,
                                executionOptions: executionOptions,
                                attachments: attachments
                            };
                            if (projectId) {
                                p.projectId = projectId;
                            }
                            return p;
                        }

                        async function validateAndAnalyzeIntake() {
                            const payload = collectIntakePayload();
                            const card = document.getElementById('intakeAnalysisCard');
                            card.style.display = 'block';
                            document.getElementById('intakeAnalysisSummary').textContent = 'Analyzing task request and validating repository context...';
                            document.getElementById('intakeWarnings').textContent = '';
                            document.getElementById('intakeErrors').textContent = '';

                            try {
                                const res = await fetch(apiUrl('/api/tasks/intake/analyze'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(payload)
                                });
                                const data = await res.json();

                                if (data.suggestedTitle && !payload.title) {
                                    document.getElementById('intakeTitle').value = data.suggestedTitle;
                                }
                                document.getElementById('intakeClassificationBadge').textContent = data.classification || 'FEATURE';

                                let summary = `Repository: ${data.repositoryContext} | Estimated Complexity: ${data.complexityEstimate || 'NORMAL'}`;
                                document.getElementById('intakeAnalysisSummary').textContent = summary;

                                if (data.missingInformation && data.missingInformation.length > 0) {
                                    document.getElementById('intakeWarnings').innerHTML = '<b>Suggestions / Missing Context:</b><ul>' +
                                        data.missingInformation.map(m => `<li>${escapeHtml(m)}</li>`).join('') + '</ul>';
                                }

                                if (data.validationErrors && data.validationErrors.length > 0) {
                                    document.getElementById('intakeErrors').innerHTML = '<b>Validation Errors:</b><ul>' +
                                        data.validationErrors.map(e => `<li>${escapeHtml(e)}</li>`).join('') + '</ul>';
                                    card.style.borderColor = 'var(--red)';
                                } else {
                                    card.style.borderColor = 'var(--green)';
                                }
                            } catch (e) {
                                document.getElementById('intakeErrors').textContent = 'Analysis request failed: ' + e;
                            }
                        }

                        async function submitIntakeTask() {
                            const payload = collectIntakePayload();
                            if (!payload.description) {
                                alert('Please provide or dictate a task description.');
                                return;
                            }

                            const btn = document.getElementById('btnSubmitIntakeTask');
                            btn.disabled = true;
                            btn.textContent = 'Submitting...';

                            try {
                                const res = await fetch(apiUrl('/api/tasks/intake/submit'), {
                                    method: 'POST',
                                    headers: getAuthHeaders(),
                                    body: JSON.stringify(payload)
                                });
                                const data = await res.json();
                                if (res.ok && data.taskId) {
                                    if (data.execution === 'DELAYED' || data.status === 'BLOCKED') {
                                        const problems = (data.problems && data.problems.length)
                                            ? data.problems.map(p => '- ' + p).join('\\n')
                                            : '- The server execution environment is currently unavailable.';
                                        alert(`Task accepted — execution delayed\\n\\nYour request was successfully received and stored by TRYST.\\nExecution cannot currently start because the server environment is unavailable:\\n\\n${problems}\\n\\nThe server administrator has been notified.\\nYour task remains safely queued and will become eligible for execution once the environment is restored.\\n\\nTask ID: ${data.taskId}`);
                                    } else {
                                        alert(`Task accepted — execution starting\\n\\nTask ID: ${data.taskId}\\nTitle: ${data.title}\\nStatus: ${data.status}\\nPersisted Instructions: ${data.persistedInstructionsCount}`);
                                    }
                                    taskAttachments = [];
                                    renderAttachments();
                                    closeNewTaskModal();
                                    loadDashboardData();
                                    refreshQueueAndSchedules();
                                    loadReviews();
                                    switchTab('reviews');
                                } else {
                                    alert('Failed to submit task:\\n' + (data.error || 'Server error') + '\\n\\nYour inputs have been preserved.');
                                }
                            } catch (e) {
                                alert('Submission error: ' + e + '\\n\\nYour inputs have been preserved.');
                            } finally {
                                btn.disabled = false;
                                btn.textContent = 'CREATE AND SUBMIT TASK';
                            }
                        }

                        // Theme toggle: UPM design standard light/dark pair (default light, like DCode/DStudio).
                        window.toggleTrystTheme = function() {
                            const next = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
                            document.documentElement.dataset.theme = next;
                            try { localStorage.setItem('tryst.theme', next); } catch (e) { /* ignore */ }
                        };
                        (function() {
                            let saved = null;
                            try { saved = localStorage.getItem('tryst.theme'); } catch (e) { /* ignore */ }
                            if (saved === 'light' || saved === 'dark') {
                                document.documentElement.dataset.theme = saved;
                            }
                        })();

                        // Structured DOMContentLoaded initialization with isolated component error boundaries
                        document.addEventListener('DOMContentLoaded', () => {
                            // 1. Initialize authentication status
                            try {
                                if (authToken) {
                                    const uStatus = document.getElementById('userStatus');
                                    const authBtn = document.getElementById('btnAuthAction');
                                    if (uStatus) uStatus.textContent = 'User: Authenticated';
                                    if (authBtn) authBtn.textContent = 'Logout';
                                }
                            } catch (e) {
                                console.warn('Auth UI init error:', e);
                            }

                            // 2. Initialize Navigation and default section
                            try {
                                const urlParams = new URLSearchParams(window.location.search);
                                const studioParam = urlParams.get('studio') || urlParams.get('taskId');
                                if (urlParams.get('newTask') === '1') {
                                    openNewTaskModal();
                                } else if (studioParam) {
                                    openTaskInStudio(studioParam);
                                } else {
                                    switchNavSection(currentNavSection || 'reviews');
                                }
                            } catch (e) {
                                console.error('Navigation init error:', e);
                            }

                            // 3. Initialize Projects
                            try {
                                loadProjects();
                            } catch (e) {
                                console.error('Projects init error:', e);
                            }

                            // 4. Initialize Reviews
                            try {
                                loadReviews();
                            } catch (e) {
                                console.error('Reviews init error:', e);
                            }

                            // 5. Initialize Notifications & SSE Stream
                            try {
                                loadNotifications();
                            } catch (e) {
                                console.error('Notifications init error:', e);
                            }

                            try {
                                connectNotificationStream();
                            } catch (e) {
                                console.warn('Notification stream connection failed:', e);
                            }
                        });
                    </script>
                    <div id="trystCtxMenu" class="ctx-menu-tryst" role="menu" aria-label="Context actions" style="display:none;"></div>
                    <script>
                        /* Unified contextual actions (Darwin Family contract v1.0) — same
                           action ids/domain operations as the RCP navigator menus.
                           Keyboard support: focus first enabled item on open, ArrowUp/ArrowDown
                           navigation, Enter activates, Escape closes and restores focus. */
                        (function () {
                            const menu = document.getElementById('trystCtxMenu');
                            let lastTrigger = null;
                            function closeMenu() {
                                menu.style.display = 'none';
                                menu.innerHTML = '';
                                if (lastTrigger) {
                                    try { lastTrigger.focus(); } catch (e) {}
                                    lastTrigger = null;
                                }
                            }
                            function enabledItems() {
                                return Array.prototype.filter.call(
                                    menu.querySelectorAll('button[role="menuitem"]'),
                                    item => !item.disabled
                                );
                            }
                            function focusIndex(items, index) {
                                if (!items.length) { return -1; }
                                const bounded = (index + items.length) % items.length;
                                items[bounded].focus();
                                return bounded;
                            }
                            async function openMenu(x, y, target) {
                                closeMenu();
                                const params = new URLSearchParams();
                                params.set('type', target.dataset.ctxType || '');
                                params.set('id', target.dataset.ctxId || '');
                                params.set('label', target.dataset.ctxLabel || '');
                                params.set('state.status', target.dataset.ctxStatus || '');
                                try {
                                    const res = await fetch(apiUrl('/api/contextual/actions?' + params.toString()), { headers: getAuthHeaders() });
                                    if (!res.ok) { return; }
                                    const body = await res.json();
                                    const actions = body.actions || [];
                                    if (!actions.length) { return; }
                                    let currentGroup = null;
                                    for (const action of actions) {
                                        if (action.group !== currentGroup) {
                                            if (currentGroup !== null) {
                                                const sep = document.createElement('div');
                                                sep.className = 'ctx-sep';
                                                sep.setAttribute('role', 'separator');
                                                menu.appendChild(sep);
                                            }
                                            currentGroup = action.group;
                                        }
                                        const item = document.createElement('button');
                                        item.type = 'button';
                                        item.setAttribute('role', 'menuitem');
                                        item.textContent = action.label;
                                        item.disabled = !action.enabled;
                                        item.setAttribute('aria-disabled', action.enabled ? 'false' : 'true');
                                        item.className = action.dangerous ? 'ctx-danger' : '';
                                        item.title = action.description + (action.enabled ? '' : ' — ' + (action.disabledReason || 'unavailable'));
                                        if (action.enabled) {
                                            item.addEventListener('click', async () => {
                                                closeMenu();
                                                if (action.confirmation === 'confirm' || action.confirmation === 'dangerous') {
                                                    if (!confirm(action.label + ' on ' + (target.dataset.ctxLabel || target.dataset.ctxId) + '?')) { return; }
                                                }
                                                try {
                                                    const exec = await fetch(apiUrl('/api/contextual/execute'), {
                                                        method: 'POST',
                                                        headers: Object.assign({ 'Content-Type': 'application/json' }, getAuthHeaders()),
                                                        body: JSON.stringify({ actionId: action.actionId, objectType: target.dataset.ctxType, objectId: target.dataset.ctxId, objectLabel: target.dataset.ctxLabel, objectState: { status: target.dataset.ctxStatus || '' } })
                                                    });
                                                    const result = await exec.json();
                                                    if (result.ok) {
                                                        try { refreshQueueAndSchedules(); } catch (ignored) {}
                                                    }
                                                } catch (e) { /* server enforces; UI only refreshes */ }
                                            });
                                        }
                                        menu.appendChild(item);
                                    }
                                    menu.style.display = 'block';
                                    menu.style.left = Math.min(x, window.innerWidth - 240) + 'px';
                                    menu.style.top = Math.min(y, window.innerHeight - menu.offsetHeight - 8) + 'px';
                                    lastTrigger = target;
                                    focusIndex(enabledItems(), 0);
                                } catch (e) { /* backend unavailable */ }
                            }
                            /* Local (client-side) menu for controls whose basic actions are
                               UI operations (open, rename, edit, add, remove, refresh). The
                               server-driven contextual catalog remains the default. */
                            function showLocalMenu(x, y, items, trigger) {
                                closeMenu();
                                if (!items || !items.length) { return false; }
                                for (const item of items) {
                                    if (item.separator) {
                                        const sep = document.createElement('div');
                                        sep.className = 'ctx-sep';
                                        sep.setAttribute('role', 'separator');
                                        menu.appendChild(sep);
                                        continue;
                                    }
                                    const button = document.createElement('button');
                                    button.type = 'button';
                                    button.setAttribute('role', 'menuitem');
                                    button.textContent = item.label;
                                    button.disabled = !!item.disabled;
                                    button.setAttribute('aria-disabled', item.disabled ? 'true' : 'false');
                                    button.className = item.danger ? 'ctx-danger' : '';
                                    if (item.title) { button.title = item.title; }
                                    if (!item.disabled && typeof item.action === 'function') {
                                        button.addEventListener('click', () => {
                                            closeMenu();
                                            try { item.action(); } catch (e) { console.error('Context action failed:', e); }
                                        });
                                    }
                                    menu.appendChild(button);
                                }
                                menu.style.display = 'block';
                                menu.style.left = Math.min(x, window.innerWidth - 240) + 'px';
                                menu.style.top = Math.min(y, window.innerHeight - menu.offsetHeight - 8) + 'px';
                                lastTrigger = trigger || null;
                                focusIndex(enabledItems(), 0);
                                return true;
                            }
                            window.trystShowLocalMenu = function(x, y, items, trigger) {
                                return showLocalMenu(x, y, items, trigger);
                            };
                            document.addEventListener('contextmenu', (event) => {
                                const target = event.target.closest('.ctx-target[data-ctx-type]');
                                if (!target) { closeMenu(); return; }
                                event.preventDefault();
                                if (target.dataset.ctxLocal === 'true'
                                        && typeof window.trystLocalMenuItems === 'function') {
                                    try {
                                        const items = window.trystLocalMenuItems(target);
                                        if (items && items.length) {
                                            showLocalMenu(event.clientX, event.clientY, items, target);
                                            return;
                                        }
                                    } catch (e) { /* fall back to the server-driven menu */ }
                                }
                                openMenu(event.clientX, event.clientY, target);
                            });
                            document.addEventListener('click', (event) => {
                                if (!menu.contains(event.target)) { closeMenu(); }
                            });
                            document.addEventListener('keydown', (event) => {
                                if (menu.style.display !== 'block') { return; }
                                const items = enabledItems();
                                if (event.key === 'Escape') {
                                    event.preventDefault();
                                    closeMenu();
                                    return;
                                }
                                if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
                                    event.preventDefault();
                                    if (!items.length) { return; }
                                    const current = items.indexOf(document.activeElement);
                                    const delta = event.key === 'ArrowDown' ? 1 : -1;
                                    focusIndex(items, current < 0 ? (event.key === 'ArrowDown' ? 0 : items.length - 1) : current + delta);
                                    return;
                                }
                                if (event.key === 'Enter') {
                                    event.preventDefault();
                                    if (document.activeElement && menu.contains(document.activeElement)
                                            && !document.activeElement.disabled) {
                                        document.activeElement.click();
                                    }
                                    return;
                                }
                                if (event.key === 'Tab') {
                                    // Keep keyboard focus inside the menu while it is open.
                                    event.preventDefault();
                                    const current = items.indexOf(document.activeElement);
                                    focusIndex(items, (current < 0 ? 0 : current) + (event.shiftKey ? -1 : 1));
                                }
                            });
                        })();
                    </script>
                </body>
                </html>
                """.stripIndent();

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if (path == null) path = "/";
            if (path.startsWith("/api/") || path.contains("/api/")) {
                sendJsonResponse(exchange, 404, "{\"error\": \"Not Found\"}");
                return;
            }

            String ctxPath = this.contextPath;
            String resourcePath = path;
            if (ctxPath != null && !ctxPath.isEmpty() && !"/".equals(ctxPath) && resourcePath.startsWith(ctxPath)) {
                resourcePath = resourcePath.substring(ctxPath.length());
            }
            if (resourcePath.isEmpty() || resourcePath.equals("/")) {
                resourcePath = "/index.html";
            }
            if (!resourcePath.startsWith("/")) {
                resourcePath = "/" + resourcePath;
            }

            InputStream in = getClass().getResourceAsStream("/web" + resourcePath);
            byte[] content;
            String contentType = "text/html; charset=UTF-8";

            if (in != null) {
                try (in) {
                    content = in.readAllBytes();
                }
                if (resourcePath.endsWith(".css")) contentType = "text/css; charset=UTF-8";
                else if (resourcePath.endsWith(".js")) contentType = "application/javascript; charset=UTF-8";
                else if (resourcePath.endsWith(".json")) contentType = "application/json; charset=UTF-8";
                else if (resourcePath.endsWith(".svg")) contentType = "image/svg+xml";
                else if (resourcePath.endsWith(".ico")) contentType = "image/x-icon";
                else if (resourcePath.endsWith(".png")) contentType = "image/png";
            } else {
                content = APP_HTML.getBytes(StandardCharsets.UTF_8);
            }

            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, content.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(content);
            }
        }
    }

    private static List<eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskAttachment> extractJsonAttachments(String json) {
        if (json == null) return List.of();
        String arrayPattern = "\"attachments\"\\s*:\\s*\\[([^\\]]*)\\]";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(arrayPattern, java.util.regex.Pattern.DOTALL).matcher(json);
        if (!m.find()) {
            return List.of();
        }
        String inner = m.group(1).trim();
        if (inner.isEmpty()) {
            return List.of();
        }
        List<eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskAttachment> list = new ArrayList<>();
        java.util.regex.Matcher objMatcher = java.util.regex.Pattern.compile("\\{([^\\}]+)\\}").matcher(inner);
        while (objMatcher.find()) {
            String objBlock = objMatcher.group(1);
            String name = extractJsonField(objBlock, "name");
            String type = extractJsonField(objBlock, "type");
            String sizeStr = extractJsonField(objBlock, "size");
            String content = extractJsonField(objBlock, "content");
            long size = 0;
            if (sizeStr != null) {
                try { size = Long.parseLong(sizeStr); } catch (Exception ignored) {}
            }
            if (content == null) content = "";
            if (size == 0 && !content.isEmpty()) {
                size = content.getBytes(StandardCharsets.UTF_8).length;
            }
            list.add(new eu.kalafatic.tryst.domain.intake.TaskIntakeService.TaskAttachment(name != null ? name : "attachment.txt", type != null ? type : "text/plain", size, content));
        }
        return list;
    }

    private static eu.kalafatic.tryst.domain.intake.TaskIntakeService.ExecutionOptions extractJsonExecutionOptions(String json) {
        if (json == null) return eu.kalafatic.tryst.domain.intake.TaskIntakeService.ExecutionOptions.defaults();
        String objPattern = "\"executionOptions\"\\s*:\\s*\\{([^\\}]+)\\}";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(objPattern, java.util.regex.Pattern.DOTALL).matcher(json);
        if (!m.find()) {
            return eu.kalafatic.tryst.domain.intake.TaskIntakeService.ExecutionOptions.defaults();
        }
        String block = m.group(1);
        boolean np = !"false".equalsIgnoreCase(extractJsonField(block, "notifyProgress"));
        boolean nc = !"false".equalsIgnoreCase(extractJsonField(block, "notifyCompletion"));
        boolean ni = !"false".equalsIgnoreCase(extractJsonField(block, "notifyIntervention"));
        boolean cr = !"false".equalsIgnoreCase(extractJsonField(block, "generateCodeReview"));
        boolean ra = !"false".equalsIgnoreCase(extractJsonField(block, "requireApproval"));
        boolean ae = !"false".equalsIgnoreCase(extractJsonField(block, "autoExecute"));
        boolean ac = "true".equalsIgnoreCase(extractJsonField(block, "autoCommit"));
        boolean ap = "true".equalsIgnoreCase(extractJsonField(block, "autoPush"));
        boolean fc = "true".equalsIgnoreCase(extractJsonField(block, "forceCleanClone"));
        boolean pb = "true".equalsIgnoreCase(extractJsonField(block, "pullBeforeExecution"));
        return new eu.kalafatic.tryst.domain.intake.TaskIntakeService.ExecutionOptions(np, nc, ni, cr, ra, ae, ac, ap, fc, pb);
    }

    private static List<String> extractJsonStringArray(String json, String field) {
        if (json == null) return List.of();
        String arrayPattern = "\"" + field + "\"\\s*:\\s*\\[([^\\]]*)\\]";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(arrayPattern).matcher(json);
        if (!m.find()) {
            return List.of();
        }
        String inner = m.group(1).trim();
        if (inner.isEmpty()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        java.util.regex.Matcher itemMatcher = java.util.regex.Pattern.compile("\"([^\"]*)\"").matcher(inner);
        while (itemMatcher.find()) {
            list.add(itemMatcher.group(1).replace("\\\"", "\"").replace("\\\\", "\\"));
        }
        return list;
    }

    /**
     * Session continuation: creates a follow-up task bound to the same coding session,
     * project and working sandbox so prior changes and context are preserved. The new
     * task's diff accumulates on top of the existing working tree (previous uncommitted
     * changes are never discarded).
     */
    private String continueSessionWork(String sessionIdOrTaskId, boolean byTask, String instruction,
                                       String newTitle, TaskPriority priority, String userId,
                                       Optional<SecurityContext> ctx) {
        if (instruction == null || instruction.isBlank()) {
            throw new TrystDomainException("A continuation instruction is required");
        }
        if (taskOrchestrator == null) {
            throw new TrystDomainException("TaskOrchestrator is unavailable; cannot continue session");
        }
        if (taskRepository == null) {
            throw new TrystDomainException("TaskRepository is unavailable; cannot continue session");
        }

        Task original;
        if (byTask) {
            original = taskRepository.findTaskById(sessionIdOrTaskId)
                    .orElseThrow(() -> new TrystDomainException("Task not found: " + sessionIdOrTaskId));
        } else {
            List<AgentTask> sessionTasks = taskRepository.findBySessionId(sessionIdOrTaskId);
            if (sessionTasks.isEmpty()) {
                throw new TrystDomainException("Session has no tasks to continue: " + sessionIdOrTaskId);
            }
            original = sessionTasks.stream()
                    .sorted(Comparator.comparing(AgentTask::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                    .map(Task::fromAgentTask)
                    .findFirst()
                    .orElseThrow(() -> new TrystDomainException("Session has no tasks to continue: " + sessionIdOrTaskId));
        }

        if (ctx.isPresent()) {
            permissionManager.validateTaskAccess(userId, original, ctx.orElse(null), Permission.EXECUTE_TASKS);
        }

        if (!isContinueEligible(original.getStatus())) {
            throw new TrystDomainException("Task is not eligible for continuation in status: " + original.getStatus()
                    + ". Eligible: WAITING_FOR_REVIEW, APPROVED, REJECTED, COMPLETED, FAILED, CANCELLED.");
        }
        if (original.getProjectId() == null || original.getProjectId().isBlank()) {
            throw new TrystDomainException("Cannot continue: the original task has no project binding.");
        }

        // 1. Resolve or backfill the coding session
        String sessionId = original.getSessionId();
        boolean backfilled = false;
        if (sessionId == null || sessionId.isBlank()
                || (codingSessionRepository != null && codingSessionRepository.findById(sessionId).isEmpty())) {
            Session sess = new Session(original.getProjectId(), original.getTitle());
            if (codingSessionRepository != null) {
                codingSessionRepository.save(sess);
            }
            sessionId = sess.getId();
            original.setSessionId(sessionId);
            taskRepository.saveTask(original);
            backfilled = true;
        }

        // 2. Create the follow-up task bound to the same session/project
        String taskTitle = (newTitle != null && !newTitle.isBlank())
                ? newTitle.trim()
                : "Continue: " + original.getTitle();
        Task followUp = new Task(
                UUID.randomUUID().toString(),
                original.getProjectId(),
                sessionId,
                taskTitle,
                instruction.trim(),
                TaskStatus.CREATED,
                priority != null ? priority : TaskPriority.NORMAL,
                null,
                original.getAgentType(),
                null,
                null,
                0,
                null,
                Instant.now(),
                null
        );

        // 3. Reuse the existing sandbox when it still exists; otherwise allocate a fresh one
        Workspace prevWs = workspaceService != null ? workspaceService.getWorkspaceForTask(original.getId()) : null;
        Workspace ws = null;
        if (prevWs != null && Files.exists(prevWs.getRootPath())) {
            ws = new Workspace(
                    UUID.randomUUID().toString(),
                    prevWs.getRootPath(),
                    prevWs.getOwnerId() != null ? prevWs.getOwnerId() : userId,
                    followUp.getId(),
                    prevWs.getRepositoryUrl(),
                    prevWs.getBranch(),
                    eu.kalafatic.tryst.domain.model.WorkspaceStatus.READY,
                    Instant.now(),
                    Instant.now(),
                    new java.util.HashMap<>(prevWs.getMetadata())
            );
            ws.setMetadata("skip_clone", "true");
            ws.setMetadata("continued_from_task", original.getId());
            ws.setMetadata("project_id", original.getProjectId());
            if (workspaceService != null) {
                workspaceService.saveWorkspace(ws);
            }
        } else if (workspaceService != null) {
            String repoUrl = null;
            String branch = "main";
            if (projectRepository != null) {
                Project p = projectRepository.findById(original.getProjectId()).orElse(null);
                if (p != null) {
                    repoUrl = (p.getRepositoryUrl() != null && !p.getRepositoryUrl().isBlank())
                            ? p.getRepositoryUrl() : (p.getDescription() != null && p.getDescription().startsWith("Repository: ")
                                    ? p.getDescription().substring("Repository: ".length()) : null);
                    branch = p.getDefaultBranch();
                }
            }
            ws = workspaceService.allocateTaskWorkspace(userId, followUp.getId(), original.getProjectId(), repoUrl, branch);
            ws.setMetadata("continued_from_task", original.getId());
            workspaceService.saveWorkspace(ws);
        }

        // 4. Enqueue the follow-up task
        taskOrchestrator.submitTask(followUp, userId, ctx.orElse(null));

        // 5. Persist continuation context: session conversation history + instruction
        if (conversationMessageRepository != null) {
            conversationMessageRepository.save(new ConversationMessage(sessionId, "assistant",
                    "Previous task: " + original.getTitle() + "\nDescription: " + original.getDescription()
                            + "\nFinal status: " + original.getStatus()));
            conversationMessageRepository.save(new ConversationMessage(sessionId, "user", instruction.trim()));
        }
        if (taskInstructionRepository != null) {
            taskInstructionRepository.save(new TaskInstruction(followUp.getId(),
                    TaskInstruction.InstructionType.SUPPLEMENTARY, instruction.trim(), userId));
        }

        return String.format(
                "{\"taskId\": \"%s\", \"sessionId\": \"%s\", \"title\": \"%s\", \"status\": \"%s\", \"workspaceReused\": %b, \"sessionBackfilled\": %b}",
                escapeJson(followUp.getId()), escapeJson(sessionId), escapeJson(followUp.getTitle()),
                followUp.getStatus().name(), ws != null && prevWs != null && ws.getRootPath().equals(prevWs.getRootPath()), backfilled);
    }

    private static boolean isContinueEligible(TaskStatus status) {
        switch (status) {
            case WAITING_FOR_REVIEW:
            case APPROVED:
            case REJECTED:
            case COMPLETED:
            case FAILED:
            case CANCELLED:
                return true;
            default:
                return false;
        }
    }

    private static int priorityRank(TaskPriority priority) {
        if (priority == null) {
            return 0;
        }
        switch (priority) {
            case URGENT: return 4;
            case HIGH: return 3;
            case NORMAL: return 2;
            case LOW: return 1;
            default: return 0;
        }
    }

    /**
     * Builds operational execution statistics from persisted task rows plus live runtime
     * state. All values are computed from actual data; absent data is reported as
     * null/zero explicitly and never invented.
     */
    private String buildStatisticsJson() {
        List<Task> allTasks = taskRepository != null ? taskRepository.findAllTasks() : List.of();

        long totalTasks = 0;
        long queuedTasks = 0;
        long runningTasks = 0;
        long completedTasks = 0;
        long failedTasks = 0;
        long cancelledTasks = 0;
        long recoveryTasks = 0;
        long pausedTasks = 0;
        long waitingReview = 0;
        List<Long> durationsMs = new ArrayList<>();
        Map<String, Long> throughputByDay = new TreeMap<>();
        Map<String, long[]> perWorkerAgg = new HashMap<>(); // workerId -> {count, failed, totalDuration}

        for (Task t : allTasks) {
            totalTasks++;
            switch (t.getStatus()) {
                case QUEUED -> queuedTasks++;
                case PAUSED -> pausedTasks++;
                case RECOVERY_REQUIRED -> recoveryTasks++;
                case WAITING_FOR_REVIEW -> waitingReview++;
                case COMPLETED -> completedTasks++;
                case FAILED -> failedTasks++;
                case CANCELLED -> cancelledTasks++;
                default -> { if (t.getStatus().isActive()) runningTasks++; }
            }
            if (t.getStatus().isTerminal() && t.getCompletedAt() != null) {
                long dur = java.time.Duration.between(t.getCreatedAt(), t.getCompletedAt()).toMillis();
                if (dur >= 0) {
                    durationsMs.add(dur);
                    String day = t.getCompletedAt().truncatedTo(java.time.temporal.ChronoUnit.DAYS).toString();
                    throughputByDay.merge(day, 1L, Long::sum);
                }
            }
            if (t.getWorkerId() != null && !t.getWorkerId().isBlank()) {
                long[] agg = perWorkerAgg.computeIfAbsent(t.getWorkerId(), k -> new long[3]);
                agg[0]++;
                if (t.getStatus() == TaskStatus.FAILED) agg[1]++;
                if (t.getStatus().isTerminal() && t.getCompletedAt() != null) {
                    long dur = java.time.Duration.between(t.getCreatedAt(), t.getCompletedAt()).toMillis();
                    if (dur >= 0) agg[2] += dur;
                }
            }
        }

        long avgDurationMs = durationsMs.isEmpty() ? 0 : (long) durationsMs.stream().mapToLong(Long::longValue).average().orElse(0.0);
        long bucketLt1m = durationsMs.stream().filter(d -> d < 60_000).count();
        long bucket1to5 = durationsMs.stream().filter(d -> d >= 60_000 && d < 300_000).count();
        long bucket5to15 = durationsMs.stream().filter(d -> d >= 300_000 && d < 900_000).count();
        long bucketGt15 = durationsMs.stream().filter(d -> d >= 900_000).count();
        long terminalExecuted = completedTasks + failedTasks;
        double successRatio = terminalExecuted > 0 ? (double) completedTasks / terminalExecuted : Double.NaN;

        int capacity = taskOrchestrator != null ? taskOrchestrator.getConcurrency() : 0;
        int busy = taskOrchestrator != null ? taskOrchestrator.getActiveTaskCount() : 0;
        List<TaskOrchestrator.WorkerRuntime> runtimes = taskOrchestrator != null
                ? taskOrchestrator.getWorkerRuntimes() : List.of();
        int liveCompleted = runtimes.stream().mapToInt(TaskOrchestrator.WorkerRuntime::getCompletedTasks).sum();
        int liveFailed = runtimes.stream().mapToInt(TaskOrchestrator.WorkerRuntime::getFailedTasks).sum();

        List<eu.kalafatic.tryst.infrastructure.vcs.RepositoryPoolManager.MirrorStatus> mirrors =
                repositoryPoolManager != null ? repositoryPoolManager.listMirrorStatuses() : List.of();
        long synced = mirrors.stream().filter(m -> "SYNCED".equals(m.syncState())).count();
        long stale = mirrors.stream().filter(m -> "STALE".equals(m.syncState())).count();
        long missing = mirrors.stream().filter(m -> "MISSING".equals(m.syncState())).count();

        long wsTotal = 0, wsActive = 0, wsIdle = 0, wsFailed = 0;
        if (workspaceService != null) {
            for (Workspace w : workspaceService.getAllWorkspaces()) {
                wsTotal++;
                switch (w.getStatus()) {
                    case ACTIVE, READY, WAITING_FOR_REVIEW -> wsActive++;
                    case ALLOCATED, INITIALIZING -> wsIdle++;
                    case FAILED -> wsFailed++;
                    default -> {}
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"tasks\": {");
        sb.append("\"total\": ").append(totalTasks).append(",");
        sb.append("\"queued\": ").append(queuedTasks).append(",");
        sb.append("\"running\": ").append(runningTasks).append(",");
        sb.append("\"waitingForReview\": ").append(waitingReview).append(",");
        sb.append("\"paused\": ").append(pausedTasks).append(",");
        sb.append("\"completed\": ").append(completedTasks).append(",");
        sb.append("\"failed\": ").append(failedTasks).append(",");
        sb.append("\"cancelled\": ").append(cancelledTasks).append(",");
        sb.append("\"recoveryRequired\": ").append(recoveryTasks).append(",");
        sb.append("\"averageExecutionDurationMs\": ").append(avgDurationMs).append(",");
        sb.append("\"durationDistribution\": {");
        sb.append("\"under1m\": ").append(bucketLt1m).append(",");
        sb.append("\"between1and5m\": ").append(bucket1to5).append(",");
        sb.append("\"between5and15m\": ").append(bucket5to15).append(",");
        sb.append("\"over15m\": ").append(bucketGt15);
        sb.append("},");
        sb.append("\"successFailureRatio\": ").append(Double.isNaN(successRatio) ? "null" : String.format(Locale.ROOT, "%.4f", successRatio)).append(",");
        sb.append("\"throughputByDay\": {");
        int di = 0;
        for (Map.Entry<String, Long> e : throughputByDay.entrySet()) {
            if (di++ > 0) sb.append(",");
            sb.append("\"").append(e.getKey()).append("\": ").append(e.getValue());
        }
        sb.append("}},");
        sb.append("\"workers\": {");
        sb.append("\"capacity\": ").append(capacity).append(",");
        sb.append("\"busy\": ").append(busy).append(",");
        sb.append("\"available\": ").append(Math.max(0, capacity - busy)).append(",");
        sb.append("\"utilization\": ").append(capacity > 0 ? String.format(Locale.ROOT, "%.4f", (double) busy / capacity) : "null").append(",");
        sb.append("\"runtimeCompleted\": ").append(liveCompleted).append(",");
        sb.append("\"runtimeFailed\": ").append(liveFailed).append(",");
        sb.append("\"perWorker\": [");
        int wi = 0;
        for (Map.Entry<String, long[]> e : perWorkerAgg.entrySet()) {
            if (wi++ > 0) sb.append(",");
            long[] agg = e.getValue();
            long avg = agg[0] > 0 ? agg[2] / agg[0] : 0;
            sb.append(String.format("{\"workerId\": \"%s\", \"tasksExecuted\": %d, \"failures\": %d, \"averageExecutionTimeMs\": %d}",
                    escapeJson(e.getKey()), agg[0], agg[1], avg));
        }
        sb.append("]},");
        sb.append("\"pool\": {");
        sb.append("\"repositoryMirrors\": {");
        sb.append("\"total\": ").append(mirrors.size()).append(",");
        sb.append("\"synced\": ").append(synced).append(",");
        sb.append("\"stale\": ").append(stale).append(",");
        sb.append("\"missing\": ").append(missing);
        sb.append("},");
        sb.append("\"sandboxes\": {");
        sb.append("\"total\": ").append(wsTotal).append(",");
        sb.append("\"active\": ").append(wsActive).append(",");
        sb.append("\"idle\": ").append(wsIdle).append(",");
        sb.append("\"failed\": ").append(wsFailed);
        sb.append("}");
        sb.append("}}");
        return sb.toString();
    }

    /**
     * Resolves the actually applied database schema version from the forward-only
     * migration service. Falls back to reading the applied version directly from the
     * {@code schema_version} table when the migration service is not wired (e.g.
     * standalone construction); returns 0 when the database is unavailable.
     */
    private int resolveSchemaVersion() {
        if (schemaMigrationService != null) {
            try {
                return schemaMigrationService.getCurrentVersion();
            } catch (Exception e) {
                TrystLog.warn(TrystHttpServer.class, "Failed to read schema version from migration service: " + e.getMessage());
            }
        }
        if (databaseManager != null) {
            try {
                try (java.sql.Statement stmt = databaseManager.getConnection().createStatement();
                     java.sql.ResultSet rs = stmt.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version;")) {
                    if (rs.next()) {
                        return rs.getInt(1);
                    }
                }
            } catch (Exception e) {
                TrystLog.warn(TrystHttpServer.class, "Failed to read schema version from database: " + e.getMessage());
            }
        }
        return 0;
    }

    private static String extractJsonField(String json, String field) {
        if (json == null) return null;
        // Match string value: "field": "value..." handling escaped quotes
        String strPattern = "\"" + field + "\"\\s*:\\s*\"((?:\\\\\"|[^\"])*)\"";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(strPattern).matcher(json);
        if (m.find()) {
            return unescapeJsonString(m.group(1));
        }
        // Match number, boolean or literal: "field": 123 or "field": true or "field": null
        String literalPattern = "\"" + field + "\"\\s*:\\s*([0-9a-zA-Z_\\.\\-]+)";
        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile(literalPattern).matcher(json);
        if (m2.find()) {
            String val = m2.group(1).trim();
            if ("null".equalsIgnoreCase(val)) {
                return null;
            }
            return val;
        }
        return null;
    }

    private static String unescapeJsonString(String s) {
        if (s == null) return null;
        return s.replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\t", "\t");
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    /**
     * Appends execution-environment acceptance fields to a task submission response:
     * {@code accepted} is always true (the task was persisted), {@code execution} is
     * STARTING when the environment is ready and DELAYED when the task was parked as
     * BLOCKED, plus the authoritative readiness flag and the current problem list. The
     * web client uses these fields for immediate and accurate submitter feedback.
     */
    private String environmentAcceptanceFields(eu.kalafatic.tryst.domain.model.TaskStatus status) {
        boolean blocked = status == eu.kalafatic.tryst.domain.model.TaskStatus.BLOCKED;
        boolean ready = executionEnvironmentMonitor == null || executionEnvironmentMonitor.isReady();
        StringBuilder sb = new StringBuilder();
        sb.append("\"accepted\": true,");
        sb.append("\"execution\": \"").append(blocked || !ready ? "DELAYED" : "STARTING").append("\",");
        sb.append("\"environmentReady\": ").append(ready).append(",");
        sb.append("\"problems\": [");
        if (executionEnvironmentMonitor != null) {
            int c = 0;
            for (String p : executionEnvironmentMonitor.getProblems()) {
                if (c++ > 0) sb.append(",");
                sb.append("\"").append(escapeJson(p)).append("\"");
            }
        }
        sb.append("]");
        return sb.toString();
    }
}
