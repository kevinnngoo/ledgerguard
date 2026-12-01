package com.ledgerguard.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerguard.common.ApiException;
import com.ledgerguard.reconciliation.ReconciliationModel.ExternalRecord;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReconciliationCsvParserTest {

    private static List<ExternalRecord> parse(String text) {
        return ReconciliationCsvParser.parse(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void parsesValidFileIncludingBlankReferencesQuotesAndCrlf() {
        List<ExternalRecord> records = parse("﻿" + ReconciliationCsvParser.HEADER + "\r\n"
                + "EXT-1,TX-10001,deposit,1000,usd,2026-12-01\r\n"
                + "\"EXT-2\",,WITHDRAWAL,\"250.50\",USD,2026-12-02\r\n\r\n");

        assertThat(records).hasSize(2);
        ExternalRecord first = records.get(0);
        assertThat(first.rowNumber()).isEqualTo(2);
        assertThat(first.type()).isEqualTo("DEPOSIT");
        assertThat(first.amount()).isEqualTo("1000.00");
        assertThat(first.currency()).isEqualTo("USD");
        assertThat(records.get(1).reference()).isNull();
        assertThat(records.get(1).valueDate()).isEqualTo(LocalDate.of(2026, 12, 2));
    }

    @Test
    void wrongHeaderIsRejected() {
        assertThatThrownBy(() -> parse("id,amount\nA,1"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("first line must be");
    }

    @Test
    void anyMalformedLineRejectsTheWholeFileWithLineNumbers() {
        String csv = ReconciliationCsvParser.HEADER + "\n"
                + "EXT-1,TX-1,DEPOSIT,10.00,USD,2026-12-01\n"
                + "EXT-2,TX-2,DEPOSIT,10.005,USD,2026-12-01\n"
                + "EXT-3,TX-3,REFUND,10.00,USD,2026-12-01\n"
                + "EXT-4,TX-4,DEPOSIT,abc,USD,2026-12-01\n"
                + "EXT-5,TX-5,DEPOSIT,10.00,US,2026-12-01\n"
                + "EXT-6,TX-6,DEPOSIT,10.00,USD,01/12/2026\n"
                + "EXT-7,TX-7,DEPOSIT,10.00,USD\n";

        assertThatThrownBy(() -> parse(csv))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("6 invalid line(s)")
                .hasMessageContaining("line 3: USD amounts support at most 2 decimal places")
                .hasMessageContaining("line 4: type must be DEPOSIT or WITHDRAWAL")
                .hasMessageContaining("line 5: amount 'abc' is not a number")
                .hasMessageContaining("line 6: currency must be a 3-letter code")
                .hasMessageContaining("line 7: value_date must be YYYY-MM-DD")
                .hasMessageContaining("line 8: expected 6 fields");
    }

    @Test
    void emptyAndHeaderOnlyFilesAreRejected() {
        assertThatThrownBy(() -> ReconciliationCsvParser.parse(new byte[0])).hasMessageContaining("empty");
        assertThatThrownBy(() -> parse(ReconciliationCsvParser.HEADER + "\n")).hasMessageContaining("no records");
    }

    @Test
    void splitHandlesEscapedQuotes() {
        assertThat(ReconciliationCsvParser.split("a,\"b,c\",\"say \"\"hi\"\"\",")).containsExactly("a", "b,c", "say \"hi\"", "");
    }
}
