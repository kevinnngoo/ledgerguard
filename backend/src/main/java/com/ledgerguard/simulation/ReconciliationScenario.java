package com.ledgerguard.simulation;

import com.ledgerguard.account.AccountDtos.CreateAccountRequest;
import com.ledgerguard.account.AccountService;
import com.ledgerguard.account.AccountView;
import com.ledgerguard.ledger.IntegrityService;
import com.ledgerguard.ledger.LedgerRepository;
import com.ledgerguard.reconciliation.ReconciliationCsvParser;
import com.ledgerguard.reconciliation.ReconciliationRepository.ExceptionView;
import com.ledgerguard.reconciliation.ReconciliationService;
import com.ledgerguard.reconciliation.ReconciliationService.RunDetail;
import com.ledgerguard.transaction.TransactionDtos.DepositRequest;
import com.ledgerguard.transaction.TransactionDtos.TransactionResponse;
import com.ledgerguard.transaction.TransactionDtos.WithdrawalRequest;
import com.ledgerguard.transaction.TransactionService;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Simulation Lab scenario 5: a synthetic external statement with planted discrepancies is reconciled
 * against a fresh simulation account, and the result reports which plants the engine detected.
 */
@Service
@ConditionalOnProperty(prefix = "ledgerguard.simulation", name = "enabled", havingValue = "true")
public class ReconciliationScenario {

    private final AccountService accounts;
    private final TransactionService transactions;
    private final ReconciliationService reconciliation;
    private final LedgerRepository ledger;
    private final IntegrityService integrity;

    public ReconciliationScenario(AccountService accounts, TransactionService transactions,
                                  ReconciliationService reconciliation, LedgerRepository ledger, IntegrityService integrity) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.reconciliation = reconciliation;
        this.ledger = ledger;
        this.integrity = integrity;
    }

    public record Planted(String description, String expectedFinding, boolean detected) {}

    public record Result(String csv, List<Planted> planted, boolean allDetected, String balanceBefore,
                         String balanceAfter, boolean ledgerHealthy, RunDetail run) {}

    public Result run(String actor) {
        AccountView account = accounts.create(new CreateAccountRequest("SIM Reconciliation", null, null), actor, true);
        TransactionResponse funding = deposit(account, "5000.00", actor);
        TransactionResponse exact = deposit(account, "1000.00", actor);
        TransactionResponse shortPaid = deposit(account, "500.00", actor);
        TransactionResponse wrongCurrency = deposit(account, "250.00", actor);
        TransactionResponse duplicated = withdraw(account, "100.00", actor);
        TransactionResponse missing = withdraw(account, "75.00", actor);

        String fundingDate = dateOf(funding);
        List<String> lines = new ArrayList<>();
        lines.add(ReconciliationCsvParser.HEADER);
        lines.add("STMT-001," + exact.reference() + ",DEPOSIT,1000.00,USD," + dateOf(exact));
        lines.add("STMT-002," + shortPaid.reference() + ",DEPOSIT,499.50,USD," + dateOf(shortPaid));
        lines.add("STMT-003," + wrongCurrency.reference() + ",DEPOSIT,250.00,EUR," + dateOf(wrongCurrency));
        lines.add("STMT-004," + duplicated.reference() + ",WITHDRAWAL,100.00,USD," + dateOf(duplicated));
        lines.add("STMT-005," + duplicated.reference() + ",WITHDRAWAL,100.00,USD," + dateOf(duplicated));
        lines.add("STMT-006,,DEPOSIT,5000.00,USD," + fundingDate);
        lines.add("STMT-007,TX-99999999,DEPOSIT,42.00,USD," + fundingDate);
        // missing withdrawal is deliberately absent from the statement
        String csv = String.join("\n", lines) + "\n";

        String before = ledger.projectedBalance(account.id()).toPlainString();
        RunDetail run = reconciliation.run(csv.getBytes(StandardCharsets.UTF_8), "simulated-statement.csv",
                account.id(), null, null, actor);
        String after = ledger.projectedBalance(account.id()).toPlainString();

        List<Planted> planted = List.of(
                planted(run, "Deposit " + shortPaid.reference() + " reported as 499.50 instead of 500.00",
                        "AMOUNT_MISMATCH", shortPaid.id()),
                planted(run, "Deposit " + wrongCurrency.reference() + " reported in EUR", "CURRENCY_MISMATCH",
                        wrongCurrency.id()),
                planted(run, "Withdrawal " + duplicated.reference() + " appears twice on the statement",
                        "DUPLICATE_EXTERNAL", null),
                planted(run, "Withdrawal " + missing.reference() + " missing from the statement", "MISSING_EXTERNAL",
                        missing.id()),
                planted(run, "Statement line TX-99999999 has no internal transaction", "MISSING_INTERNAL", null));
        boolean all = planted.stream().allMatch(Planted::detected)
                && run.exceptions().size() == planted.size()
                && run.run().matched() == 3;
        return new Result(csv, planted, all, before, after, integrity.check().healthy(), run);
    }

    private static Planted planted(RunDetail run, String description, String type, UUID transactionId) {
        boolean detected = run.exceptions().stream()
                .filter(e -> e.type().equals(type))
                .map(ExceptionView::transactionId)
                .anyMatch(id -> transactionId == null || transactionId.equals(id));
        return new Planted(description, type, detected);
    }

    private TransactionResponse deposit(AccountView account, String amount, String actor) {
        return transactions.deposit(new DepositRequest(account.id(), new BigDecimal(amount), null, "Reconciliation simulation"),
                "sim-rec-" + UUID.randomUUID(), actor).body();
    }

    private TransactionResponse withdraw(AccountView account, String amount, String actor) {
        return transactions.withdraw(new WithdrawalRequest(account.id(), new BigDecimal(amount), null, "Reconciliation simulation"),
                "sim-rec-" + UUID.randomUUID(), actor).body();
    }

    private static String dateOf(TransactionResponse t) {
        LocalDate date = t.postedAt().atOffset(ZoneOffset.UTC).toLocalDate();
        return date.toString();
    }
}
