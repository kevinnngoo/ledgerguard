package com.ledgerguard.reconciliation;

import com.ledgerguard.account.AccountRepository;
import com.ledgerguard.audit.AuditService;
import com.ledgerguard.common.ApiException;
import com.ledgerguard.common.Maps;
import com.ledgerguard.common.PageResponse;
import com.ledgerguard.common.TransactionRunner;
import com.ledgerguard.outbox.OutboxRepository;
import com.ledgerguard.reconciliation.ReconciliationModel.ExceptionStatus;
import com.ledgerguard.reconciliation.ReconciliationModel.ExternalRecord;
import com.ledgerguard.reconciliation.ReconciliationModel.Finding;
import com.ledgerguard.reconciliation.ReconciliationModel.InternalRecord;
import com.ledgerguard.reconciliation.ReconciliationModel.MatchResult;
import com.ledgerguard.reconciliation.ReconciliationRepository.ExceptionFilter;
import com.ledgerguard.reconciliation.ReconciliationRepository.ExceptionView;
import com.ledgerguard.reconciliation.ReconciliationRepository.ExternalRecordView;
import com.ledgerguard.reconciliation.ReconciliationRepository.RunView;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Reconciliation runs and the exception workflow.
 *
 * <p>A run happens in ONE REPEATABLE READ transaction. Its first statement fixes both the snapshot and the
 * cutoff time, so every internal record it compares comes from the same instant. A posting that commits
 * while the run is in progress is simply not part of this run (the next run sees it), and it can never
 * appear as a false MISSING_EXTERNAL.
 *
 * <p>Reconciliation never changes ledger data. Findings are resolved by people, and any correction is
 * an ordinary authorized transaction or reversal.
 */
@Service
public class ReconciliationService {

    private final ReconciliationRepository repository;
    private final AccountRepository accounts;
    private final AuditService audit;
    private final OutboxRepository outbox;
    private final TransactionRunner runner;
    private final MeterRegistry registry;

    public ReconciliationService(ReconciliationRepository repository, AccountRepository accounts, AuditService audit,
                                 OutboxRepository outbox, TransactionRunner runner, MeterRegistry registry) {
        this.repository = repository;
        this.accounts = accounts;
        this.audit = audit;
        this.outbox = outbox;
        this.runner = runner;
        this.registry = registry;
    }

    public record RunDetail(RunView run, List<ExternalRecordView> externalRecords, List<ExceptionView> exceptions) {}

    public RunDetail run(byte[] csv, String sourceName, UUID accountId, LocalDate from, LocalDate to, String actor) {
        List<ExternalRecord> records = ReconciliationCsvParser.parse(csv);
        LocalDate periodFrom = from != null ? from
                : records.stream().map(ExternalRecord::valueDate).min(Comparator.naturalOrder()).orElseThrow();
        LocalDate periodTo = to != null ? to
                : records.stream().map(ExternalRecord::valueDate).max(Comparator.naturalOrder()).orElseThrow();
        if (periodFrom.isAfter(periodTo)) {
            throw ApiException.badRequest("INVALID_PERIOD", "from must not be after to");
        }
        if (periodFrom.plusDays(366).isBefore(periodTo)) {
            throw ApiException.badRequest("INVALID_PERIOD", "A reconciliation period can span at most one year");
        }
        if (accountId != null && accounts.findById(accountId).isEmpty()) {
            throw ApiException.notFound("Account " + accountId + " not found");
        }
        String source = sanitize(sourceName);
        UUID runId = UUID.randomUUID();

        Timer.Sample sample = Timer.start(registry);
        runner.inRepeatableRead(() -> {
            Instant cutoff = repository.databaseNow(); // first statement: fixes the snapshot and the cutoff
            List<InternalRecord> internals = repository.internalRecords(periodFrom, periodTo, cutoff, accountId);
            MatchResult result = ReconciliationMatcher.match(records, internals);

            repository.insertRun(runId, source, accountId, periodFrom, periodTo, cutoff, records.size(),
                    internals.size(), result.matched(), result.findings().size(), actor);
            Map<Integer, Long> externalIds = repository.insertExternalRecords(runId, records, result.outcomes());
            for (Finding f : result.findings()) {
                repository.insertException(runId, f, f.externalRow() == null ? null : externalIds.get(f.externalRow()));
            }

            Map<String, Integer> byType = new TreeMap<>();
            result.findings().forEach(f -> byType.merge(f.type().name(), 1, Integer::sum));
            audit.record(actor, "RECONCILIATION_RUN", "ReconciliationRun", runId.toString(),
                    Maps.of("source", source, "externalRecords", records.size(), "internalRecords", internals.size(),
                            "matched", result.matched(), "exceptions", byType));
            outbox.append("ReconciliationRun", runId, "ReconciliationCompleted",
                    Maps.of("runId", runId, "matched", result.matched(), "exceptions", result.findings().size()));
            if (!result.findings().isEmpty()) {
                outbox.append("ReconciliationRun", runId, "ReconciliationExceptionsCreated",
                        Maps.of("runId", runId, "byType", byType));
            }
            return null;
        });
        sample.stop(Timer.builder("ledgerguard.reconciliation.duration").register(registry));
        return detail(runId);
    }

    public RunDetail detail(UUID runId) {
        RunView run = repository.findRun(runId)
                .orElseThrow(() -> ApiException.notFound("Reconciliation run " + runId + " not found"));
        List<ExceptionView> exceptions = repository.exceptions(new ExceptionFilter(runId, null, null), 0, 1000).items();
        return new RunDetail(run, repository.externalRecords(runId), exceptions);
    }

    public PageResponse<RunView> runs(int page, int size) {
        return repository.runs(PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    public PageResponse<ExceptionView> exceptions(ExceptionFilter filter, int page, int size) {
        return repository.exceptions(filter, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    public record ExceptionUpdate(ExceptionStatus status, String assignedTo, String note) {}

    /**
     * Moves an exception through its workflow. Closing (RESOLVED or DISMISSED) requires a note:
     * what was done, or why the finding is not a real problem. The ledger is never modified here.
     */
    public ExceptionView updateException(UUID id, ExceptionUpdate update, String actor) {
        String note = update.note() == null || update.note().isBlank() ? null : update.note().trim();
        String assignee = update.assignedTo() == null || update.assignedTo().isBlank() ? null : update.assignedTo().trim();
        return runner.inTransaction(() -> {
            ExceptionView current = repository.findExceptionForUpdate(id)
                    .orElseThrow(() -> ApiException.notFound("Reconciliation exception " + id + " not found"));
            ExceptionStatus target = update.status() == null ? current.status() : update.status();
            if (current.status().isClosed()) {
                throw ApiException.conflict("EXCEPTION_CLOSED", "This exception is already " + current.status());
            }
            if (target != current.status() && !current.status().canTransitionTo(target)) {
                throw ApiException.conflict("INVALID_EXCEPTION_TRANSITION",
                        "Cannot move an exception from " + current.status() + " to " + target);
            }
            if (target.isClosed() && note == null) {
                throw ApiException.badRequest("NOTE_REQUIRED",
                        target == ExceptionStatus.DISMISSED
                                ? "Dismissing an exception requires a written justification"
                                : "Resolving an exception requires a note describing the resolution");
            }
            repository.updateException(id, target, assignee, note);
            audit.record(actor, "RECONCILIATION_EXCEPTION_UPDATED", "ReconciliationException", id.toString(),
                    Maps.of("from", current.status().name(), "to", target.name(), "assignedTo", assignee, "note", note,
                            "type", current.type()));
            return repository.findException(id).orElseThrow();
        });
    }

    private static String sanitize(String name) {
        if (name == null || name.isBlank()) {
            return "upload.csv";
        }
        String base = name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._ -]", "_");
        return base.length() > 255 ? base.substring(0, 255) : base;
    }
}
