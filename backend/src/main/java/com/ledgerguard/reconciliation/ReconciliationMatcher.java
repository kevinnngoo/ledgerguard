package com.ledgerguard.reconciliation;

import com.ledgerguard.common.Money;
import com.ledgerguard.reconciliation.ReconciliationModel.ExceptionType;
import com.ledgerguard.reconciliation.ReconciliationModel.ExternalRecord;
import com.ledgerguard.reconciliation.ReconciliationModel.Finding;
import com.ledgerguard.reconciliation.ReconciliationModel.InternalRecord;
import com.ledgerguard.reconciliation.ReconciliationModel.MatchResult;
import com.ledgerguard.reconciliation.ReconciliationModel.MatchStatus;
import com.ledgerguard.reconciliation.ReconciliationModel.RecordOutcome;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic matching. Same inputs always give the same output; no AI or fuzzy scoring.
 *
 * <ol>
 *   <li><b>Duplicates.</b> A line whose external_id, or whose reference, was already seen earlier in the
 *       file is DUPLICATE_EXTERNAL and takes no further part in matching.</li>
 *   <li><b>Reference match.</b> A line with a transaction_reference is matched to the internal transaction
 *       with that reference. Type, then currency, then amount are compared; the first disagreement is a
 *       TYPE_MISMATCH, CURRENCY_MISMATCH or AMOUNT_MISMATCH finding (difference = external - internal).
 *       An unknown reference is MISSING_INTERNAL.</li>
 *   <li><b>Attribute match.</b> A line without a reference is matched one-to-one to the first still
 *       unmatched internal record (ordered by reference) with the same type, amount, currency and
 *       posting date. If there is none it is MISSING_INTERNAL.</li>
 *   <li><b>Leftovers.</b> Every internal record in scope that nothing matched is MISSING_EXTERNAL.</li>
 * </ol>
 */
public final class ReconciliationMatcher {

    private ReconciliationMatcher() {}

    public static MatchResult match(List<ExternalRecord> externals, List<InternalRecord> internals) {
        Map<String, InternalRecord> byReference = new HashMap<>();
        internals.forEach(i -> byReference.put(i.reference(), i));
        List<InternalRecord> byReferenceOrder = internals.stream()
                .sorted(Comparator.comparing(InternalRecord::reference))
                .toList();

        Set<UUID> used = new HashSet<>();
        Map<String, Integer> seenExternalIds = new HashMap<>();
        Map<String, Integer> seenReferences = new HashMap<>();
        Map<Integer, RecordOutcome> outcomes = new HashMap<>();
        List<Finding> findings = new ArrayList<>();
        List<ExternalRecord> withoutReference = new ArrayList<>();

        for (ExternalRecord e : externals) {
            Integer firstWithId = seenExternalIds.putIfAbsent(e.externalId(), e.rowNumber());
            Integer firstWithRef = e.reference() == null ? null : seenReferences.putIfAbsent(e.reference(), e.rowNumber());
            if (firstWithId != null || firstWithRef != null) {
                int original = firstWithId != null ? firstWithId : firstWithRef;
                findings.add(new Finding(ExceptionType.DUPLICATE_EXTERNAL, e.rowNumber(), null,
                        "one statement line", "duplicate of line " + original, null));
                outcomes.put(e.rowNumber(), new RecordOutcome(e.rowNumber(), MatchStatus.DUPLICATE, null));
                continue;
            }
            if (e.reference() == null) {
                withoutReference.add(e);
                continue;
            }
            InternalRecord internal = byReference.get(e.reference());
            if (internal == null || used.contains(internal.transactionId())) {
                findings.add(new Finding(ExceptionType.MISSING_INTERNAL, e.rowNumber(), null,
                        "internal transaction " + e.reference(), "not found in scope", e.amount()));
                outcomes.put(e.rowNumber(), new RecordOutcome(e.rowNumber(), MatchStatus.UNMATCHED, null));
                continue;
            }
            used.add(internal.transactionId());
            Finding discrepancy = compare(e, internal);
            if (discrepancy != null) {
                findings.add(discrepancy);
            }
            outcomes.put(e.rowNumber(), new RecordOutcome(e.rowNumber(),
                    discrepancy == null ? MatchStatus.MATCHED : MatchStatus.DISCREPANCY, internal.transactionId()));
        }

        for (ExternalRecord e : withoutReference) {
            InternalRecord candidate = byReferenceOrder.stream()
                    .filter(i -> !used.contains(i.transactionId()))
                    .filter(i -> i.type().equals(e.type())
                            && i.currency().equals(e.currency())
                            && i.amount().compareTo(e.amount()) == 0
                            && i.postedDate().equals(e.valueDate()))
                    .findFirst()
                    .orElse(null);
            if (candidate == null) {
                findings.add(new Finding(ExceptionType.MISSING_INTERNAL, e.rowNumber(), null,
                        "internal " + e.type().toLowerCase() + " of " + Money.format(e.amount()) + " " + e.currency()
                                + " on " + e.valueDate(), "not found in scope", e.amount()));
                outcomes.put(e.rowNumber(), new RecordOutcome(e.rowNumber(), MatchStatus.UNMATCHED, null));
            } else {
                used.add(candidate.transactionId());
                outcomes.put(e.rowNumber(), new RecordOutcome(e.rowNumber(), MatchStatus.MATCHED_BY_ATTRIBUTES,
                        candidate.transactionId()));
            }
        }

        for (InternalRecord i : byReferenceOrder) {
            if (!used.contains(i.transactionId())) {
                findings.add(new Finding(ExceptionType.MISSING_EXTERNAL, null, i.transactionId(),
                        "statement line for " + i.reference(), "absent from external file", i.amount().negate()));
            }
        }

        List<RecordOutcome> ordered = externals.stream().map(e -> outcomes.get(e.rowNumber())).toList();
        int matched = (int) ordered.stream()
                .filter(o -> o.status() == MatchStatus.MATCHED || o.status() == MatchStatus.MATCHED_BY_ATTRIBUTES)
                .count();
        return new MatchResult(ordered, findings, matched);
    }

    private static Finding compare(ExternalRecord e, InternalRecord i) {
        if (!e.type().equals(i.type())) {
            return new Finding(ExceptionType.TYPE_MISMATCH, e.rowNumber(), i.transactionId(), i.type(), e.type(), null);
        }
        if (!e.currency().equals(i.currency())) {
            return new Finding(ExceptionType.CURRENCY_MISMATCH, e.rowNumber(), i.transactionId(),
                    i.currency(), e.currency(), null);
        }
        if (e.amount().compareTo(i.amount()) != 0) {
            return new Finding(ExceptionType.AMOUNT_MISMATCH, e.rowNumber(), i.transactionId(),
                    Money.format(i.amount()), Money.format(e.amount()), e.amount().subtract(i.amount()));
        }
        return null;
    }
}
