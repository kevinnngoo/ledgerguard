package com.ledgerguard.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.account.AccountView;
import com.ledgerguard.common.ApiException;
import com.ledgerguard.support.Concurrently;
import com.ledgerguard.support.IntegrationTestBase;
import com.ledgerguard.transaction.TransactionDtos.DecisionRequest;
import com.ledgerguard.transaction.TransactionDtos.OperationResult;
import com.ledgerguard.transaction.TransactionDtos.ReversalRequest;
import com.ledgerguard.transaction.TransactionDtos.TransferRequest;
import com.ledgerguard.transaction.TransactionDtos.WithdrawalRequest;
import com.ledgerguard.transaction.TransactionStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;

/**
 * Manual-approval queue: withdrawals and transfers above the review threshold (10,000.00 by
 * default) wait as PENDING_APPROVAL with no journal entries, and are posted only when an approver
 * who did not initiate them approves.
 */
class ApprovalIntegrationTest extends IntegrationTestBase {

    @Autowired ObjectMapper json;

    @Test
    void amountsAboveTheThresholdWaitAndPostNothing() {
        AccountView source = fundedAccount("Review source", "50000.00");

        OperationResult atThreshold = withdraw(source, "10000.00", "operator");
        OperationResult above = withdraw(source, "10000.01", "operator");

        assertThat(atThreshold.httpStatus()).isEqualTo(201);
        assertThat(atThreshold.body().status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(above.httpStatus()).isEqualTo(202);
        assertThat(above.body().status()).isEqualTo(TransactionStatus.PENDING_APPROVAL);
        assertThat(above.body().entries()).isEmpty();
        assertThat(above.body().postedAt()).isNull();
        assertThat(above.body().decidedBy()).isNull();
        assertThat(balance(source.id())).isEqualByComparingTo("40000.00");
        assertLedgerHealthy();
    }

    @Test
    void depositsAreNeverHeld() {
        AccountView account = fundedAccount("Large deposit", "250000.00");
        assertThat(balance(account.id())).isEqualByComparingTo("250000.00");
    }

    @Test
    void approvalPostsTheTransferAtApprovalTime() {
        AccountView source = fundedAccount("Approve source", "20000.00");
        AccountView destination = newAccount("Approve destination");
        OperationResult pending = transfer(source, destination, "15000.00", "operator");

        OperationResult approved = transactionService.approve(pending.body().id(),
                new DecisionRequest("Verified with the customer by phone"), key(), "approver");

        assertThat(approved.httpStatus()).isEqualTo(200);
        assertThat(approved.body().status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(approved.body().reference()).isEqualTo(pending.body().reference());
        assertThat(approved.body().entries()).hasSize(2);
        assertThat(approved.body().balanced()).isTrue();
        assertThat(approved.body().postedAt()).isNotNull();
        assertThat(approved.body().initiatedBy()).isEqualTo("operator");
        assertThat(approved.body().decidedBy()).isEqualTo("approver");
        assertThat(approved.body().decisionNote()).isEqualTo("Verified with the customer by phone");
        assertThat(balance(source.id())).isEqualByComparingTo("5000.00");
        assertThat(balance(destination.id())).isEqualByComparingTo("15000.00");
        assertThat(auditActions(pending.body().id())).containsExactly("TRANSACTION_PENDING_APPROVAL", "TRANSACTION_APPROVED");
        assertProjectionMatchesLedger(source.id());
        assertLedgerHealthy();
    }

    @Test
    void approvedTransactionCanBeReversedLikeAnyPostedOne() {
        AccountView source = fundedAccount("Approve then reverse", "20000.00");
        OperationResult pending = withdraw(source, "12000.00", "operator");
        transactionService.approve(pending.body().id(), new DecisionRequest(null), key(), "approver");

        OperationResult reversal = transactionService.reverse(pending.body().id(),
                new ReversalRequest("Approved in error"), key(), "admin");

        assertThat(reversal.httpStatus()).isEqualTo(201);
        assertThat(balance(source.id())).isEqualByComparingTo("20000.00");
        assertLedgerHealthy();
    }

    @Test
    void rejectionRecordsTheDecisionAndPostsNothing() {
        AccountView source = fundedAccount("Reject source", "20000.00");
        OperationResult pending = withdraw(source, "15000.00", "operator");

        assertThatThrownBy(() -> transactionService.rejectPending(pending.body().id(), new DecisionRequest("  "), key(), "approver"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("NOTE_REQUIRED"));

        OperationResult rejected = transactionService.rejectPending(pending.body().id(),
                new DecisionRequest("Customer did not confirm"), key(), "approver");

        assertThat(rejected.httpStatus()).isEqualTo(200);
        assertThat(rejected.body().status()).isEqualTo(TransactionStatus.REJECTED);
        assertThat(rejected.body().rejectionCode()).isEqualTo("REJECTED_BY_APPROVER");
        assertThat(rejected.body().decidedBy()).isEqualTo("approver");
        assertThat(rejected.body().decisionNote()).isEqualTo("Customer did not confirm");
        assertThat(rejected.body().entries()).isEmpty();
        assertThat(rejected.body().postedAt()).isNull();
        assertThat(balance(source.id())).isEqualByComparingTo("20000.00");

        // A decided transaction cannot be decided again.
        assertThatThrownBy(() -> transactionService.approve(pending.body().id(), new DecisionRequest(null), key(), "admin"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("NOT_PENDING_APPROVAL"));
        assertLedgerHealthy();
    }

    @Test
    void initiatorCannotApproveOrRejectTheirOwnTransaction() {
        AccountView source = fundedAccount("Self approval", "20000.00");
        OperationResult byAdmin = withdraw(source, "15000.00", "admin");

        assertThatThrownBy(() -> transactionService.approve(byAdmin.body().id(), new DecisionRequest(null), key(), "admin"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("SEPARATION_OF_DUTIES"));
        assertThatThrownBy(() -> transactionService.rejectPending(byAdmin.body().id(), new DecisionRequest("no"), key(), "admin"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("SEPARATION_OF_DUTIES"));

        assertThat(transactionService.get(byAdmin.body().id()).transaction().status()).isEqualTo(TransactionStatus.PENDING_APPROVAL);
        assertThat(balance(source.id())).isEqualByComparingTo("20000.00");
    }

    @Test
    void concurrentDecisionsWithDifferentKeysPostExactlyOnce() throws Exception {
        AccountView source = fundedAccount("Double approval source", "100000.00");
        AccountView destination = newAccount("Double approval destination");
        UUID id = transfer(source, destination, "20000.00", "operator").body().id();

        List<Callable<String>> decisions = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            boolean approve = i % 2 == 0;
            decisions.add(() -> {
                try {
                    return approve
                            ? transactionService.approve(id, new DecisionRequest(null), key(), "approver").body().status().name()
                            : transactionService.rejectPending(id, new DecisionRequest("race"), key(), "approver").body().status().name();
                } catch (ApiException e) {
                    return e.code();
                }
            });
        }
        List<String> outcomes = Concurrently.run(decisions);

        long decided = outcomes.stream().filter(o -> o.equals("POSTED") || o.equals("REJECTED")).count();
        assertThat(decided).as("exactly one decision wins: %s", outcomes).isEqualTo(1);
        assertThat(outcomes.stream().filter("NOT_PENDING_APPROVAL"::equals).count()).isEqualTo(9);
        assertThat(ledger.entriesForTransaction(id).size()).isIn(0, 2);
        BigDecimalPair balances = new BigDecimalPair(balance(source.id()).toPlainString(), balance(destination.id()).toPlainString());
        assertThat(balances).isIn(new BigDecimalPair("80000.00", "20000.00"), new BigDecimalPair("100000.00", "0.00"));
        assertLedgerHealthy();
    }

    @Test
    void approvalRechecksFundsAndRejectsWhenTheyHaveGone() {
        AccountView source = fundedAccount("Funds gone source", "25000.00");
        OperationResult pending = withdraw(source, "20000.00", "operator");
        // Nothing is reserved while the transaction waits: smaller withdrawals still post.
        withdraw(source, "9000.00", "operator");

        OperationResult result = transactionService.approve(pending.body().id(), new DecisionRequest(null), key(), "approver");

        assertThat(result.httpStatus()).isEqualTo(422);
        assertThat(result.body().status()).isEqualTo(TransactionStatus.REJECTED);
        assertThat(result.body().rejectionCode()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(result.body().decidedBy()).isEqualTo("approver");
        assertThat(result.body().entries()).isEmpty();
        assertThat(balance(source.id())).isEqualByComparingTo("16000.00");
        assertLedgerHealthy();
    }

    @Test
    void retriedApprovalReplaysTheOriginalResponse() {
        AccountView source = fundedAccount("Approval replay", "20000.00");
        OperationResult pending = withdraw(source, "15000.00", "operator");
        String approvalKey = key();

        OperationResult first = transactionService.approve(pending.body().id(), new DecisionRequest("ok"), approvalKey, "approver");
        OperationResult retry = transactionService.approve(pending.body().id(), new DecisionRequest("ok"), approvalKey, "approver");

        assertThat(first.replayed()).isFalse();
        assertThat(retry.replayed()).isTrue();
        assertThat(retry.httpStatus()).isEqualTo(200);
        assertThat(retry.body().status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(ledger.entriesForTransaction(pending.body().id())).hasSize(2);
        assertThat(balance(source.id())).isEqualByComparingTo("5000.00");
        assertLedgerHealthy();
    }

    @Test
    void pendingTransactionsCannotBeReversed() {
        AccountView source = fundedAccount("Pending reversal", "20000.00");
        OperationResult pending = withdraw(source, "15000.00", "operator");

        assertThatThrownBy(() -> transactionService.reverse(pending.body().id(), new ReversalRequest("x"), key(), "approver"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("NOT_POSTED"));
    }

    @Test
    void databaseRefusesIllegalDecisionsWrittenDirectly() {
        AccountView source = fundedAccount("DB decision rules", "20000.00");
        UUID pendingId = withdraw(source, "15000.00", "operator").body().id();
        UUID postedId = withdraw(source, "100.00", "operator").body().id();

        // The initiator cannot be the decider, even through raw SQL.
        assertThatThrownBy(() -> jdbc.sql("""
                        UPDATE transactions SET status = 'REJECTED', rejection_code = 'X', rejection_reason = 'x',
                               decided_by = initiated_by, decided_at = now() WHERE id = :id""")
                .param("id", pendingId).update())
                .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_tx_decider_not_initiator");
        // A posted transaction can never go back to the queue.
        assertThatThrownBy(() -> jdbc.sql("UPDATE transactions SET status = 'PENDING_APPROVAL', posted_at = NULL WHERE id = :id")
                .param("id", postedId).update())
                .isInstanceOf(DataAccessException.class).hasMessageContaining("Illegal transaction status transition");
        // Decision fields cannot be edited outside a decision.
        assertThatThrownBy(() -> jdbc.sql("UPDATE transactions SET decision_note = 'edited' WHERE id = :id")
                .param("id", postedId).update())
                .isInstanceOf(DataAccessException.class).hasMessageContaining("can only change when a pending transaction is decided");
        // Deposits never wait for approval.
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO transactions (id, reference, type, status, amount, currency, destination_account_id, initiated_by)
                        VALUES (:id, :ref, 'DEPOSIT', 'PENDING_APPROVAL', 20000, 'USD', :a, 'operator')""")
                .param("id", UUID.randomUUID()).param("ref", "TX-T" + System.nanoTime() % 100000000).param("a", source.id()).update())
                .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_tx_pending_type");

        assertThat(transactionService.get(pendingId).transaction().status()).isEqualTo(TransactionStatus.PENDING_APPROVAL);
    }

    @Test
    void approvalOverHttpRequiresTheApproverRole() throws Exception {
        AccountView source = fundedAccount("HTTP approval source", "20000.00");
        String created = mvc.perform(post("/api/v1/transactions/withdrawals").with(httpBasic("operator", PASSWORD))
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\":\"%s\",\"amount\":\"15000.00\"}".formatted(source.id())))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andReturn().getResponse().getContentAsString();
        JsonNode body = json.readTree(created);
        String id = body.get("id").asText();

        mvc.perform(get("/api/v1/transactions?status=PENDING_APPROVAL&reference=" + body.get("reference").asText())
                        .with(httpBasic("viewer", PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(id));

        mvc.perform(post("/api/v1/transactions/" + id + "/approval").with(httpBasic("operator", PASSWORD))
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/transactions/" + id + "/rejection").with(httpBasic("operator", PASSWORD))
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"x\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/transactions/" + id + "/approval").with(httpBasic("approver", PASSWORD))
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"checked\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("POSTED"))
                .andExpect(jsonPath("$.decidedBy").value("approver"))
                .andExpect(jsonPath("$.entries.length()").value(2));
    }

    private record BigDecimalPair(String first, String second) {}

    private OperationResult withdraw(AccountView account, String amount, String actor) {
        return transactionService.withdraw(new WithdrawalRequest(account.id(), usd(amount), null, null), key(), actor);
    }

    private OperationResult transfer(AccountView from, AccountView to, String amount, String actor) {
        return transactionService.transfer(new TransferRequest(from.id(), to.id(), usd(amount), null, null), key(), actor);
    }

    private List<String> auditActions(UUID transactionId) {
        return jdbc.sql("SELECT action FROM audit_events WHERE resource_type = 'Transaction' AND resource_id = :id ORDER BY id")
                .param("id", transactionId.toString()).query(String.class).list();
    }
}
