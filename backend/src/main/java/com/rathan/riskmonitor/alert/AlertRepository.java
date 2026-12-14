package com.rathan.riskmonitor.alert;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface AlertRepository extends JpaRepository<Alert, Long> {

    @Query("SELECT a FROM Alert a WHERE " +
           "(:status IS NULL OR a.status = :status) AND " +
           "(:severity IS NULL OR a.severity = :severity)")
    Page<Alert> findAllFiltered(
            @Param("status") AlertStatus status,
            @Param("severity") AlertSeverity severity,
            Pageable pageable
    );

    @Query("SELECT a FROM Alert a WHERE " +
           "(:status IS NULL OR a.status = :status) AND " +
           "(:severity IS NULL OR a.severity = :severity) AND " +
           "(a.assignedTo.id = :userId OR (a.status = com.rathan.riskmonitor.alert.AlertStatus.OPEN AND a.assignedTo IS NULL))")
    Page<Alert> findForAnalyst(
            @Param("status") AlertStatus status,
            @Param("severity") AlertSeverity severity,
            @Param("userId") Long userId,
            Pageable pageable
    );

    /**
     * Keyset page of the alert feed, newest first. The row-value comparison lets PostgreSQL
     * seek directly into idx_alerts_feed / idx_alerts_status_feed instead of scanning and
     * discarding OFFSET rows, so page N costs the same as page 1.
     */
    @Query(nativeQuery = true, value =
            "SELECT * FROM alerts a " +
            "WHERE (CAST(:status AS VARCHAR) IS NULL OR a.status = CAST(:status AS VARCHAR)) " +
            "AND (CAST(:severity AS VARCHAR) IS NULL OR a.severity = CAST(:severity AS VARCHAR)) " +
            "AND (a.created_at, a.id) < (:cursorTime, :cursorId) " +
            "ORDER BY a.created_at DESC, a.id DESC " +
            "LIMIT :limit")
    List<Alert> findFeedPage(
            @Param("status") String status,
            @Param("severity") String severity,
            @Param("cursorTime") Instant cursorTime,
            @Param("cursorId") long cursorId,
            @Param("limit") int limit
    );

    /** Same as {@link #findFeedPage} restricted to what an analyst may see. */
    @Query(nativeQuery = true, value =
            "SELECT * FROM alerts a " +
            "WHERE (CAST(:status AS VARCHAR) IS NULL OR a.status = CAST(:status AS VARCHAR)) " +
            "AND (CAST(:severity AS VARCHAR) IS NULL OR a.severity = CAST(:severity AS VARCHAR)) " +
            "AND (a.assigned_to = :userId OR (a.status = 'OPEN' AND a.assigned_to IS NULL)) " +
            "AND (a.created_at, a.id) < (:cursorTime, :cursorId) " +
            "ORDER BY a.created_at DESC, a.id DESC " +
            "LIMIT :limit")
    List<Alert> findFeedPageForAnalyst(
            @Param("status") String status,
            @Param("severity") String severity,
            @Param("userId") Long userId,
            @Param("cursorTime") Instant cursorTime,
            @Param("cursorId") long cursorId,
            @Param("limit") int limit
    );

    Optional<Alert> findByTransaction_IdAndRuleName(Long txnId, String ruleName);
}
