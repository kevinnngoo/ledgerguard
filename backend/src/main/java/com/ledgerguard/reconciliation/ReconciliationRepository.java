package com.ledgerguard.reconciliation;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.ledgerguard.common.CorrelationIdFilter;
import com.ledgerguard.common.PageResponse;
import com.ledgerguard.reconciliation.ReconciliationModel.ExceptionStatus;
import com.ledgerguard.reconciliation.ReconciliationModel.ExternalRecord;
import com.ledgerguard.reconciliation.ReconciliationModel.Finding;
import com.ledgerguard.reconciliation.ReconciliationModel.InternalRecord;
import com.ledgerguard.reconciliation.ReconciliationModel.RecordOutcome;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ReconciliationRepository {

    private final JdbcClient jdbc;

    public ReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------------------------------------------------------------------------------------------
    // Views
    // ---------------------------------------------------------------------------------------------

    public record RunView(UUID id, String sourceName, UUID accountId, LocalDate periodFrom, LocalDate periodTo,
                          Instant cutoffAt, int externalRecords, int internalRecords, int matched, int exceptions,
                          long openExceptions, String initiatedBy, Instant createdAt) {}

    public record ExternalRecordView(long id, int rowNumber, String externalId, String transactionReference,
                                     String type, @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal amount,
                                     String currency, LocalDate valueDate, String matchStatus,
                                     UUID matchedTransactionId, String internalReference,
                                     @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal internalAmount,
                                     String internalCurrency, LocalDate internalPostedDate) {}

    public record ExceptionView(UUID id, UUID runId, String type, String severity, Long externalRecordId,
                                Integer externalRowNumber, UUID transactionId, String transactionReference,
                                String expectedValue, String observedValue,
                                @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal difference,
                                ExceptionStatus status, String assignedTo, String resolutionNote,
                                Instant createdAt, Instant updatedAt, Instant resolvedAt) {}

    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static final RowMapper<RunView> RUN_MAPPER = (rs, n) -> new RunView(
            rs.getObject("id", UUID.class), rs.getString("source_name"), rs.getObject("account_id", UUID.class),
            rs.getObject("period_from", LocalDate.class), rs.getObject("period_to", LocalDate.class),
            instant(rs, "cutoff_at"), rs.getInt("external_records"), rs.getInt("internal_records"),
            rs.getInt("matched"), rs.getInt("exceptions"), rs.getLong("open_exceptions"),
            rs.getString("initiated_by"), instant(rs, "created_at"));

    private static final String RUN_SELECT = """
            SELECT r.*, (SELECT count(*) FROM reconciliation_exceptions x
                          WHERE x.run_id = r.id AND x.status IN ('OPEN', 'INVESTIGATING')) AS open_exceptions
              FROM reconciliation_runs r
            """;

    private static final RowMapper<ExceptionView> EXCEPTION_MAPPER = (rs, n) -> new ExceptionView(
            rs.getObject("id", UUID.class), rs.getObject("run_id", UUID.class), rs.getString("type"),
            rs.getString("severity"), (Long) rs.getObject("external_record_id"),
            (Integer) rs.getObject("row_number"), rs.getObject("transaction_id", UUID.class),
            rs.getString("reference"), rs.getString("expected_value"), rs.getString("observed_value"),
            rs.getBigDecimal("difference"), ExceptionStatus.valueOf(rs.getString("status")),
            rs.getString("assigned_to"), rs.getString("resolution_note"), instant(rs, "created_at"),
            instant(rs, "updated_at"), instant(rs, "resolved_at"));

    private static final String EXCEPTION_SELECT = """
            SELECT x.*, e.row_number, t.reference
              FROM reconciliation_exceptions x
              LEFT JOIN external_transaction_records e ON e.id = x.external_record_id
              LEFT JOIN transactions t ON t.id = x.transaction_id
            """;

    // ---------------------------------------------------------------------------------------------
    // Internal records in scope
    // ---------------------------------------------------------------------------------------------

    /**
     * Posted deposits and withdrawals (including ones later reversed: they did happen externally),
     * posted on or before the cutoff, with a UTC posting date inside the period, optionally for one account.
     */
    public List<InternalRecord> internalRecords(LocalDate from, LocalDate to, Instant cutoff, UUID accountId) {
        String accountFilter = accountId == null ? "" : " AND (source_account_id = :account OR destination_account_id = :account)";
        var query = jdbc.sql("""
                        SELECT id, reference, type, amount, currency, (posted_at AT TIME ZONE 'UTC')::date AS posted_date
                          FROM transactions
                         WHERE type IN ('DEPOSIT', 'WITHDRAWAL')
                           AND status IN ('POSTED', 'REVERSED')
                           AND posted_at <= :cutoff
                           AND posted_at >= :fromTs AND posted_at < :toTs
                        """ + accountFilter + " ORDER BY reference")
                .param("cutoff", cutoff.atOffset(ZoneOffset.UTC))
                .param("fromTs", from.atStartOfDay().atOffset(ZoneOffset.UTC))
                .param("toTs", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
        if (accountId != null) {
            query = query.param("account", accountId);
        }
        return query.query((rs, n) -> new InternalRecord(rs.getObject("id", UUID.class), rs.getString("reference"),
                        rs.getString("type"), rs.getBigDecimal("amount"), rs.getString("currency"),
                        rs.getObject("posted_date", LocalDate.class)))
                .list();
    }

    public Instant databaseNow() {
        return jdbc.sql("SELECT now()").query(OffsetDateTime.class).single().toInstant();
    }

    // ---------------------------------------------------------------------------------------------
    // Writes (all inside the run's transaction)
    // ---------------------------------------------------------------------------------------------

    public void insertRun(UUID id, String sourceName, UUID accountId, LocalDate from, LocalDate to, Instant cutoff,
                          int externalCount, int internalCount, int matched, int exceptions, String actor) {
        jdbc.sql("""
                        INSERT INTO reconciliation_runs (id, source_name, account_id, period_from, period_to, cutoff_at,
                               external_records, internal_records, matched, exceptions, initiated_by, correlation_id)
                        VALUES (:id, :source, :account, :from, :to, :cutoff, :ext, :int, :matched, :exceptions, :actor, :corr)
                        """)
                .param("id", id).param("source", sourceName).param("account", accountId)
                .param("from", from).param("to", to).param("cutoff", cutoff.atOffset(ZoneOffset.UTC))
                .param("ext", externalCount).param("int", internalCount).param("matched", matched)
                .param("exceptions", exceptions).param("actor", actor).param("corr", CorrelationIdFilter.current())
                .update();
    }

    /** Inserts the external lines and returns their database ids keyed by file row number. */
    public Map<Integer, Long> insertExternalRecords(UUID runId, List<ExternalRecord> records, List<RecordOutcome> outcomes) {
        Map<Integer, Long> ids = new HashMap<>();
        for (int i = 0; i < records.size(); i++) {
            ExternalRecord r = records.get(i);
            RecordOutcome o = outcomes.get(i);
            long id = jdbc.sql("""
                            INSERT INTO external_transaction_records (run_id, row_number, external_id, transaction_reference,
                                   type, amount, currency, value_date, match_status, matched_transaction_id)
                            VALUES (:run, :row, :ext, :ref, :type, :amount, :currency, :date, :status, :tx)
                            RETURNING id
                            """)
                    .param("run", runId).param("row", r.rowNumber()).param("ext", r.externalId())
                    .param("ref", r.reference()).param("type", r.type()).param("amount", r.amount())
                    .param("currency", r.currency()).param("date", r.valueDate()).param("status", o.status().name())
                    .param("tx", o.matchedTransactionId())
                    .query(Long.class).single();
            ids.put(r.rowNumber(), id);
        }
        return ids;
    }

    public void insertException(UUID runId, Finding f, Long externalRecordId) {
        jdbc.sql("""
                        INSERT INTO reconciliation_exceptions (id, run_id, type, severity, external_record_id, transaction_id,
                               expected_value, observed_value, difference)
                        VALUES (:id, :run, :type, :severity, :ext, :tx, :expected, :observed, :difference)
                        """)
                .param("id", UUID.randomUUID()).param("run", runId).param("type", f.type().name())
                .param("severity", f.type().severity().name()).param("ext", externalRecordId)
                .param("tx", f.transactionId()).param("expected", f.expected()).param("observed", f.observed())
                .param("difference", f.difference())
                .update();
    }

    public Optional<ExceptionView> findExceptionForUpdate(UUID id) {
        // Lock the exception row so two operators updating it at once are serialized.
        jdbc.sql("SELECT id FROM reconciliation_exceptions WHERE id = :id FOR UPDATE").param("id", id).query(UUID.class).optional();
        return findException(id);
    }

    public Optional<ExceptionView> findException(UUID id) {
        return jdbc.sql(EXCEPTION_SELECT + " WHERE x.id = :id").param("id", id).query(EXCEPTION_MAPPER).optional();
    }

    public void updateException(UUID id, ExceptionStatus status, String assignedTo, String note) {
        jdbc.sql("""
                        UPDATE reconciliation_exceptions
                           SET status = :status,
                               assigned_to = COALESCE(:assigned, assigned_to),
                               resolution_note = COALESCE(:note, resolution_note),
                               resolved_at = CASE WHEN :status IN ('RESOLVED', 'DISMISSED') THEN now() ELSE resolved_at END,
                               updated_at = now()
                         WHERE id = :id
                        """)
                .param("status", status.name()).param("assigned", assignedTo).param("note", note).param("id", id)
                .update();
    }

    // ---------------------------------------------------------------------------------------------
    // Queries
    // ---------------------------------------------------------------------------------------------

    public Optional<RunView> findRun(UUID id) {
        return jdbc.sql(RUN_SELECT + " WHERE r.id = :id").param("id", id).query(RUN_MAPPER).optional();
    }

    public PageResponse<RunView> runs(int page, int size) {
        long total = jdbc.sql("SELECT count(*) FROM reconciliation_runs").query(Long.class).single();
        List<RunView> items = jdbc.sql(RUN_SELECT + " ORDER BY r.created_at DESC LIMIT :limit OFFSET :offset")
                .param("limit", size).param("offset", (long) page * size)
                .query(RUN_MAPPER).list();
        return PageResponse.of(items, page, size, total);
    }

    public List<ExternalRecordView> externalRecords(UUID runId) {
        return jdbc.sql("""
                        SELECT e.*, t.reference AS internal_reference, t.amount AS internal_amount,
                               t.currency AS internal_currency, (t.posted_at AT TIME ZONE 'UTC')::date AS internal_posted_date
                          FROM external_transaction_records e
                          LEFT JOIN transactions t ON t.id = e.matched_transaction_id
                         WHERE e.run_id = :run
                         ORDER BY e.row_number
                        """)
                .param("run", runId)
                .query((rs, n) -> new ExternalRecordView(rs.getLong("id"), rs.getInt("row_number"),
                        rs.getString("external_id"), rs.getString("transaction_reference"), rs.getString("type"),
                        rs.getBigDecimal("amount"), rs.getString("currency"), rs.getObject("value_date", LocalDate.class),
                        rs.getString("match_status"), rs.getObject("matched_transaction_id", UUID.class),
                        rs.getString("internal_reference"), rs.getBigDecimal("internal_amount"),
                        rs.getString("internal_currency"), rs.getObject("internal_posted_date", LocalDate.class)))
                .list();
    }

    public record ExceptionFilter(UUID runId, ExceptionStatus status, String type) {}

    public PageResponse<ExceptionView> exceptions(ExceptionFilter f, int page, int size) {
        List<String> conditions = new ArrayList<>();
        if (f.runId() != null) {
            conditions.add("x.run_id = :run");
        }
        if (f.status() != null) {
            conditions.add("x.status = :status");
        }
        if (f.type() != null && !f.type().isBlank()) {
            conditions.add("x.type = :type");
        }
        String where = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
        var count = jdbc.sql("SELECT count(*) FROM reconciliation_exceptions x" + where);
        var select = jdbc.sql(EXCEPTION_SELECT + where
                + " ORDER BY CASE x.severity WHEN 'HIGH' THEN 0 WHEN 'MEDIUM' THEN 1 ELSE 2 END, x.created_at DESC, x.id"
                + " LIMIT :limit OFFSET :offset");
        if (f.runId() != null) {
            count = count.param("run", f.runId());
            select = select.param("run", f.runId());
        }
        if (f.status() != null) {
            count = count.param("status", f.status().name());
            select = select.param("status", f.status().name());
        }
        if (f.type() != null && !f.type().isBlank()) {
            count = count.param("type", f.type());
            select = select.param("type", f.type());
        }
        long total = count.query(Long.class).single();
        List<ExceptionView> items = select.param("limit", size).param("offset", (long) page * size)
                .query(EXCEPTION_MAPPER).list();
        return PageResponse.of(items, page, size, total);
    }
}
