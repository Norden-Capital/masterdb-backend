package ca.nordencapital.masterdb.storage;

import ca.nordencapital.masterdb.storage.StorageService.Usage;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The storage line at the bottom of the second sidebar: read-only, for every signed-in user. */
@Tag(name = "Storage")
@RestController
@RequestMapping("/api/v1/storage")
public class StorageController {

    private final StorageService storage;

    public StorageController(StorageService storage) {
        this.storage = storage;
    }

    @Operation(summary = "Storage used", description = "The PostgreSQL database plus stored files (uploads waiting to "
            + "be imported, database backups) out of the server's disk size, counted at most every 5 minutes. Any "
            + "signed-in user. 204 when the numbers can't be read (the line is then hidden).")
    @GetMapping
    public ResponseEntity<Usage> usage() {
        Usage u = storage.usage();
        return u == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(u);
    }
}
