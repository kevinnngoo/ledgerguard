package com.ledgerguard.reconciliation;

import com.ledgerguard.common.ApiException;
import com.ledgerguard.common.Money;
import com.ledgerguard.reconciliation.ReconciliationModel.ExternalRecord;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Strict parser for synthetic external statement CSV files.
 *
 * <pre>
 * external_id,transaction_reference,type,amount,currency,value_date
 * EXT-0001,TX-10042,DEPOSIT,1000.00,USD,2026-12-01
 * EXT-0002,,WITHDRAWAL,250.00,USD,2026-12-01      (blank reference: matched by attributes)
 * </pre>
 *
 * The whole file is rejected if any row is malformed, with row-numbered errors, so a run never
 * reconciles half a file. Duplicates and unknown references are NOT parse errors: they are
 * reconciliation findings.
 */
public final class ReconciliationCsvParser {

    public static final String HEADER = "external_id,transaction_reference,type,amount,currency,value_date";
    public static final int MAX_ROWS = 10_000;
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_REPORTED_ERRORS = 10;
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_\\-.:/]{1,64}");

    private ReconciliationCsvParser() {}

    public static List<ExternalRecord> parse(byte[] content) {
        if (content == null || content.length == 0) {
            throw ApiException.badRequest("INVALID_CSV", "The uploaded file is empty");
        }
        if (content.length > MAX_BYTES) {
            throw ApiException.badRequest("INVALID_CSV", "The uploaded file exceeds " + (MAX_BYTES / 1024) + " KB");
        }
        String text = new String(content, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        String[] lines = text.split("\\r?\\n", -1);
        if (!lines[0].trim().equalsIgnoreCase(HEADER)) {
            throw ApiException.badRequest("INVALID_CSV", "The first line must be exactly: " + HEADER);
        }

        List<ExternalRecord> records = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            int rowNumber = i + 1; // 1-based line number in the file, header is line 1
            if (records.size() >= MAX_ROWS) {
                throw ApiException.badRequest("INVALID_CSV", "The file has more than " + MAX_ROWS + " records");
            }
            try {
                records.add(parseRow(rowNumber, line));
            } catch (IllegalArgumentException e) {
                errors.add("line " + rowNumber + ": " + e.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            List<String> shown = errors.subList(0, Math.min(errors.size(), MAX_REPORTED_ERRORS));
            throw ApiException.badRequest("INVALID_CSV", errors.size() + " invalid line(s); nothing was imported. "
                    + String.join("; ", shown) + (errors.size() > shown.size() ? "; ..." : ""));
        }
        if (records.isEmpty()) {
            throw ApiException.badRequest("INVALID_CSV", "The file contains no records");
        }
        return records;
    }

    private static ExternalRecord parseRow(int rowNumber, String line) {
        List<String> fields = split(line);
        if (fields.size() != 6) {
            throw new IllegalArgumentException("expected 6 fields, found " + fields.size());
        }
        String externalId = fields.get(0).trim();
        if (!IDENTIFIER.matcher(externalId).matches()) {
            throw new IllegalArgumentException("external_id must be 1-64 characters of [A-Za-z0-9_-.:/]");
        }
        String reference = fields.get(1).trim();
        if (reference.length() > 20) {
            throw new IllegalArgumentException("transaction_reference is longer than 20 characters");
        }
        String type = fields.get(2).trim().toUpperCase();
        if (!type.equals("DEPOSIT") && !type.equals("WITHDRAWAL")) {
            throw new IllegalArgumentException("type must be DEPOSIT or WITHDRAWAL");
        }
        BigDecimal amount;
        try {
            amount = Money.requireValidAmount(new BigDecimal(fields.get(3).trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("amount '" + fields.get(3).trim() + "' is not a number");
        } catch (ApiException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        String currency = fields.get(4).trim().toUpperCase();
        if (!CURRENCY.matcher(currency).matches()) {
            throw new IllegalArgumentException("currency must be a 3-letter code");
        }
        LocalDate valueDate;
        try {
            valueDate = LocalDate.parse(fields.get(5).trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("value_date must be YYYY-MM-DD");
        }
        return new ExternalRecord(rowNumber, externalId, reference.isEmpty() ? null : reference, type, amount,
                currency, valueDate);
    }

    /** Splits one CSV line; supports double-quoted fields with "" escapes. */
    static List<String> split(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    current.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                fields.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (quoted) {
            throw new IllegalArgumentException("unterminated quoted field");
        }
        fields.add(current.toString());
        return fields;
    }
}
