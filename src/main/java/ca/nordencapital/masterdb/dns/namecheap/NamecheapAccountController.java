package ca.nordencapital.masterdb.dns.namecheap;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.dns.namecheap.NamecheapAccountService.AccountInput;
import ca.nordencapital.masterdb.dns.namecheap.NamecheapAccountService.AccountItem;
import ca.nordencapital.masterdb.dns.namecheap.NamecheapAccountService.AccountView;
import ca.nordencapital.masterdb.dns.namecheap.NamecheapAccountService.TestResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Namecheap accounts. The API key goes in, never out. */
@Tag(name = "DNS")
@RestController
@RequestMapping("/api/v1/dns/namecheap")
public class NamecheapAccountController {

    private final NamecheapAccountService service;

    public NamecheapAccountController(NamecheapAccountService service) {
        this.service = service;
    }

    /** {@code apiKey} blank = keep the saved key (required when adding); {@code clientIp} blank = the server's. */
    public record AccountRequest(@Size(max = 200) String label, @Size(max = 200) String apiUser,
            @Size(max = 200) String username, @Size(max = 200) String apiKey, @Size(max = 100) String clientIp,
            @Size(max = 20) String environment) {
        @Override
        public String toString() {
            return "AccountRequest[label=" + label + ", apiUser=" + apiUser + ", apiKey=(hidden)]";
        }

        AccountInput input() {
            return new AccountInput(label, apiUser, username, apiKey, clientIp, environment);
        }
    }

    /** The old single-account body. */
    public record SaveRequest(@Size(max = 200) String apiUser, @Size(max = 200) String username,
            @Size(max = 200) String apiKey) {
        @Override
        public String toString() {
            return "SaveRequest[apiUser=" + apiUser + ", username=" + username + ", apiKey=(hidden)]";
        }
    }

    // ---- several accounts ----------------------------------------------------------------

    @Operation(summary = "Namecheap accounts", description = "Label, API user, username, whether a key is set "
            + "(never the key), the client IP sent, production/sandbox, last test and how many domains use it.")
    @RequiresPermission(module = Module.DNS, action = Action.VIEW)
    @GetMapping("/accounts")
    public List<AccountItem> list() {
        return service.list();
    }

    @RequiresPermission(module = Module.DNS, action = Action.VIEW)
    @GetMapping("/accounts/{id}")
    public AccountItem get(@PathVariable UUID id) {
        return service.get(id);
    }

    @Operation(summary = "Add an account", description = "Label unique, API user unique per environment (409). "
            + "`apiKey` required. Empty `clientIp` = NAMECHEAP_CLIENT_IP. `environment` production (default) or "
            + "sandbox.")
    @RequiresPermission(module = Module.DNS, action = Action.EDIT)
    @PostMapping("/accounts")
    public ResponseEntity<AccountItem> create(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody AccountRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(caller, body.input()));
    }

    @Operation(summary = "Change an account", description = "Blank `apiKey` keeps the saved key; a new one "
            + "replaces it.")
    @RequiresPermission(module = Module.DNS, action = Action.EDIT)
    @PutMapping("/accounts/{id}")
    public AccountItem update(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody AccountRequest body) {
        return service.update(caller, id, body.input());
    }

    @Operation(summary = "Delete an account", description = "409 NAMECHEAP_ACCOUNT_IN_USE while domains use it: "
            + "move them to another account or unlink them first (PUT /dns/domains/{id}/account).")
    @RequiresPermission(module = Module.DNS, action = Action.DELETE)
    @DeleteMapping("/accounts/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        service.delete(caller, id);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Test an account", description = "Calls namecheap.domains.getList with it. Always 200 "
            + "with `ok`; on failure `code` is NAMECHEAP_IP_NOT_WHITELISTED, NAMECHEAP_INVALID_KEY, NAMECHEAP_ERROR "
            + "or NAMECHEAP_UNREACHABLE. The result is stored on the account.")
    @RequiresPermission(module = Module.DNS, action = Action.RUN)
    @PostMapping("/accounts/{id}/test")
    public TestResult test(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        return service.test(caller, id);
    }

    // ---- the old single-account calls: act on the first account --------------------------

    @Operation(summary = "The first account (old single-account call)", deprecated = true)
    @RequiresPermission(module = Module.DNS, action = Action.VIEW)
    @GetMapping("/account")
    public AccountView legacyGet() {
        return service.legacyView();
    }

    @Operation(summary = "Add or change the first account (old single-account call)", deprecated = true)
    @RequiresPermission(module = Module.DNS, action = Action.EDIT)
    @PutMapping("/account")
    public AccountView legacySave(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody SaveRequest body) {
        return service.legacySave(caller, body.apiUser(), body.username(), body.apiKey());
    }

    @Operation(summary = "Remove the first account (old single-account call)", deprecated = true)
    @RequiresPermission(module = Module.DNS, action = Action.DELETE)
    @DeleteMapping("/account")
    public ResponseEntity<Void> legacyRemove(@AuthenticationPrincipal AuthPrincipal caller) {
        service.legacyRemove(caller);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Test the first account (old single-account call)", deprecated = true)
    @RequiresPermission(module = Module.DNS, action = Action.RUN)
    @PostMapping("/account/test")
    public TestResult legacyTest(@AuthenticationPrincipal AuthPrincipal caller) {
        return service.legacyTest(caller);
    }
}
