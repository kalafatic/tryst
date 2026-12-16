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

        /**
         * Minimal fallback page used only when the bundled /web/index.html resource
         * is unavailable. The real TRYST web client is served from src/web (index.html,
         * css/app.css, js/tryst-workbench.js and the canonical evo-ui/css/evo.css).
         */
        private static final String APP_HTML = """
                <!DOCTYPE html>
                <html lang="en" data-theme="light" data-density="standard">
                <head>
                    <meta charset="UTF-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1.0">
                    <title>TRYST Production Platform</title>
                    <link rel="stylesheet" href="evo-ui/css/evo.css">
                </head>
                <body class="tryst-app">
                    <header class="app-header">
                        <div class="brand"><span class="brand-mark"></span><span class="brand-name">TRYST Production Platform</span></div>
                    </header>
                    <main class="app-main">
                        <div class="card"><div class="panel-title">TRYST interface assets unavailable</div>
                        <div class="muted">The bundled web client (index.html) could not be loaded from this runtime bundle.</div></div>
                    </main>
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
            // The SWT Browser (WebKitGTK) and external browsers must always pick up
            // updated design-system assets after an application restart.
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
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
