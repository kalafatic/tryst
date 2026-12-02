package eu.kalafatic.tryst.infrastructure.persistence;

import eu.kalafatic.tryst.core.error.TrystInfrastructureException;
import eu.kalafatic.tryst.core.log.TrystLog;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Migration engine tracking schema versions in 'schema_version'
 * and applying versioned migrations sequentially and transactionally.
 */
public class SchemaMigrationService {

    /** Latest schema version of the forward-only migration chain (V1..V23). */
    public static final int LATEST_VERSION = 23;

    public record Migration(int version, String description, List<String> sqlStatements) {}

    private final SqliteDatabaseManager databaseManager;

    public SchemaMigrationService(SqliteDatabaseManager databaseManager) {
        this.databaseManager = Objects.requireNonNull(databaseManager, "databaseManager must not be null");
    }

    public synchronized void migrate() {
        synchronized (databaseManager.getLock()) {
            Connection conn = databaseManager.getConnection();
            ensureSchemaVersionTable(conn);

            int currentVersion = getCurrentVersion(conn);
            List<Migration> availableMigrations = getMigrations();

            int appliedCount = 0;
            for (Migration migration : availableMigrations) {
                if (migration.version() > currentVersion) {
                    applyMigration(conn, migration);
                    appliedCount++;
                }
            }
            TrystLog.info(SchemaMigrationService.class, "Database schema migration check complete. Applied migrations: " +
                    appliedCount + " (Current schema version: " + getCurrentVersion(conn) + ")");
        }
    }

    private void ensureSchemaVersionTable(Connection conn) {
        String sql = """
            CREATE TABLE IF NOT EXISTS schema_version (
                version INTEGER PRIMARY KEY,
                description TEXT NOT NULL,
                applied_at TEXT NOT NULL
            );
        """;
        try (Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
        } catch (SQLException e) {
            throw new TrystInfrastructureException("Failed to create schema_version table", e);
        }
    }

    public int getCurrentVersion() {
        synchronized (databaseManager.getLock()) {
            return getCurrentVersion(databaseManager.getConnection());
        }
    }

    private int getCurrentVersion(Connection conn) {
        ensureSchemaVersionTable(conn);
        String sql = "SELECT COALESCE(MAX(version), 0) FROM schema_version;";
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) {
                return rs.getInt(1);
            }
            return 0;
        } catch (SQLException e) {
            throw new TrystInfrastructureException("Failed to read schema_version", e);
        }
    }

    private void applyMigration(Connection conn, Migration migration) {
        TrystLog.info(SchemaMigrationService.class,
                "Applying schema migration V" + migration.version() + ": " + migration.description());

        databaseManager.runInTransaction(() -> {
            try {
                try (Statement stmt = conn.createStatement()) {
                    for (String sql : migration.sqlStatements()) {
                        stmt.execute(sql);
                    }
                }

                String insertSql = "INSERT INTO schema_version (version, description, applied_at) VALUES (?, ?, ?);";
                try (PreparedStatement pstmt = conn.prepareStatement(insertSql)) {
                    pstmt.setInt(1, migration.version());
                    pstmt.setString(2, migration.description());
                    pstmt.setString(3, Instant.now().toString());
                    pstmt.executeUpdate();
                }
            } catch (SQLException e) {
                throw new TrystInfrastructureException(
                        "Migration V" + migration.version() + " failed: " + migration.description(), e);
            }
        });

        TrystLog.info(SchemaMigrationService.class,
                "Schema migration V" + migration.version() + " applied successfully.");
    }

    private List<Migration> getMigrations() {
        List<Migration> migrations = new ArrayList<>();

        // V1: Initial Normalized Relational Schema
        List<String> v1Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS projects (
                    id TEXT PRIMARY KEY,
                    owner_id TEXT NOT NULL DEFAULT 'default-user',
                    name TEXT NOT NULL,
                    description TEXT,
                    location TEXT NOT NULL,
                    active INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_projects_active ON projects(active);",
                "CREATE INDEX IF NOT EXISTS idx_projects_owner ON projects(owner_id);",

                """
                CREATE TABLE IF NOT EXISTS workspaces (
                    id TEXT PRIMARY KEY,
                    root_path TEXT NOT NULL,
                    active_project_id TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (active_project_id) REFERENCES projects(id) ON DELETE SET NULL
                );
                """,

                """
                CREATE TABLE IF NOT EXISTS sessions (
                    id TEXT PRIMARY KEY,
                    project_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    status TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (project_id) REFERENCES projects(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_sessions_project_id ON sessions(project_id);",
                "CREATE INDEX IF NOT EXISTS idx_sessions_status ON sessions(status);",

                """
                CREATE TABLE IF NOT EXISTS tasks (
                    id TEXT PRIMARY KEY,
                    project_id TEXT,
                    session_id TEXT,
                    title TEXT NOT NULL,
                    description TEXT,
                    status TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    completed_at TEXT,
                    FOREIGN KEY (project_id) REFERENCES projects(id) ON DELETE SET NULL,
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE SET NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_tasks_project_id ON tasks(project_id);",
                "CREATE INDEX IF NOT EXISTS idx_tasks_session_id ON tasks(session_id);",
                "CREATE INDEX IF NOT EXISTS idx_tasks_status ON tasks(status);",

                """
                CREATE TABLE IF NOT EXISTS conversation_messages (
                    id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_messages_session_created ON conversation_messages(session_id, created_at);",

                """
                CREATE TABLE IF NOT EXISTS execution_results (
                    id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL,
                    exit_code INTEGER NOT NULL,
                    output TEXT,
                    error_output TEXT,
                    duration_ms INTEGER NOT NULL,
                    completed_at TEXT NOT NULL,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_results_task_id ON execution_results(task_id);",

                """
                CREATE TABLE IF NOT EXISTS agents (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL UNIQUE,
                    model_name TEXT NOT NULL,
                    system_prompt TEXT,
                    configuration_json TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );
                """
        );
        migrations.add(new Migration(1, "Initial relational schema", v1Statements));

        // V2: Project Isolation & Code Review Center Schema
        List<String> v2Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS code_reviews (
                    id TEXT PRIMARY KEY,
                    project_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    branch TEXT NOT NULL,
                    status TEXT NOT NULL,
                    initial_diff TEXT,
                    effective_diff TEXT,
                    content_fingerprint TEXT,
                    approved_fingerprint TEXT,
                    commit_hash TEXT,
                    approved_by TEXT,
                    rejected_by TEXT,
                    rejection_reason TEXT,
                    build_status TEXT,
                    test_summary TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (project_id) REFERENCES projects(id) ON DELETE CASCADE,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_code_reviews_project ON code_reviews(project_id);",
                "CREATE INDEX IF NOT EXISTS idx_code_reviews_task ON code_reviews(task_id);",
                "CREATE INDEX IF NOT EXISTS idx_code_reviews_status ON code_reviews(status);",

                """
                CREATE TABLE IF NOT EXISTS review_file_edits (
                    id TEXT PRIMARY KEY,
                    review_id TEXT NOT NULL,
                    file_path TEXT NOT NULL,
                    original_content TEXT,
                    modified_content TEXT,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (review_id) REFERENCES code_reviews(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_review_file_edits_review ON review_file_edits(review_id);"
        );
        migrations.add(new Migration(2, "Project isolation and code review persistence", v2Statements));

        // V3: Production Platform - Users, Sessions, Audit, Telemetry, Notifications, and Managed Processes
        List<String> v3Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS users (
                    id TEXT PRIMARY KEY,
                    username TEXT NOT NULL UNIQUE,
                    password_hash TEXT NOT NULL,
                    salt TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'USER',
                    active INTEGER NOT NULL DEFAULT 1,
                    locked INTEGER NOT NULL DEFAULT 0,
                    failed_attempts INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_users_username ON users(username);",
                "CREATE INDEX IF NOT EXISTS idx_users_role ON users(role);",

                """
                CREATE TABLE IF NOT EXISTS user_sessions (
                    id TEXT PRIMARY KEY,
                    user_id TEXT NOT NULL,
                    token_hash TEXT NOT NULL UNIQUE,
                    client_ip TEXT,
                    user_agent TEXT,
                    expires_at TEXT NOT NULL,
                    revoked INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL,
                    last_activity TEXT NOT NULL,
                    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_user_sessions_user ON user_sessions(user_id);",
                "CREATE INDEX IF NOT EXISTS idx_user_sessions_token ON user_sessions(token_hash);",
                "CREATE INDEX IF NOT EXISTS idx_user_sessions_revoked ON user_sessions(revoked);",

                """
                CREATE TABLE IF NOT EXISTS audit_events (
                    id TEXT PRIMARY KEY,
                    event_time TEXT NOT NULL,
                    actor_id TEXT NOT NULL,
                    action TEXT NOT NULL,
                    target_type TEXT NOT NULL,
                    target_id TEXT,
                    project_id TEXT,
                    task_id TEXT,
                    outcome TEXT NOT NULL,
                    details_json TEXT
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_audit_events_time ON audit_events(event_time);",
                "CREATE INDEX IF NOT EXISTS idx_audit_events_actor ON audit_events(actor_id);",
                "CREATE INDEX IF NOT EXISTS idx_audit_events_action ON audit_events(action);",
                "CREATE INDEX IF NOT EXISTS idx_audit_events_project ON audit_events(project_id);",

                """
                CREATE TABLE IF NOT EXISTS telemetry_snapshots (
                    id TEXT PRIMARY KEY,
                    timestamp TEXT NOT NULL,
                    cpu_system REAL,
                    cpu_process REAL,
                    memory_heap_used INTEGER,
                    memory_heap_max INTEGER,
                    memory_system_used INTEGER,
                    disk_workspace_used INTEGER,
                    disk_workspace_total INTEGER,
                    active_sessions INTEGER,
                    queued_tasks INTEGER,
                    running_tasks INTEGER,
                    ai_latency_ms REAL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_telemetry_time ON telemetry_snapshots(timestamp);",

                """
                CREATE TABLE IF NOT EXISTS notifications (
                    id TEXT PRIMARY KEY,
                    user_id TEXT NOT NULL,
                    type TEXT NOT NULL,
                    title TEXT NOT NULL,
                    message TEXT NOT NULL,
                    reference_type TEXT,
                    reference_id TEXT,
                    is_read INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_notifications_user_read ON notifications(user_id, is_read);",

                """
                CREATE TABLE IF NOT EXISTS managed_processes (
                    id TEXT PRIMARY KEY,
                    task_id TEXT,
                    pid INTEGER NOT NULL,
                    command_class TEXT NOT NULL,
                    working_dir TEXT NOT NULL,
                    start_time TEXT NOT NULL,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL,
                    exit_code INTEGER,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE SET NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_managed_processes_task ON managed_processes(task_id);",
                "CREATE INDEX IF NOT EXISTS idx_managed_processes_status ON managed_processes(status);"
        );
        migrations.add(new Migration(3, "Production platform security, observability and operational intelligence", v3Statements));

        // V4: AI Providers and Model Publication Catalog
        List<String> v4Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS ai_providers (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    provider_type TEXT NOT NULL,
                    endpoint TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    health_status TEXT NOT NULL DEFAULT 'UNKNOWN',
                    last_checked_at TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_ai_providers_enabled ON ai_providers(enabled);",

                """
                CREATE TABLE IF NOT EXISTS ai_models (
                    id TEXT PRIMARY KEY,
                    provider_id TEXT NOT NULL,
                    model_identifier TEXT NOT NULL,
                    display_name TEXT NOT NULL,
                    capabilities_json TEXT,
                    context_limit INTEGER NOT NULL DEFAULT 4096,
                    available INTEGER NOT NULL DEFAULT 1,
                    published INTEGER NOT NULL DEFAULT 1,
                    min_role TEXT NOT NULL DEFAULT 'USER',
                    last_verified_at TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (provider_id) REFERENCES ai_providers(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_ai_models_provider ON ai_models(provider_id);",
                "CREATE INDEX IF NOT EXISTS idx_ai_models_available ON ai_models(available);",
                "CREATE INDEX IF NOT EXISTS idx_ai_models_published ON ai_models(published);"
        );
        migrations.add(new Migration(4, "AI providers and model publication catalog", v4Statements));

        // V5: Asynchronous Task Execution Infrastructure & Event Audit
        List<String> v5Statements = List.of(
                """
                ALTER TABLE tasks ADD COLUMN priority TEXT NOT NULL DEFAULT 'NORMAL';
                """,
                """
                ALTER TABLE tasks ADD COLUMN agent_id TEXT;
                """,
                """
                ALTER TABLE tasks ADD COLUMN worker_id TEXT;
                """,
                """
                ALTER TABLE tasks ADD COLUMN execution_result_id TEXT;
                """,
                """
                ALTER TABLE tasks ADD COLUMN review_id TEXT;
                """,
                """
                ALTER TABLE tasks ADD COLUMN rework_count INTEGER NOT NULL DEFAULT 0;
                """,
                """
                ALTER TABLE tasks ADD COLUMN failure_reason TEXT;
                """,
                "CREATE INDEX IF NOT EXISTS idx_tasks_worker_id ON tasks(worker_id);",
                "CREATE INDEX IF NOT EXISTS idx_tasks_priority ON tasks(priority);",

                """
                CREATE TABLE IF NOT EXISTS task_events (
                    id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    status TEXT NOT NULL,
                    message TEXT NOT NULL,
                    details TEXT,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_task_events_task ON task_events(task_id);",
                "CREATE INDEX IF NOT EXISTS idx_task_events_timestamp ON task_events(timestamp);"
        );
        migrations.add(new Migration(5, "Asynchronous task execution infrastructure and event logs", v5Statements));

        // V6: Production Workspace and Sandbox Management
        List<String> v6Statements = List.of(
                """
                ALTER TABLE workspaces ADD COLUMN owner_id TEXT NOT NULL DEFAULT 'default-user';
                """,
                """
                ALTER TABLE workspaces ADD COLUMN task_id TEXT;
                """,
                """
                ALTER TABLE workspaces ADD COLUMN status TEXT NOT NULL DEFAULT 'ACTIVE';
                """,
                """
                ALTER TABLE workspaces ADD COLUMN repository_url TEXT;
                """,
                """
                ALTER TABLE workspaces ADD COLUMN branch TEXT NOT NULL DEFAULT 'main';
                """,
                """
                ALTER TABLE workspaces ADD COLUMN metadata_json TEXT;
                """,
                "CREATE INDEX IF NOT EXISTS idx_workspaces_owner_id ON workspaces(owner_id);",
                "CREATE INDEX IF NOT EXISTS idx_workspaces_task_id ON workspaces(task_id);",
                "CREATE INDEX IF NOT EXISTS idx_workspaces_status ON workspaces(status);"
        );
        migrations.add(new Migration(6, "Production workspace and sandbox lifecycle isolation", v6Statements));

        // V7: Add agent_type column to tasks table
        List<String> v7Statements = List.of(
                """
                ALTER TABLE tasks ADD COLUMN agent_type TEXT;
                """,
                "CREATE INDEX IF NOT EXISTS idx_tasks_agent_type ON tasks(agent_type);"
        );
        migrations.add(new Migration(7, "Add agent_type column to tasks table", v7Statements));

        // V8: GitHub Credentials Storage (Encrypted at rest)
        List<String> v8Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS github_credentials (
                    id TEXT PRIMARY KEY,
                    user_id TEXT NOT NULL UNIQUE,
                    github_username TEXT NOT NULL,
                    encrypted_token TEXT NOT NULL,
                    scopes TEXT,
                    token_type TEXT NOT NULL DEFAULT 'pat',
                    expires_at TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_github_credentials_user ON github_credentials(user_id);",
                "CREATE INDEX IF NOT EXISTS idx_github_credentials_username ON github_credentials(github_username);"
        );
        migrations.add(new Migration(8, "Secure GitHub credentials storage encrypted at rest", v8Statements));

        // V9: Interactive Web Code Review Center Revisions & Comments
        List<String> v9Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS review_revisions (
                    id TEXT PRIMARY KEY,
                    review_id TEXT NOT NULL,
                    revision_number INTEGER NOT NULL,
                    diff TEXT,
                    explanation TEXT,
                    build_status TEXT,
                    test_summary TEXT,
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (review_id) REFERENCES code_reviews(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_review_revisions_review_id ON review_revisions(review_id);",
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_review_revisions_rev_num ON review_revisions(review_id, revision_number);",

                """
                CREATE TABLE IF NOT EXISTS review_comments (
                    id TEXT PRIMARY KEY,
                    review_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    revision_number INTEGER NOT NULL,
                    file_path TEXT,
                    diff_side TEXT,
                    start_line INTEGER,
                    end_line INTEGER,
                    code_context TEXT,
                    comment_type TEXT,
                    content TEXT NOT NULL,
                    author_id TEXT,
                    resolved INTEGER DEFAULT 0,
                    include_in_rework INTEGER DEFAULT 0,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (review_id) REFERENCES code_reviews(id) ON DELETE CASCADE,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_review_comments_review_id ON review_comments(review_id);",
                "CREATE INDEX IF NOT EXISTS idx_review_comments_task_id ON review_comments(task_id);",

                """
                ALTER TABLE code_reviews ADD COLUMN ai_explanation TEXT;
                """,
                """
                ALTER TABLE code_reviews ADD COLUMN revision_count INTEGER DEFAULT 1;
                """
        );
        migrations.add(new Migration(9, "Interactive web code review revisions and comments", v9Statements));

        // V15: Task Recovery Checkpoints and Granular Persistence
        List<String> v15Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS task_recovery_checkpoints (
                    id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL,
                    stage TEXT NOT NULL,
                    checkpoint_data TEXT,
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_recovery_checkpoints_task ON task_recovery_checkpoints(task_id);",
                "CREATE INDEX IF NOT EXISTS idx_recovery_checkpoints_created ON task_recovery_checkpoints(created_at);"
        );
        migrations.add(new Migration(15, "Task recovery checkpoints and granular persistence", v15Statements));

        // V10: Notification Preferences, Deduplication, and Sequential Reconnection Replay
        List<String> v10Statements = List.of(
                """
                ALTER TABLE notifications ADD COLUMN dedup_key TEXT;
                """,
                """
                ALTER TABLE notifications ADD COLUMN seq_num INTEGER DEFAULT 0;
                """,
                "CREATE INDEX IF NOT EXISTS idx_notifications_user_dedup ON notifications(user_id, dedup_key);",
                "CREATE INDEX IF NOT EXISTS idx_notifications_seq ON notifications(seq_num);",
                "CREATE INDEX IF NOT EXISTS idx_notifications_ref ON notifications(reference_type, reference_id);",
                """
                CREATE TABLE IF NOT EXISTS notification_preferences (
                    user_id TEXT PRIMARY KEY,
                    browser_enabled INTEGER NOT NULL DEFAULT 1,
                    in_app_enabled INTEGER NOT NULL DEFAULT 1,
                    enabled_types_json TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
                );
                """
        );
        migrations.add(new Migration(10, "Notification preferences, deduplication, and sequential stream replay", v10Statements));

        // V11: Final Approval, Blocking Review Comments, and Git Delivery Traceability
        List<String> v11Statements = List.of(
                """
                ALTER TABLE code_reviews ADD COLUMN approved_revision INTEGER;
                """,
                """
                ALTER TABLE review_comments ADD COLUMN blocking INTEGER DEFAULT 1;
                """,
                """
                CREATE TABLE IF NOT EXISTS git_commits (
                    id TEXT PRIMARY KEY,
                    commit_hash TEXT NOT NULL,
                    review_id TEXT NOT NULL,
                    task_id TEXT,
                    project_id TEXT NOT NULL,
                    revision_number INTEGER NOT NULL,
                    author_id TEXT NOT NULL,
                    commit_message TEXT NOT NULL,
                    content_fingerprint TEXT NOT NULL,
                    branch TEXT NOT NULL,
                    files_changed INTEGER DEFAULT 0,
                    status TEXT NOT NULL,
                    committed_at TEXT NOT NULL,
                    pushed_at TEXT,
                    FOREIGN KEY (review_id) REFERENCES code_reviews(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_git_commits_review ON git_commits(review_id);",
                "CREATE INDEX IF NOT EXISTS idx_git_commits_project ON git_commits(project_id);",
                "CREATE INDEX IF NOT EXISTS idx_git_commits_hash ON git_commits(commit_hash);"
        );
        migrations.add(new Migration(11, "Final approval, blocking review comments, and Git delivery traceability", v11Statements));

        // V12: Task Intake and Supplementary Instructions
        List<String> v12Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS task_instructions (
                    id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL,
                    instruction_type TEXT NOT NULL,
                    content TEXT NOT NULL,
                    author_id TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_task_instructions_task ON task_instructions(task_id);",
                "CREATE INDEX IF NOT EXISTS idx_task_instructions_type ON task_instructions(instruction_type);"
        );
        migrations.add(new Migration(12, "Intelligent task intake and supplementary instructions", v12Statements));

        // V13: TEIP 1.0 EVO Integration Configuration, Executions and Events
        List<String> v13Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS evo_configurations (
                    id TEXT PRIMARY KEY,
                    endpoint TEXT NOT NULL,
                    auth_token TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 0,
                    timeout_seconds INTEGER NOT NULL DEFAULT 60,
                    max_retries INTEGER NOT NULL DEFAULT 3,
                    updated_at TEXT NOT NULL
                );
                """,
                """
                CREATE TABLE IF NOT EXISTS evo_executions (
                    id TEXT PRIMARY KEY,
                    tryst_task_id TEXT NOT NULL,
                    tryst_session_id TEXT,
                    evo_execution_id TEXT,
                    evo_session_id TEXT,
                    capability TEXT NOT NULL,
                    ai_mode TEXT NOT NULL,
                    status TEXT NOT NULL,
                    phase TEXT,
                    progress REAL DEFAULT 0.0,
                    last_sequence INTEGER DEFAULT 0,
                    idempotency_key TEXT,
                    summary TEXT,
                    error TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (tryst_task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_evo_executions_task ON evo_executions(tryst_task_id);",
                "CREATE INDEX IF NOT EXISTS idx_evo_executions_evo_id ON evo_executions(evo_execution_id);",
                "CREATE INDEX IF NOT EXISTS idx_evo_executions_idempotency ON evo_executions(idempotency_key);",
                """
                CREATE TABLE IF NOT EXISTS evo_execution_events (
                    event_id TEXT PRIMARY KEY,
                    execution_id TEXT NOT NULL,
                    sequence INTEGER NOT NULL,
                    event_type TEXT NOT NULL,
                    correlation_id TEXT,
                    timestamp TEXT NOT NULL,
                    data_json TEXT NOT NULL,
                    FOREIGN KEY (execution_id) REFERENCES evo_executions(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_evo_events_exec_seq ON evo_execution_events(execution_id, sequence);"
        );
        migrations.add(new Migration(13, "TEIP 1.0 EVO integration configuration, executions and events", v13Statements));

        // V14: Workflows, Advanced Scheduling, Execution Pool, and Repository Mirrors
        List<String> v14Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS workflow_definitions (
                    id TEXT PRIMARY KEY,
                    owner_id TEXT NOT NULL,
                    project_id TEXT,
                    name TEXT NOT NULL,
                    description TEXT,
                    version INTEGER NOT NULL DEFAULT 1,
                    graph_json TEXT NOT NULL,
                    is_template INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_workflow_defs_owner ON workflow_definitions(owner_id);",
                "CREATE INDEX IF NOT EXISTS idx_workflow_defs_proj ON workflow_definitions(project_id);",
                """
                CREATE TABLE IF NOT EXISTS workflow_executions (
                    id TEXT PRIMARY KEY,
                    workflow_definition_id TEXT NOT NULL,
                    project_id TEXT,
                    status TEXT NOT NULL,
                    current_node_id TEXT,
                    execution_state_json TEXT NOT NULL,
                    triggered_by TEXT,
                    created_at TEXT NOT NULL,
                    started_at TEXT,
                    completed_at TEXT,
                    FOREIGN KEY (workflow_definition_id) REFERENCES workflow_definitions(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_workflow_exec_wf ON workflow_executions(workflow_definition_id);",
                "CREATE INDEX IF NOT EXISTS idx_workflow_exec_status ON workflow_executions(status);",
                """
                CREATE TABLE IF NOT EXISTS task_schedules (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    project_id TEXT,
                    user_id TEXT,
                    schedule_type TEXT NOT NULL,
                    cron_expression TEXT,
                    scheduled_time TEXT,
                    task_payload_json TEXT NOT NULL,
                    status TEXT NOT NULL,
                    last_executed_at TEXT,
                    next_execution_at TEXT,
                    execution_count INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_schedules_next_run ON task_schedules(next_execution_at);",
                "CREATE INDEX IF NOT EXISTS idx_schedules_status ON task_schedules(status);",
                """
                CREATE TABLE IF NOT EXISTS repository_mirrors (
                    id TEXT PRIMARY KEY,
                    project_id TEXT,
                    remote_url TEXT NOT NULL UNIQUE,
                    mirror_path TEXT NOT NULL,
                    default_branch TEXT NOT NULL DEFAULT 'main',
                    last_synced_at TEXT NOT NULL,
                    mirror_fingerprint TEXT NOT NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_repo_mirrors_proj ON repository_mirrors(project_id);",
                "CREATE INDEX IF NOT EXISTS idx_repo_mirrors_url ON repository_mirrors(remote_url);"
        );
        migrations.add(new Migration(14, "Workflows, advanced scheduling, execution pool and repository mirrors", v14Statements));

        // V16: TEIP 1.1 — persisted granted MCP tool scopes on executions (authorization
        // source of truth for the TRYST MCP tool plane, TEIP 1.1 §8.4).
        List<String> v16Statements = List.of(
                "ALTER TABLE evo_executions ADD COLUMN granted_scopes TEXT NOT NULL DEFAULT '';"
        );
        migrations.add(new Migration(16, "TEIP 1.1 granted MCP tool scopes on EVO executions", v16Statements));

        // V17: Connected-application registry (Phase 3, A-14) — persisted application
        // descriptors and the selected application id.
        List<String> v17Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS connected_applications (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    application_type TEXT NOT NULL,
                    capabilities TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    status TEXT NOT NULL DEFAULT 'UNKNOWN',
                    status_message TEXT NOT NULL DEFAULT '',
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_connected_apps_type ON connected_applications(application_type);",
                """
                CREATE TABLE IF NOT EXISTS connected_application_state (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                """
        );
        migrations.add(new Migration(17, "Connected-application registry descriptors and selection", v17Statements));

        // V18: DStudio Harness Platform connection configuration (Phase 4, WP-4-FINAL.2).
        // Non-secret provider configuration persisted so the DStudio connector survives
        // restarts; the TEIP auth token is intentionally NOT persisted (runtime-only,
        // system property / environment).
        List<String> v18Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS dstudio_configurations (
                    id TEXT PRIMARY KEY,
                    endpoint TEXT NOT NULL,
                    harness TEXT NOT NULL DEFAULT '',
                    model TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    timeout_seconds INTEGER NOT NULL DEFAULT 1800,
                    updated_at TEXT NOT NULL
                );
                """
        );
        migrations.add(new Migration(18, "DStudio Harness Platform connection configuration", v18Statements));

        // V19: Studio subsystem tables referenced by DefaultStudioService
        // (alternatives, development plans). Completes the schema for the studio
        // proposal/plan persistence in the existing forward-only migration chain.
        List<String> v19Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS studio_alternatives (
                    id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    advantages TEXT NOT NULL DEFAULT '',
                    disadvantages TEXT NOT NULL DEFAULT '',
                    affected_files TEXT NOT NULL DEFAULT '',
                    risks TEXT NOT NULL DEFAULT '',
                    compatibility_impact TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'PROPOSED',
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_studio_alternatives_task ON studio_alternatives(task_id);",
                """
                CREATE TABLE IF NOT EXISTS studio_plans (
                    id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL,
                    step_order INTEGER NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'PENDING',
                    updated_at TEXT NOT NULL,
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_studio_plans_task ON studio_plans(task_id);"
        );
        migrations.add(new Migration(19, "Studio alternatives and development plan tables", v19Statements));

        // V20: DCode coding harness connection configuration (Phase 6, WP-6.6).
        // Non-secret provider configuration persisted so the DCode connector survives
        // restarts; the DCode bearer token is intentionally NOT persisted (runtime-only,
        // system property / environment).
        List<String> v20Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS dcode_configurations (
                    id TEXT PRIMARY KEY,
                    endpoint TEXT NOT NULL,
                    provider_id TEXT NOT NULL DEFAULT '',
                    model TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    timeout_seconds INTEGER NOT NULL DEFAULT 1800,
                    updated_at TEXT NOT NULL
                );
                """
        );
        migrations.add(new Migration(20, "DCode coding harness connection configuration", v20Statements));

        // V21: Unified multi-harness / multi-provider / multi-agent control platform:
        // evolves the existing V4 provider catalog (ai_providers) with default model and
        // encrypted configuration, adds provider state (default selection), scope-based
        // execution configurations (GLOBAL/PROJECT/TASK), immutable per-task execution
        // snapshots, and the agents table extension for reusable agent profiles. Secrets
        // (API keys) are stored AES/GCM-encrypted via SecretCodec, never as plaintext.
        List<String> v21Statements = List.of(
                "ALTER TABLE ai_providers ADD COLUMN default_model TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE ai_providers ADD COLUMN config_json TEXT NOT NULL DEFAULT '{}';",
                """
                CREATE TABLE IF NOT EXISTS ai_provider_state (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                """,
                """
                CREATE TABLE IF NOT EXISTS execution_configurations (
                    scope TEXT NOT NULL,
                    scope_key TEXT NOT NULL,
                    config_json TEXT NOT NULL DEFAULT '{}',
                    updated_at TEXT NOT NULL,
                    PRIMARY KEY (scope, scope_key)
                );
                """,
                """
                CREATE TABLE IF NOT EXISTS task_execution_snapshots (
                    task_id TEXT PRIMARY KEY,
                    config_json TEXT NOT NULL DEFAULT '{}',
                    created_at TEXT NOT NULL
                );
                """,
                "ALTER TABLE agents ADD COLUMN role TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE agents ADD COLUMN description TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE agents ADD COLUMN tool_permissions TEXT NOT NULL DEFAULT '[]';",
                "ALTER TABLE agents ADD COLUMN restrictions TEXT NOT NULL DEFAULT '[]';",
                "ALTER TABLE agents ADD COLUMN preferred_harness TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE agents ADD COLUMN preferred_provider TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE agents ADD COLUMN preferred_model TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE agents ADD COLUMN execution_parameters_json TEXT NOT NULL DEFAULT '{}';"
        );
        migrations.add(new Migration(21, "Unified AI execution environment configuration (providers, execution configurations, snapshots, agent profiles)", v21Statements));

        // V22: Project-level coding configuration (repository URL, default branch,
        // build/test commands, project instructions) and operational indexes for task,
        // commit and review queries. Backward-conscious: all new columns have defaults,
        // existing rows remain valid.
        List<String> v22Statements = List.of(
                "ALTER TABLE projects ADD COLUMN repository_url TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE projects ADD COLUMN default_branch TEXT NOT NULL DEFAULT 'main';",
                "ALTER TABLE projects ADD COLUMN build_command TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE projects ADD COLUMN test_command TEXT NOT NULL DEFAULT '';",
                "ALTER TABLE projects ADD COLUMN instructions TEXT NOT NULL DEFAULT '';",
                "CREATE INDEX IF NOT EXISTS idx_tasks_created ON tasks(created_at);",
                "CREATE INDEX IF NOT EXISTS idx_git_commits_task ON git_commits(task_id);",
                "CREATE INDEX IF NOT EXISTS idx_code_reviews_created ON code_reviews(created_at);",
                "CREATE INDEX IF NOT EXISTS idx_execution_results_task ON execution_results(task_id);"
        );
        migrations.add(new Migration(22, "Project coding configuration columns and operational indexes", v22Statements));

        // V23: unified AI-assisted diagnostics and resolution framework. Every diagnostic
        // occurrence keeps its structured diagnosis, evidence, recommended action and the
        // lifecycle/resolution history. Append-only in spirit: rows are updated only for
        // their status and history.
        List<String> v23Statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS diagnostics (
                    occurrence_id TEXT PRIMARY KEY,
                    diagnostic_id TEXT NOT NULL,
                    task_id TEXT NOT NULL DEFAULT '',
                    operation TEXT NOT NULL DEFAULT '',
                    category TEXT NOT NULL,
                    severity TEXT NOT NULL,
                    title TEXT NOT NULL,
                    explanation TEXT NOT NULL DEFAULT '',
                    root_cause TEXT NOT NULL DEFAULT '',
                    confidence TEXT NOT NULL,
                    status TEXT NOT NULL,
                    evidence_text TEXT NOT NULL DEFAULT '',
                    recommended_action TEXT NOT NULL DEFAULT '',
                    history_text TEXT NOT NULL DEFAULT '',
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );
                """,
                "CREATE INDEX IF NOT EXISTS idx_diagnostics_task ON diagnostics(task_id);",
                "CREATE INDEX IF NOT EXISTS idx_diagnostics_created ON diagnostics(created_at);"
        );
        migrations.add(new Migration(23, "AI-assisted diagnostics and resolution framework", v23Statements));

        return migrations;
    }
}
