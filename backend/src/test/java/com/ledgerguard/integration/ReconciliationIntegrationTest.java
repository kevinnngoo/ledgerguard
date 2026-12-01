package com.ledgerguard.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.ledgerguard.account.AccountView;
import com.ledgerguard.reconciliation.ReconciliationCsvParser;
import com.ledgerguard.support.IntegrationTestBase;
import com.ledgerguard.transaction.TransactionDtos.DepositRequest;
import com.ledgerguard.transaction.TransactionDtos.TransactionResponse;
import com.ledgerguard.transaction.TransactionDtos.WithdrawalRequest;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

class ReconciliationIntegrationTest extends IntegrationTestBase {

    private TransactionResponse deposit(AccountView a, String amount) {
        return transactionService.deposit(new DepositRequest(a.id(), usd(amount), null, null), key(), "operator").body();
    }

    private TransactionResponse withdraw(AccountView a, String amount) {
        return transactionService.withdraw(new WithdrawalRequest(a.id(), usd(amount), null, null), key(), "operator").body();
    }

    private static String day(TransactionResponse t) {
        return t.postedAt().atOffset(ZoneOffset.UTC).toLocalDate().toString();
    }

    private MvcResult upload(String csv, AccountView scope, String user) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "statement.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8));
        return mvc.perform(multipart("/api/v1/reconciliation/runs").file(file)
                        .param("accountId", scope.id().toString())
                        .with(httpBasic(user, PASSWORD)))
                .andReturn();
    }

    @Test
    void detectsEveryPlantedDiscrepancyWithoutTouchingTheLedger() throws Exception {
        AccountView account = newAccount("Recon account");
        TransactionResponse exact = deposit(account, "1000");
        TransactionResponse shortPaid = deposit(account, "500");
        TransactionResponse wrongCurrency = deposit(account, "250");
        TransactionResponse noReference = deposit(account, "40");
        TransactionResponse duplicated = withdraw(account, "100");
        TransactionResponse missing = withdraw(account, "75");
        String csv = String.join("\n", List.of(ReconciliationCsvParser.HEADER,
                "S1," + exact.reference() + ",DEPOSIT,1000.00,USD," + day(exact),
                "S2," + shortPaid.reference() + ",DEPOSIT,499.50,USD," + day(shortPaid),
                "S3," + wrongCurrency.reference() + ",DEPOSIT,250.00,EUR," + day(wrongCurrency),
                "S4,,DEPOSIT,40.00,USD," + day(noReference),
                "S5," + duplicated.reference() + ",WITHDRAWAL,100.00,USD," + day(duplicated),
                "S6," + duplicated.reference() + ",WITHDRAWAL,100.00,USD," + day(duplicated),
                "S7,TX-99999999,DEPOSIT,42.00,USD," + day(exact))) + "\n";
        var balanceBefore = balance(account.id());
        long entriesBefore = jdbc.sql("SELECT count(*) FROM journal_entries").query(Long.class).single();

        MvcResult result = upload(csv, account, "operator");

        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        String json = result.getResponse().getContentAsString();
        assertThat((Integer) JsonPath.read(json, "$.run.externalRecords")).isEqualTo(7);
        assertThat((Integer) JsonPath.read(json, "$.run.internalRecords")).isEqualTo(6);
        assertThat((Integer) JsonPath.read(json, "$.run.matched")).isEqualTo(3);
        assertThat((Integer) JsonPath.read(json, "$.run.exceptions")).isEqualTo(5);
        List<String> types = JsonPath.read(json, "$.exceptions[*].type");
        assertThat(types).containsExactlyInAnyOrder("AMOUNT_MISMATCH", "CURRENCY_MISMATCH", "DUPLICATE_EXTERNAL",
                "MISSING_EXTERNAL", "MISSING_INTERNAL");
        List<String> statuses = JsonPath.read(json, "$.externalRecords[*].matchStatus");
        assertThat(statuses).containsExactly("MATCHED", "DISCREPANCY", "DISCREPANCY", "MATCHED_BY_ATTRIBUTES",
                "MATCHED", "DUPLICATE", "UNMATCHED");
        List<String> missingRefs = JsonPath.read(json, "$.exceptions[?(@.type == 'MISSING_EXTERNAL')].transactionReference");
        assertThat(missingRefs).containsExactly(missing.reference());
        List<String> differences = JsonPath.read(json, "$.exceptions[?(@.type == 'AMOUNT_MISMATCH')].difference");
        assertThat(differences).containsExactly("-0.50");

        // Reconciliation reports; it never "fixes" the books.
        assertThat(balance(account.id())).isEqualByComparingTo(balanceBefore);
        assertThat(jdbc.sql("SELECT count(*) FROM journal_entries").query(Long.class).single()).isEqualTo(entriesBefore);
        assertLedgerHealthy();
    }

    @Test
    void exceptionWorkflowRequiresNotesAndClosedIsTerminal() throws Exception {
        AccountView account = newAccount("Recon workflow");
        TransactionResponse d = deposit(account, "10");
        String csv = ReconciliationCsvParser.HEADER + "\nS1," + d.reference() + ",DEPOSIT,9.99,USD," + day(d) + "\n";
        String json = upload(csv, account, "operator").getResponse().getContentAsString();
        String exceptionId = JsonPath.read(json, "$.exceptions[0].id");
        String url = "/api/v1/reconciliation/exceptions/" + exceptionId;

        mvc.perform(patch(url).with(httpBasic("operator", PASSWORD)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INVESTIGATING\",\"assignedTo\":\"operator\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INVESTIGATING"))
                .andExpect(jsonPath("$.assignedTo").value("operator"));
        mvc.perform(patch(url).with(httpBasic("operator", PASSWORD)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DISMISSED\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NOTE_REQUIRED"));
        mvc.perform(patch(url).with(httpBasic("operator", PASSWORD)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"note\":\"Bank confirmed a 0.01 fee; booked separately\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolvedAt").exists());
        mvc.perform(patch(url).with(httpBasic("operator", PASSWORD)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"OPEN\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EXCEPTION_CLOSED"));

        long audited = jdbc.sql("SELECT count(*) FROM audit_events WHERE action = 'RECONCILIATION_EXCEPTION_UPDATED' AND resource_id = :id")
                .param("id", exceptionId).query(Long.class).single();
        assertThat(audited).isEqualTo(2);
    }

    @Test
    void closedExceptionsAreTerminalInTheDatabaseToo() throws Exception {
        AccountView account = newAccount("Recon trigger");
        TransactionResponse d = deposit(account, "10");
        String csv = ReconciliationCsvParser.HEADER + "\nS1,TX-NOPE-1,DEPOSIT,10.00,USD," + day(d) + "\n";
        String json = upload(csv, account, "operator").getResponse().getContentAsString();
        List<String> ids = JsonPath.read(json, "$.exceptions[*].id");
        jdbc.sql("UPDATE reconciliation_exceptions SET status = 'DISMISSED', resolution_note = 'x', resolved_at = now() WHERE id = CAST(:id AS uuid)")
                .param("id", ids.get(0)).update();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.sql(
                        "UPDATE reconciliation_exceptions SET status = 'OPEN' WHERE id = CAST(:id AS uuid)")
                .param("id", ids.get(0)).update())
                .hasMessageContaining("already DISMISSED");
    }

    @Test
    void malformedFilesAreRejectedWithLineNumbersAndNothingIsStored() throws Exception {
        AccountView account = newAccount("Recon malformed");
        long runsBefore = jdbc.sql("SELECT count(*) FROM reconciliation_runs").query(Long.class).single();
        String csv = ReconciliationCsvParser.HEADER + "\nS1,TX-1,DEPOSIT,1.001,USD,2026-12-01\n";

        MvcResult result = upload(csv, account, "operator");

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(result.getResponse().getContentAsString()).contains("INVALID_CSV").contains("line 2");
        assertThat(jdbc.sql("SELECT count(*) FROM reconciliation_runs").query(Long.class).single()).isEqualTo(runsBefore);
    }

    @Test
    void onlyOperatorsUploadAndViewersCanRead() throws Exception {
        AccountView account = newAccount("Recon rbac");
        assertThat(upload(ReconciliationCsvParser.HEADER + "\nS1,TX-1,DEPOSIT,1.00,USD,2026-12-01\n", account, "viewer")
                .getResponse().getStatus()).isEqualTo(403);
        mvc.perform(get("/api/v1/reconciliation/runs").with(httpBasic("viewer", PASSWORD))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/reconciliation/exceptions?status=OPEN").with(httpBasic("auditor", PASSWORD)))
                .andExpect(status().isOk());
    }

    @Test
    void simulationScenarioDetectsAllPlantedDiscrepancies() throws Exception {
        mvc.perform(post("/api/v1/simulations/reconciliation").with(httpBasic("operator", PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allDetected").value(true))
                .andExpect(jsonPath("$.ledgerHealthy").value(true))
                .andExpect(jsonPath("$.planted.length()").value(5))
                .andExpect(jsonPath("$.run.run.matched").value(3));
    }
}
