package eu.kalafatic.tryst.domain.repository;

import eu.kalafatic.tryst.domain.diagnostics.DiagnosticRecord;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence contract for diagnostic occurrences (table {@code diagnostics}).
 * Diagnostics are append-only in spirit: a record is updated only for its lifecycle
 * status and resolution history.
 */
public interface DiagnosticRepository {

    void save(DiagnosticRecord record);

    Optional<DiagnosticRecord> find(String occurrenceId);

    void updateStatus(String occurrenceId, DiagnosticStatus status, String note, Instant updatedAt);

    List<DiagnosticRecord> recent(int limit);

    List<DiagnosticRecord> findByTaskId(String taskId, int limit);
}
