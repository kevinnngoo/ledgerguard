package com.ledgerguard.transaction;

import com.ledgerguard.common.CorrelationIdFilter;
import com.ledgerguard.common.PageResponse;
import java.math.BigDecimal;
import java.time.Instant;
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
public class TransactionRepository {

    static final RowMapper<TransactionRecord> MAPPER = (rs, n) -> {
        OffsetDateTime posted = rs.getObject("posted_at", OffsetDateTime.class);
        OffsetDateTime decided = rs.getObject("decided_at", OffsetDateTime.class);
        return new TransactionRecord(
                rs.getObject("id", UUID.class),
                rs.getString("reference"),
                TransactionType.valueOf(rs.getString("type")),
                TransactionStatus.valueOf(rs.getString("status")),
                rs.getBigDecimal("amount"),
                rs.getString("currency"),
                rs.getObject("source_account_id", UUID.class),
                rs.getObject("destination_account_id", UUID.class),
                rs.getString("description"),
                rs.getString("rejection_code"),
                rs.getString("rejection_reason"),
                rs.getObject("reverses_transaction_id", UUID.class),
                rs.getString("initiated_by"),
                rs.getString("correlation_id"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                posted == null ? null : posted.toInstant(),
                rs.getString("decided_by"),
                decided == null ? null : decided.toInstant(),
                rs.getString("decision_note"));
    };

    private final JdbcClient jdbc;

    public TransactionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record NewTransaction(TransactionType type, TransactionStatus status, BigDecimal amount, String currency,
                                 UUID sourceAccountId, UUID destinationAccountId, String description,
                                 String rejectionCode, String rejectionReason, UUID reversesTransactionId,
                                 String initiatedBy) {}

    public TransactionRecord insert(NewTransaction t) {
        UUID id = UUID.randomUUID();
        long sequence = jdbc.sql("SELECT nextval('transaction_reference_seq')").query(Long.class).single();
        jdbc.sql("""
                        INSERT INTO transactions (id, reference, type, status, amount, currency, source_account_id,
                                                  destination_account_id, description, rejection_code, rejection_reason,
                                                  reverses_transaction_id, initiated_by, correlation_id, posted_at)
                        VALUES (:id, :reference, :type, :status, :amount, :currency, :source, :destination, :description,
                                :rejectionCode, :rejectionReason, :reverses, :initiatedBy, :correlation,
                                CASE WHEN :status IN ('POSTED', 'REVERSED') THEN now() END)
                        """)
                .param("id", id)
                .param("reference", "TX-" + sequence)
                .param("type", t.type().name())
                .param("status", t.status().name())
                .param("amount", t.amount())
                .param("currency", t.currency())
                .param("source", t.sourceAccountId())
                .param("destination", t.destinationAccountId())
                .param("description", t.description())
                .param("rejectionCode", t.rejectionCode())
                .param("rejectionReason", t.rejectionReason())
                .param("reverses", t.reversesTransactionId())
                .param("initiatedBy", t.initiatedBy())
                .param("correlation", CorrelationIdFilter.current())
                .update();
        return findById(id).orElseThrow();
    }

    public Optional<TransactionRecord> findById(UUID id) {
        return jdbc.sql("SELECT * FROM transactions WHERE id = :id").param("id", id).query(MAPPER).optional();
    }

    /** Locks the transaction row so two concurrent reversals of it are serialized. */
    public Optional<TransactionRecord> findByIdForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM transactions WHERE id = :id FOR UPDATE").param("id", id).query(MAPPER).optional();
    }

    public Optional<TransactionRecord> findReversalOf(UUID originalId) {
        return jdbc.sql("SELECT * FROM transactions WHERE reverses_transaction_id = :id")
                .param("id", originalId).query(MAPPER).optional();
    }

    public void markReversed(UUID id) {
        jdbc.sql("UPDATE transactions SET status = 'REVERSED' WHERE id = :id AND status = 'POSTED'")
                .param("id", id)
                .update();
    }

    /**
     * Approves a PENDING_APPROVAL transaction: it becomes POSTED now. The caller posts the journal
     * entries in the same database transaction. Returns false if it was no longer pending.
     */
    public boolean markApproved(UUID id, String approver, String note) {
        return jdbc.sql("""
                        UPDATE transactions
                           SET status = 'POSTED', posted_at = now(),
                               decided_by = :approver, decided_at = now(), decision_note = :note
                         WHERE id = :id AND status = 'PENDING_APPROVAL'
                        """)
                .param("id", id).param("approver", approver).param("note", note)
                .update() == 1;
    }

    /** Rejects a PENDING_APPROVAL transaction. Returns false if it was no longer pending. */
    public boolean markDecidedRejected(UUID id, String decider, String code, String reason, String note) {
        return jdbc.sql("""
                        UPDATE transactions
                           SET status = 'REJECTED', rejection_code = :code, rejection_reason = :reason,
                               decided_by = :decider, decided_at = now(), decision_note = :note
                         WHERE id = :id AND status = 'PENDING_APPROVAL'
                        """)
                .param("id", id).param("decider", decider).param("code", code).param("reason", reason)
                .param("note", note)
                .update() == 1;
    }

    /** Posted outgoing value from an account over the last 24 hours (withdrawals and outgoing transfers). */
    public BigDecimal outgoingInLast24Hours(UUID accountId) {
        return jdbc.sql("""
                        SELECT COALESCE(SUM(amount), 0)
                          FROM transactions
                         WHERE source_account_id = :id
                           AND type IN ('WITHDRAWAL', 'TRANSFER')
                           AND status = 'POSTED'
                           AND posted_at >= now() - interval '24 hours'
                        """)
                .param("id", accountId)
                .query(BigDecimal.class)
                .single();
    }

    public record Filter(TransactionStatus status, TransactionType type, UUID accountId, Instant from, Instant to,
                         String reference) {}

    public PageResponse<TransactionRecord> page(Filter f, int page, int size) {
        List<String> conditions = new ArrayList<>();
        Map<String, Object> params = new HashMap<>();
        if (f.status() != null) {
            conditions.add("status = :status");
            params.put("status", f.status().name());
        }
        if (f.type() != null) {
            conditions.add("type = :type");
            params.put("type", f.type().name());
        }
        if (f.from() != null) {
            conditions.add("created_at >= :from");
            params.put("from", f.from().atOffset(ZoneOffset.UTC));
        }
        if (f.to() != null) {
            conditions.add("created_at < :to");
            params.put("to", f.to().atOffset(ZoneOffset.UTC));
        }
        if (f.reference() != null && !f.reference().isBlank()) {
            conditions.add("reference = :reference");
            params.put("reference", f.reference().trim());
        }
        String order = " ORDER BY created_at DESC, reference DESC";
        String countSql;
        String selectSql;
        if (f.accountId() == null) {
            String where = where(conditions);
            countSql = "SELECT count(*) FROM transactions" + where;
            selectSql = "SELECT * FROM transactions" + where + order + " LIMIT :limit OFFSET :offset";
        } else {
            // "source = X OR destination = X" made PostgreSQL walk the whole created_at index looking for
            // matches (1.2 s on 1M rows for an account with no history). Two branches, each served by its
            // own (account, created_at) index, avoid that. They never overlap: ck_tx_distinct_accounts
            // forbids source = destination, so UNION ALL returns no duplicates.
            params.put("account", f.accountId());
            String asSource = where(with(conditions, "source_account_id = :account"));
            String asDestination = where(with(conditions, "destination_account_id = :account"));
            countSql = "SELECT (SELECT count(*) FROM transactions" + asSource + ")"
                    + " + (SELECT count(*) FROM transactions" + asDestination + ")";
            selectSql = "SELECT * FROM ("
                    + "(SELECT * FROM transactions" + asSource + order + " LIMIT :branchLimit)"
                    + " UNION ALL "
                    + "(SELECT * FROM transactions" + asDestination + order + " LIMIT :branchLimit)"
                    + ") t" + order + " LIMIT :limit OFFSET :offset";
        }
        long total = jdbc.sql(countSql).params(params).query(Long.class).single();
        Map<String, Object> pageParams = new HashMap<>(params);
        pageParams.put("limit", size);
        pageParams.put("offset", (long) page * size);
        pageParams.put("branchLimit", (long) page * size + size);
        List<TransactionRecord> items = jdbc.sql(selectSql).params(pageParams).query(MAPPER).list();
        return PageResponse.of(items, page, size, total);
    }

    private static String where(List<String> conditions) {
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }

    private static List<String> with(List<String> conditions, String extra) {
        List<String> all = new ArrayList<>(conditions);
        all.add(extra);
        return all;
    }
}
