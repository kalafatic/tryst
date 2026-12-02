package eu.kalafatic.tryst.infrastructure.persistence.repository;

import eu.kalafatic.tryst.core.error.TrystInfrastructureException;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticCategory;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticRecord;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticSeverity;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticStatus;
import eu.kalafatic.tryst.domain.diagnostics.RootCauseConfidence;
import eu.kalafatic.tryst.domain.repository.DiagnosticRepository;
import eu.kalafatic.tryst.infrastructure.persistence.SqliteDatabaseManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * SQLite persistence of diagnostic occurrences and their resolution history (schema V23,
 * table {@code diagnostics}). Diagnostics never contain secrets: evidence values are the
 * observations produced by the diagnostic rules.
 */
public class SqliteDiagnosticRepository implements DiagnosticRepository {

    private final SqliteDatabaseManager databaseManager;

    public SqliteDiagnosticRepository(SqliteDatabaseManager databaseManager) {
        this.databaseManager = Objects.requireNonNull(databaseManager,
                "databaseManager must not be null");
    }

    @Override
    public void save(DiagnosticRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        String sql = """
            INSERT INTO diagnostics (occurrence_id, diagnostic_id, task_id, operation,
                category, severity, title, explanation, root_cause, confidence, status,
                evidence_text, recommended_action, history_text, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(occurrence_id) DO UPDATE SET
                status = excluded.status,
                history_text = excluded.history_text,
                updated_at = excluded.updated_at
        """;
        synchronized (databaseManager.getLock()) {
            Connection conn = databaseManager.getConnection();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setString(1, record.occurrenceId());
                pstmt.setString(2, record.diagnosticId());
                pstmt.setString(3, record.taskId());
                pstmt.setString(4, record.operation());
                pstmt.setString(5, record.category().name());
                pstmt.setString(6, record.severity().name());
                pstmt.setString(7, record.title());
                pstmt.setString(8, record.explanation());
                pstmt.setString(9, record.rootCause());
                pstmt.setString(10, record.confidence().name());
                pstmt.setString(11, record.status().name());
                pstmt.setString(12, record.evidenceText());
                pstmt.setString(13, record.recommendedAction());
                pstmt.setString(14, record.historyText());
                pstmt.setString(15, record.createdAt().toString());
                pstmt.setString(16, record.updatedAt().toString());
                pstmt.executeUpdate();
            } catch (SQLException e) {
                throw new TrystInfrastructureException("Failed to save diagnostic record", e);
            }
        }
    }

    @Override
    public Optional<DiagnosticRecord> find(String occurrenceId) {
        String sql = "SELECT * FROM diagnostics WHERE occurrence_id = ?";
        synchronized (databaseManager.getLock()) {
            Connection conn = databaseManager.getConnection();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setString(1, occurrenceId);
                try (ResultSet rs = pstmt.executeQuery()) {
                    return rs.next() ? Optional.of(read(rs)) : Optional.empty();
                }
            } catch (SQLException e) {
                throw new TrystInfrastructureException("Failed to load diagnostic record", e);
            }
        }
    }

    @Override
    public void updateStatus(String occurrenceId, DiagnosticStatus status, String note,
            Instant updatedAt) {
        String sql = """
            UPDATE diagnostics SET status = ?, history_text = ?, updated_at = ?
            WHERE occurrence_id = ?
        """;
        synchronized (databaseManager.getLock()) {
            Connection conn = databaseManager.getConnection();
            try {
                Optional<DiagnosticRecord> existing = find(occurrenceId);
                if (existing.isEmpty()) {
                    return;
                }
                DiagnosticRecord updated = existing.get().withStatus(status, note);
                try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                    pstmt.setString(1, updated.status().name());
                    pstmt.setString(2, updated.historyText());
                    pstmt.setString(3, (updatedAt == null ? Instant.now() : updatedAt).toString());
                    pstmt.setString(4, occurrenceId);
                    pstmt.executeUpdate();
                }
            } catch (SQLException e) {
                throw new TrystInfrastructureException(
                        "Failed to update diagnostic status", e);
            }
        }
    }

    @Override
    public List<DiagnosticRecord> recent(int limit) {
        return query("""
                SELECT * FROM diagnostics ORDER BY created_at DESC LIMIT ?
                """, null, limit);
    }

    @Override
    public List<DiagnosticRecord> findByTaskId(String taskId, int limit) {
        return query("""
                SELECT * FROM diagnostics WHERE task_id = ? ORDER BY created_at DESC LIMIT ?
                """, taskId, limit);
    }

    private List<DiagnosticRecord> query(String sql, String taskId, int limit) {
        int effectiveLimit = limit <= 0 ? 50 : Math.min(limit, 500);
        synchronized (databaseManager.getLock()) {
            Connection conn = databaseManager.getConnection();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                int index = 1;
                if (taskId != null) {
                    pstmt.setString(index++, taskId);
                }
                pstmt.setInt(index, effectiveLimit);
                try (ResultSet rs = pstmt.executeQuery()) {
                    List<DiagnosticRecord> result = new ArrayList<>();
                    while (rs.next()) {
                        result.add(read(rs));
                    }
                    return result;
                }
            } catch (SQLException e) {
                throw new TrystInfrastructureException("Failed to query diagnostics", e);
            }
        }
    }

    private static DiagnosticRecord read(ResultSet rs) throws SQLException {
        return new DiagnosticRecord(
                rs.getString("occurrence_id"),
                rs.getString("diagnostic_id"),
                rs.getString("task_id"),
                rs.getString("operation"),
                enumOrDefault(DiagnosticCategory.class, rs.getString("category"),
                        DiagnosticCategory.UNKNOWN),
                enumOrDefault(DiagnosticSeverity.class, rs.getString("severity"),
                        DiagnosticSeverity.ERROR),
                rs.getString("title"),
                rs.getString("explanation"),
                rs.getString("root_cause"),
                enumOrDefault(RootCauseConfidence.class, rs.getString("confidence"),
                        RootCauseConfidence.UNKNOWN),
                enumOrDefault(DiagnosticStatus.class, rs.getString("status"),
                        DiagnosticStatus.DETECTED),
                rs.getString("evidence_text"),
                rs.getString("recommended_action"),
                rs.getString("history_text"),
                instant(rs.getString("created_at")),
                instant(rs.getString("updated_at")));
    }

    private static <E extends Enum<E>> E enumOrDefault(Class<E> type, String value, E fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static Instant instant(String value) {
        if (value == null || value.isBlank()) {
            return Instant.EPOCH;
        }
        try {
            return Instant.parse(value);
        } catch (Exception e) {
            return Instant.EPOCH;
        }
    }
}
