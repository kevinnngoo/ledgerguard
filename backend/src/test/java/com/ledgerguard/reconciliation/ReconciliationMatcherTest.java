package com.ledgerguard.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.reconciliation.ReconciliationModel.ExceptionType;
import com.ledgerguard.reconciliation.ReconciliationModel.ExternalRecord;
import com.ledgerguard.reconciliation.ReconciliationModel.Finding;
import com.ledgerguard.reconciliation.ReconciliationModel.InternalRecord;
import com.ledgerguard.reconciliation.ReconciliationModel.MatchResult;
import com.ledgerguard.reconciliation.ReconciliationModel.MatchStatus;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReconciliationMatcherTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    private static InternalRecord internal(String ref, String type, String amount) {
        return new InternalRecord(UUID.randomUUID(), ref, type, new BigDecimal(amount), "USD", DAY);
    }

    private static ExternalRecord external(int row, String id, String ref, String type, String amount, String currency) {
        return new ExternalRecord(row, id, ref, type, new BigDecimal(amount), currency, DAY);
    }

    @Test
    void exactReferenceMatchProducesNoFindings() {
        InternalRecord i = internal("TX-1", "DEPOSIT", "100.00");
        MatchResult r = ReconciliationMatcher.match(List.of(external(2, "E1", "TX-1", "DEPOSIT", "100.00", "USD")), List.of(i));

        assertThat(r.findings()).isEmpty();
        assertThat(r.matched()).isEqualTo(1);
        assertThat(r.outcomes().get(0).status()).isEqualTo(MatchStatus.MATCHED);
        assertThat(r.outcomes().get(0).matchedTransactionId()).isEqualTo(i.transactionId());
    }

    @Test
    void amountMismatchReportsSignedDifference() {
        InternalRecord i = internal("TX-1", "DEPOSIT", "500.00");
        MatchResult r = ReconciliationMatcher.match(List.of(external(2, "E1", "TX-1", "DEPOSIT", "499.50", "USD")), List.of(i));

        Finding f = r.findings().get(0);
        assertThat(f.type()).isEqualTo(ExceptionType.AMOUNT_MISMATCH);
        assertThat(f.expected()).isEqualTo("500.00");
        assertThat(f.observed()).isEqualTo("499.50");
        assertThat(f.difference()).isEqualByComparingTo("-0.50");
        assertThat(f.transactionId()).isEqualTo(i.transactionId());
        assertThat(r.outcomes().get(0).status()).isEqualTo(MatchStatus.DISCREPANCY);
        assertThat(r.matched()).isZero();
    }

    @Test
    void currencyAndTypeMismatchesAreReported() {
        InternalRecord a = internal("TX-1", "DEPOSIT", "10.00");
        InternalRecord b = internal("TX-2", "WITHDRAWAL", "10.00");
        MatchResult r = ReconciliationMatcher.match(List.of(
                external(2, "E1", "TX-1", "DEPOSIT", "10.00", "EUR"),
                external(3, "E2", "TX-2", "DEPOSIT", "10.00", "USD")), List.of(a, b));

        assertThat(r.findings()).extracting(Finding::type)
                .containsExactly(ExceptionType.CURRENCY_MISMATCH, ExceptionType.TYPE_MISMATCH);
    }

    @Test
    void unknownReferenceIsMissingInternalAndUnlistedInternalIsMissingExternal() {
        InternalRecord listed = internal("TX-1", "DEPOSIT", "10.00");
        InternalRecord unlisted = internal("TX-2", "WITHDRAWAL", "20.00");
        MatchResult r = ReconciliationMatcher.match(List.of(
                external(2, "E1", "TX-1", "DEPOSIT", "10.00", "USD"),
                external(3, "E2", "TX-404", "DEPOSIT", "42.00", "USD")), List.of(listed, unlisted));

        assertThat(r.findings()).extracting(Finding::type)
                .containsExactlyInAnyOrder(ExceptionType.MISSING_INTERNAL, ExceptionType.MISSING_EXTERNAL);
        Finding missingExternal = r.findings().stream().filter(f -> f.type() == ExceptionType.MISSING_EXTERNAL).findFirst().orElseThrow();
        assertThat(missingExternal.transactionId()).isEqualTo(unlisted.transactionId());
        assertThat(missingExternal.externalRow()).isNull();
    }

    @Test
    void duplicateReferenceOrExternalIdIsFlaggedOnce() {
        InternalRecord i = internal("TX-1", "WITHDRAWAL", "100.00");
        MatchResult r = ReconciliationMatcher.match(List.of(
                external(2, "E1", "TX-1", "WITHDRAWAL", "100.00", "USD"),
                external(3, "E2", "TX-1", "WITHDRAWAL", "100.00", "USD"),
                external(4, "E1", null, "WITHDRAWAL", "1.00", "USD")), List.of(i));

        assertThat(r.findings()).extracting(Finding::type)
                .containsExactly(ExceptionType.DUPLICATE_EXTERNAL, ExceptionType.DUPLICATE_EXTERNAL);
        assertThat(r.findings().get(0).observed()).isEqualTo("duplicate of line 2");
        assertThat(r.outcomes()).extracting(o -> o.status())
                .containsExactly(MatchStatus.MATCHED, MatchStatus.DUPLICATE, MatchStatus.DUPLICATE);
    }

    @Test
    void linesWithoutReferenceMatchOneToOneOnAttributes() {
        InternalRecord first = internal("TX-1", "DEPOSIT", "50.00");
        InternalRecord second = internal("TX-2", "DEPOSIT", "50.00");
        MatchResult r = ReconciliationMatcher.match(List.of(
                external(2, "E1", null, "DEPOSIT", "50.00", "USD"),
                external(3, "E2", null, "DEPOSIT", "50.00", "USD"),
                external(4, "E3", null, "DEPOSIT", "50.00", "USD")), List.of(second, first));

        assertThat(r.outcomes().get(0).matchedTransactionId()).isEqualTo(first.transactionId());
        assertThat(r.outcomes().get(1).matchedTransactionId()).isEqualTo(second.transactionId());
        assertThat(r.outcomes().get(2).status()).isEqualTo(MatchStatus.UNMATCHED);
        assertThat(r.findings()).extracting(Finding::type).containsExactly(ExceptionType.MISSING_INTERNAL);
        assertThat(r.matched()).isEqualTo(2);
    }

    @Test
    void referenceMatchWinsOverAttributeMatch() {
        InternalRecord i = internal("TX-1", "DEPOSIT", "50.00");
        MatchResult r = ReconciliationMatcher.match(List.of(
                external(2, "E1", null, "DEPOSIT", "50.00", "USD"),
                external(3, "E2", "TX-1", "DEPOSIT", "50.00", "USD")), List.of(i));

        // The referenced line claims TX-1 first; the unreferenced line has nothing left to match.
        assertThat(r.outcomes().get(1).status()).isEqualTo(MatchStatus.MATCHED);
        assertThat(r.outcomes().get(0).status()).isEqualTo(MatchStatus.UNMATCHED);
    }

    @Test
    void sameInputAlwaysGivesSameOutput() {
        List<InternalRecord> internals = List.of(internal("TX-1", "DEPOSIT", "1.00"), internal("TX-2", "DEPOSIT", "1.00"));
        List<ExternalRecord> externals = List.of(external(2, "E1", null, "DEPOSIT", "1.00", "USD"));
        assertThat(ReconciliationMatcher.match(externals, internals))
                .isEqualTo(ReconciliationMatcher.match(externals, internals));
    }
}
