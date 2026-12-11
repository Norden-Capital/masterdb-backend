package ca.nordencapital.masterdb.contacts;

/**
 * What a contact's timeline entry is about. Stored by name (V26 checks the
 * names): add new ones in a migration, never rename. Later modules add theirs
 * here (consent given, unsubscribed, blocked, email sent, …).
 */
public enum ContactEventType {
    /** The shared record was made (details.via: LIST_IMPORT or MANUAL). Shown in every workspace. */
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
    VALIDATED
}
