package io.github.dinhductai.hookferry.ingestion.status;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The pending-ingestion status (M1-9), for the banner in Operations, through the BFF. It needs the operator's token
 * with the role {@code hookferry-admin} (security/SecurityConfiguration).
 */
@RestController
class IngestionStatusController {

    private final IngestionStatusRepository repository;

    IngestionStatusController(IngestionStatusRepository repository) {
        this.repository = repository;
    }

    @GetMapping("/api/ingestion/status")
    ResponseEntity<IngestionStatus> status() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(repository.pending());
    }
}
