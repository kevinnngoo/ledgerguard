package com.ledgerguard.reconciliation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Value types shared by the reconciliation parser, matcher and service. */
public final class ReconciliationModel {

    private ReconciliationModel() {}

    /** One line of a simulated external statement (bank or custodian), as uploaded. */
    public record ExternalRecord(int rowNumber, String externalId, String reference, String type,
                                 BigDecimal amount, String currency, LocalDate valueDate) {}

    /** A posted deposit or withdrawal from the internal ledger, as of the run's snapshot. */
    public record InternalRecord(UUID transactionId, String reference, String type, BigDecimal amount,
                                 String currency, LocalDate postedDate) {}

    public enum MatchStatus {
        /** Matched by reference, all fields agree. */
        MATCHED,
        /** No reference on the external line; matched one-to-one on type, amount, currency and date. */
        MATCHED_BY_ATTRIBUTES,
        /** Matched by reference, but a field disagrees (see the exception). */
        DISCREPANCY,
        /** A second line for a reference or external id already seen in the file. */
        DUPLICATE,
        /** No internal counterpart. */
        UNMATCHED
    }

    public enum ExceptionType {
        /** External line with no internal transaction: money we may not know about. */
        MISSING_INTERNAL(Severity.HIGH),
        /** Internal transaction absent from the external statement: money that may never have moved. */
        MISSING_EXTERNAL(Severity.HIGH),
        AMOUNT_MISMATCH(Severity.HIGH),
        CURRENCY_MISMATCH(Severity.HIGH),
        TYPE_MISMATCH(Severity.MEDIUM),
        DUPLICATE_EXTERNAL(Severity.MEDIUM);

        private final Severity severity;

        ExceptionType(Severity severity) {
            this.severity = severity;
        }

        public Severity severity() {
            return severity;
        }
    }

    public enum Severity {
        LOW,
        MEDIUM,
        HIGH
    }

    /**
     * Exception workflow: OPEN -> INVESTIGATING -> RESOLVED | DISMISSED (and OPEN -> RESOLVED | DISMISSED).
     * Closed states are terminal (also enforced by a database trigger) and require a written note.
     */
    public enum ExceptionStatus {
        OPEN,
        INVESTIGATING,
        RESOLVED,
        DISMISSED;

        public boolean canTransitionTo(ExceptionStatus target) {
            return switch (this) {
                case OPEN -> Set.of(INVESTIGATING, RESOLVED, DISMISSED).contains(target);
                case INVESTIGATING -> Set.of(RESOLVED, DISMISSED).contains(target);
                case RESOLVED, DISMISSED -> false;
            };
        }

        public boolean isClosed() {
            return this == RESOLVED || this == DISMISSED;
        }
    }

    /** A discrepancy found by the matcher. {@code externalRow} refers to ExternalRecord.rowNumber. */
    public record Finding(ExceptionType type, Integer externalRow, UUID transactionId,
                          String expected, String observed, BigDecimal difference) {}

    public record RecordOutcome(int rowNumber, MatchStatus status, UUID matchedTransactionId) {}

    public record MatchResult(List<RecordOutcome> outcomes, List<Finding> findings, int matched) {}
}
