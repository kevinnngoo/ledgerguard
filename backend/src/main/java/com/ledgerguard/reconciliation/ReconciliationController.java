package com.ledgerguard.reconciliation;

import com.ledgerguard.common.ApiException;
import com.ledgerguard.common.PageResponse;
import com.ledgerguard.reconciliation.ReconciliationModel.ExceptionStatus;
import com.ledgerguard.reconciliation.ReconciliationRepository.ExceptionFilter;
import com.ledgerguard.reconciliation.ReconciliationRepository.ExceptionView;
import com.ledgerguard.reconciliation.ReconciliationRepository.RunView;
import com.ledgerguard.reconciliation.ReconciliationService.ExceptionUpdate;
import com.ledgerguard.reconciliation.ReconciliationService.RunDetail;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.security.Principal;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/reconciliation")
@Tag(name = "Reconciliation")
public class ReconciliationController {

    private final ReconciliationService service;

    public ReconciliationController(ReconciliationService service) {
        this.service = service;
    }

    @PostMapping(path = "/runs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Upload a synthetic external statement CSV and reconcile it against the ledger (OPERATOR)")
    public ResponseEntity<RunDetail> run(@RequestPart("file") MultipartFile file,
                                         @RequestParam(required = false) UUID accountId,
                                         @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                         @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                         Principal principal) throws IOException {
        if (file.getSize() > ReconciliationCsvParser.MAX_BYTES) {
            throw ApiException.badRequest("INVALID_CSV", "The uploaded file is too large");
        }
        RunDetail detail = service.run(file.getBytes(), file.getOriginalFilename(), accountId, from, to, principal.getName());
        return ResponseEntity.status(HttpStatus.CREATED).body(detail);
    }

    @GetMapping("/runs")
    @Operation(summary = "Reconciliation history, newest first")
    public PageResponse<RunView> runs(@RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "20") int size) {
        return service.runs(page, size);
    }

    @GetMapping("/runs/{id}")
    @Operation(summary = "A run with every external record (and its internal match) and its exceptions")
    public RunDetail run(@PathVariable UUID id) {
        return service.detail(id);
    }

    @GetMapping("/exceptions")
    @Operation(summary = "Reconciliation exceptions, highest severity first")
    public PageResponse<ExceptionView> exceptions(@RequestParam(required = false) UUID runId,
                                                  @RequestParam(required = false) ExceptionStatus status,
                                                  @RequestParam(required = false) String type,
                                                  @RequestParam(defaultValue = "0") int page,
                                                  @RequestParam(defaultValue = "50") int size) {
        return service.exceptions(new ExceptionFilter(runId, status, type), page, size);
    }

    public record ExceptionUpdateRequest(ExceptionStatus status, @Size(max = 64) String assignedTo,
                                         @Size(max = 500) String note) {}

    @PatchMapping("/exceptions/{id}")
    @Operation(summary = "Investigate, resolve or dismiss an exception (OPERATOR; closing requires a note)")
    public ExceptionView update(@PathVariable UUID id,
                                @jakarta.validation.Valid @RequestBody ExceptionUpdateRequest request,
                                Principal principal) {
        return service.updateException(id, new ExceptionUpdate(request.status(), request.assignedTo(), request.note()),
                principal.getName());
    }

    @GetMapping(path = "/template", produces = "text/csv")
    @Operation(summary = "CSV header and an example line")
    public String template() {
        return ReconciliationCsvParser.HEADER + "\nEXT-0001,TX-10000,DEPOSIT,1000.00,USD," + LocalDate.now() + "\n";
    }
}
