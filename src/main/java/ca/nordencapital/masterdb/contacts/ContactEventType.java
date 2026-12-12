package ca.nordencapital.masterdb.contacts;

/**
 * What a contact's timeline entry is about. Stored by name (V26 checks the
 * names): add new ones in a migration, never rename. Later modules add theirs
 * here (consent given, unsubscribed, blocked, email sent, …).
 */
public enum ContactEventType {
    /** The shared record was made (details.via: CONTACT_IMPORT, LIST_IMPORT before V34, or MANUAL). Shown in every workspace. */
    CREATED,
    /** Imported with a list of this workspace (details: list, listName). */
    ADDED_TO_LIST,
    /** Linked to a brand of this workspace (details: brand, source). */
    BRAND_LINKED,
    /** Name or phone changed by hand (details: field → "before → after"). Shown in every workspace. */
    EDITED,
    /** Another contact was merged into this one (details: merged = its address). Shown in every workspace. */
    MERGED,
    /** A validation job of this workspace checked the address (details: category, job, jobName). */
    VALIDATED,
    /** An opt-in for a brand of this workspace (details: version, title, consentType, source, form, ip, optedInAt). */
    CONSENT_GIVEN,
    /**
     * The address was put on Do Not Email (details: scope, reason, source, note, brandName / jobName). A global
     * block is shown in every workspace; a business or brand block only in its workspace.
     */
    BLOCKED,
    /** A block was removed (details: scope, reason, note). Same visibility as {@link #BLOCKED}. */
    UNBLOCKED,
    /** A tag of this workspace was put on the contact (details: tag = its name then, via SINGLE or BULK). */
    TAGGED,
    /** A tag was taken off (details: tag, via). */
    UNTAGGED
}
