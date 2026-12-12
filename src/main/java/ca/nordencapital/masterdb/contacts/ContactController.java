package ca.nordencapital.masterdb.contacts;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.OwnerOnly;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.contacts.ContactService.ContactDetail;
import ca.nordencapital.masterdb.contacts.ContactService.ContactSummary;
import ca.nordencapital.masterdb.contacts.ContactService.CreateRequest;
import ca.nordencapital.masterdb.contacts.ContactService.Created;
import ca.nordencapital.masterdb.contacts.ContactService.Filter;
import ca.nordencapital.masterdb.contacts.ContactService.TimelineEntry;
import ca.nordencapital.masterdb.contacts.ContactService.UpdateRequest;
import ca.nordencapital.masterdb.web.paging.PageParams;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import ca.nordencapital.masterdb.workspace.WorkspaceScoped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

/** Contacts of the current workspace: the shared records linked to its brands. */
@Tag(name = "Contacts")
@RestController
@WorkspaceScoped
@RequestMapping("/api/v1/contacts")
public class ContactController {

    private final ContactService contacts;

    public ContactController(ContactService contacts) {
        this.contacts = contacts;
    }

    public record CreateBody(@Size(max = 300) String email, UUID brandId, @Size(max = 300) String firstName,
            @Size(max = 300) String lastName, @Size(max = 100) String phone) {
    }

    public record UpdateBody(@Size(max = 300) String firstName, @Size(max = 300) String lastName,
            @Size(max = 100) String phone) {
    }

    public record BrandBody(UUID brandId) {
    }

    public record MergeBody(UUID contactId) {
    }

    public record EraseBody(@Size(max = 300) String email) {
    }

    @Operation(summary = "Contacts", description = "Contacts linked to a brand of the current workspace, newest "
            + "first. `q` searches the address and the name; `brand` (brand public id), `source` CONTACT_IMPORT|LIST_IMPORT|MANUAL "
            + "(how a brand of this workspace got it), `domain` (exact), `blocked` ANY|GLOBAL|BUSINESS|NONE (Do Not "
            + "Email), `freshness` FRESH|STALE|NEVER (validation less than 6 months old, older, never), `tag` (tag public "
            + "id). Each row has its active `blocks` seen here, its `freshness` and this workspace's `tags`. Sort: email, domain, name, createdAt, firstSeenAt.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.VIEW)
    @GetMapping
    public PageResponse<ContactSummary> list(@RequestParam(required = false) String q,
            @RequestParam(required = false) UUID brand, @RequestParam(required = false) String source,
            @RequestParam(required = false) String domain, @RequestParam(required = false) String blocked,
            @RequestParam(required = false) String freshness, @RequestParam(required = false) UUID tag,
            @ParameterObject PageParams params) {
        return contacts.page(new Filter(q, brand, domain, source, blocked, freshness, tag),
                params.toPageable(ContactService.SORT_COLUMNS.keySet(), Sort.unsorted()));
    }

    @Operation(summary = "One contact", description = "With this workspace's brands (and each brand's first "
            + "source), its lists here, its latest validation here and its active Do Not Email `blocks` (global, and "
            + "this business's and brands').")
    @RequiresPermission(module = Module.CONTACTS, action = Action.VIEW)
    @GetMapping("/{id}")
    public ContactDetail get(@PathVariable UUID id) {
        return contacts.detail(id);
    }

    @Operation(summary = "A contact's timeline", description = "Newest first: this workspace's entries and the "
            + "ones about the shared record (`shared` true: created, edited, merged).")
    @RequiresPermission(module = Module.CONTACTS, action = Action.VIEW)
    @GetMapping("/{id}/timeline")
    public PageResponse<TimelineEntry> timeline(@PathVariable UUID id, @ParameterObject PageParams params) {
        return contacts.timeline(id, params.toPageable(Set.of()));
    }

    @Operation(summary = "Add a contact", description = "`email` and `brandId` (a brand of this workspace, not "
            + "archived) required; `firstName`, `lastName`, `phone` optional. An address already in MasterDB is "
            + "reused (only its empty fields are filled) and linked to the brand: 200 with `created` false; a new "
            + "one is 201. 409 `CONTACT_ERASED` for an erased address.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.CREATE)
    @PostMapping
    public ResponseEntity<Created> create(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody CreateBody body) {
        Created c = contacts.create(caller, new CreateRequest(body.email(), body.brandId(), body.firstName(),
                body.lastName(), body.phone()));
        return ResponseEntity.status(c.created() ? HttpStatus.CREATED : HttpStatus.OK).body(c);
    }

    @Operation(summary = "Edit a contact", description = "First name, last name, phone (blank clears). The change "
            + "is on the timeline.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.EDIT)
    @PutMapping("/{id}")
    public ContactDetail update(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody UpdateBody body) {
        return contacts.update(caller, id, new UpdateRequest(body.firstName(), body.lastName(), body.phone()));
    }

    @Operation(summary = "Link to a brand", description = "Adds a brand of this workspace by hand (first source "
            + "\"Added by hand\"); a brand already linked keeps its first source.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.EDIT)
    @PostMapping("/{id}/brands")
    public ContactDetail linkBrand(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @RequestBody BrandBody body) {
        return contacts.linkBrand(caller, id, body.brandId());
    }

    @Operation(summary = "Merge a duplicate into this contact", description = "`contactId` is folded into this one: "
            + "brand links (the earlier first source wins), list rows and timeline move here, empty fields are "
            + "filled, the other record is deleted. Recorded on the timeline and in the activity log.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.DELETE)
    @PostMapping("/{id}/merge")
    public ContactDetail merge(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @RequestBody MergeBody body) {
        return contacts.merge(caller, id, body.contactId());
    }

    @Operation(summary = "Erase a contact (Owner)", description = "Right to be forgotten: `email` must repeat the "
            + "address. Removes the record, its brand links and timeline, its list rows, and the address from "
            + "validation results and single checks; keeps only a hash so the address can never be imported again. "
            + "Logged without the address. 204.")
    @OwnerOnly
    @PostMapping("/{id}/erase")
    public ResponseEntity<Void> erase(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody EraseBody body) {
        contacts.erase(caller, id, body.email());
        return ResponseEntity.noContent().build();
    }
}
