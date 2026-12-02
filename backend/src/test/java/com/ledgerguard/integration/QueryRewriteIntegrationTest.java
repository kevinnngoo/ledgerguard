package com.ledgerguard.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.account.AccountView;
import com.ledgerguard.common.PageResponse;
import com.ledgerguard.support.IntegrationTestBase;
import com.ledgerguard.transaction.TransactionDtos.DepositRequest;
import com.ledgerguard.transaction.TransactionDtos.TransferRequest;
import com.ledgerguard.transaction.TransactionDtos.WithdrawalRequest;
import com.ledgerguard.transaction.TransactionRecord;
import com.ledgerguard.transaction.TransactionRepository.Filter;
import com.ledgerguard.transaction.TransactionStatus;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The queries rewritten after the EXPLAIN ANALYZE study must return exactly what the originals did.
 */
class QueryRewriteIntegrationTest extends IntegrationTestBase {

    @Autowired ObjectMapper json;

    private String transfer(AccountView from, AccountView to, String amount) {
        return transactionService.transfer(new TransferRequest(from.id(), to.id(), new BigDecimal(amount), null, null),
                key(), "operator").body().reference();
    }

    @Test
    void accountFilterReturnsBothDirectionsInOrderAcrossPages() {
        AccountView a = fundedAccount("Query A", "1000.00");          // deposit: A is destination
        AccountView b = fundedAccount("Query B", "1000.00");
        AccountView c = fundedAccount("Query C", "1000.00");
        AccountView d = fundedAccount("Query D", "1000.00");
        List<String> expected = new ArrayList<>();
        expected.add(jdbc.sql("SELECT reference FROM transactions WHERE destination_account_id = :a")
                .param("a", a.id()).query(String.class).single());
        expected.add(transfer(a, b, "10.00"));                         // A is source
        expected.add(transfer(b, a, "20.00"));                         // A is destination
        transfer(c, d, "30.00");                                       // unrelated
        expected.add(transactionService.withdraw(new WithdrawalRequest(a.id(), new BigDecimal("5.00"), null, null),
                key(), "operator").body().reference());
        String rejected = transactionService.withdraw(new WithdrawalRequest(a.id(), new BigDecimal("999999.00"), null, null),
                key(), "operator").body().reference();
        expected.add(rejected);
        List<String> newestFirst = expected.reversed();

        List<String> seen = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            PageResponse<TransactionRecord> p = transactionService.list(new Filter(null, null, a.id(), null, null, null), page, 2);
            assertThat(p.totalItems()).isEqualTo(5);
            assertThat(p.totalPages()).isEqualTo(3);
            p.items().forEach(t -> seen.add(t.reference()));
        }
        assertThat(seen).containsExactlyElementsOf(newestFirst);

        PageResponse<TransactionRecord> rejectedOnly = transactionService.list(
                new Filter(TransactionStatus.REJECTED, null, a.id(), null, null, null), 0, 20);
        assertThat(rejectedOnly.totalItems()).isEqualTo(1);
        assertThat(rejectedOnly.items()).extracting(TransactionRecord::reference).containsExactly(rejected);

        PageResponse<TransactionRecord> none = transactionService.list(new Filter(null, null, newAccount("Query empty").id(),
                null, null, null), 0, 20);
        assertThat(none.totalItems()).isZero();
        assertThat(none.items()).isEmpty();
    }

    @Test
    void dailyVolumeCountsTodaysPostingsAndRejections() throws Exception {
        JsonNode before = today();
        AccountView a = fundedAccount("Daily A", "100.00");
        transactionService.withdraw(new WithdrawalRequest(a.id(), new BigDecimal("999.00"), null, null), key(), "operator");
        transactionService.deposit(new DepositRequest(a.id(), new BigDecimal("2.50"), null, null), key(), "operator");
        JsonNode after = today();

        assertThat(after.get("posted").asLong() - before.get("posted").asLong()).isEqualTo(2);
        assertThat(after.get("rejected").asLong() - before.get("rejected").asLong()).isEqualTo(1);
        assertThat(new BigDecimal(after.get("postedValue").asText()).subtract(new BigDecimal(before.get("postedValue").asText())))
                .isEqualByComparingTo("102.50");
    }

    private JsonNode today() throws Exception {
        String body = mvc.perform(get("/api/v1/reports/overview").with(httpBasic("viewer", PASSWORD)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode days = json.readTree(body).get("last14Days");
        assertThat(days).hasSize(14);
        JsonNode last = days.get(13);
        assertThat(last.get("day").asText()).isEqualTo(LocalDate.now(ZoneOffset.UTC).toString());
        return last;
    }
}
