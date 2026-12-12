package ca.nordencapital.masterdb.activity;

/** What happened. Stored by name: add new ones, never rename. */
public enum ActivityAction {
    LOGIN_SUCCEEDED,
    LOGIN_FAILED,
    ACCOUNT_LOCKED,
    LOGOUT,
    TWO_FACTOR_ENROLLED,
    TWO_FACTOR_RESET,
    RECOVERY_CODE_USED,
    RECOVERY_CODES_REGENERATED,
    USER_INVITED,
    INVITE_RESENT,
    INVITE_CANCELLED,
    INVITE_ACCEPTED,
    USER_DISABLED,
    USER_ENABLED,
    PERMISSIONS_CHANGED,
    PASSWORD_CHANGED,
    PASSWORD_RESET_REQUESTED,
    PASSWORD_RESET,
    SESSION_REVOKED,
    SESSIONS_REVOKED,
    ACTIVITY_EXPORTED,
    NAMECHEAP_ACCOUNT_SAVED,
    NAMECHEAP_ACCOUNT_REMOVED,
    NAMECHEAP_CONNECTION_TESTED,
    DOMAIN_ADDED,
    DOMAINS_IMPORTED,
    DOMAIN_DELETED,
    DNS_SETTINGS_CHANGED,
    DNS_RECORDS_WRITTEN,
    DNS_RECORDS_RESTORED,
    DNS_HEALTH_CHECKED,
    DOMAIN_ACCOUNT_CHANGED,
    SSH_KEY_CREATED,
    SERVER_ADDED,
    SERVER_UPDATED,
    SERVER_DELETED,
    SERVER_CONNECTED,
    SERVER_HOST_KEY_TRUSTED,
    SERVER_HOST_KEY_CHANGED,
    SERVER_HOST_KEY_REPLACED,
    SERVER_HEALTH_CHECKED,
    SERVER_IDENTITY_CHANGED,
    MTA_INSTALL_STARTED,
    MTA_INSTALL_FINISHED,
    MTA_SERVICE_ACTION,
    MTA_QUEUE_FLUSHED,
    MTA_REMOVED,
    SERVER_KEY_INSTALLED,
    VALIDATION_JOB_STARTED,
    VALIDATION_JOB_STOPPED,
    VALIDATION_JOB_RESUMED,
    VALIDATION_JOB_RETRIED,
    VALIDATION_JOB_FINISHED,
    VALIDATION_JOB_DELETED,
    VALIDATION_EXPORTED,
    VALIDATION_PACING_CHANGED,
    LIST_CREATED,
    LIST_UPLOADED,
    LIST_IMPORT_STARTED,
    LIST_IMPORTED,
    LIST_IMPORT_FAILED,
    LIST_UPDATED,
    LIST_DELETED,
    LIST_EXPORTED,
    /** Backups page: the Owner queued an action (details: action, request, backup). */
    BACKUP_REQUESTED,
    /** Backups page: a restore over the live database was refused (wrong 2FA code or file name). */
    BACKUP_RESTORE_REFUSED,
    /** Written by the VPS helper when it finished a request (details: action, request, status, message). */
    BACKUP_REQUEST_FINISHED,
    /** A user moved to another workspace (the entry's workspace is the new one; details.from the old one). */
    WORKSPACE_SWITCHED,
    /** Owner: a workspace (business) was added, renamed or deleted. */
    WORKSPACE_CREATED,
    WORKSPACE_RENAMED,
    WORKSPACE_DELETED,
    /** Owner: the workspaces an Admin may use changed (details: before, after). */
    USER_WORKSPACES_CHANGED,
    /** Brands (details: brand, and what changed). */
    BRAND_CREATED,
    BRAND_UPDATED,
    BRAND_ARCHIVED,
    BRAND_RESTORED,
    /** A list's brand was set or changed (details: list, brand, linked = contacts newly linked). */
    LIST_BRAND_SET,
    /** Contacts: added by hand, edited, linked to a brand by hand. Target = the contact's address. */
    CONTACT_CREATED,
    CONTACT_UPDATED,
    CONTACT_BRAND_LINKED,
    /** Two contacts merged: target = the one kept, details.merged = the address that was folded into it. */
    CONTACTS_MERGED,
    /** Owner: a contact erased (right to be forgotten). No address in the entry, only the start of its hash. */
    CONTACT_ERASED,
    /** A new consent wording version for a brand (details: brand, version, consentType). */
    CONSENT_WORDING_ADDED,
    /** An opt-in recorded on a contact. Target = the contact (details: brand, version, source). */
    CONSENT_RECORDED,
    /** Do Not Email: an address blocked by hand. Target = the address (details: scope, reason, brand). */
    DNE_BLOCKED,
    /** Do Not Email: a block removed (details: scope, reason, brand, note). Global ones: Owner only. */
    DNE_UNBLOCKED,
    /** A completed validation job blocked its hard bounces globally (details: job, blocked). */
    DNE_VALIDATION_BLOCKS,
    /** The Do Not Email page exported as CSV (details: rows). */
    DNE_EXPORTED,
    /** An import held rows and waits for review (details: list, clean, blocked, noConsent, erased). */
    LIST_IMPORT_HELD,
    /** A reviewed import was committed (details: list, clean, released, held). */
    LIST_IMPORT_COMMITTED,
    /** Held rows of an import released (imported after all) or dropped (details: list, reason, rows, note). */
    LIST_ROWS_RELEASED,
    LIST_ROWS_DROPPED,
    /** Settings of the nightly re-check changed (details: enabled, dailyCap). */
    VALIDATION_RECHECK_CHANGED,
    /** The nightly re-check queued stale addresses in a job (details: job, addresses). */
    VALIDATION_RECHECK_STARTED,
    /** Tags (details: tag, and the old name on a rename; contacts = how many lost it on a delete). */
    TAG_CREATED,
    TAG_RENAMED,
    TAG_DELETED,
    /** Contacts tagged or untagged, one or in bulk (details: tag, contacts = how many changed, via). */
    CONTACTS_TAGGED,
    CONTACTS_UNTAGGED,
    /** Segments (details: segment, version, matched). A new filter is a new version (SEGMENT_UPDATED). */
    SEGMENT_CREATED,
    SEGMENT_UPDATED,
    SEGMENT_ARCHIVED,
    /** Sending rules changed: a new version (details: brand or "Business default", version, before, after). */
    SENDING_RULES_CHANGED,
    /** An audience exported as CSV (details: brand, include/exclude segment versions, rules, counts). No addresses. */
    AUDIENCE_EXPORTED,
    /** A past audience export downloaded again (details: export, rows). */
    AUDIENCE_DOWNLOADED,
    /**
     * Contacts → Import (V34). Target = the file's name. CREATED (details: import, source, file, bytes), UPLOADED
     * (the whole file is on the server), STARTED (columns mapped: details email column, fields, existing), CHECKED
     * (every row checked, waiting for review: ready, new, updates, blocked, noConsent, erased, dropped), COMMITTED
     * ("Import N contacts" pressed), IMPORTED (details: created, updated, consents), FAILED (reason), CANCELLED.
     */
    CONTACT_IMPORT_CREATED,
    CONTACT_IMPORT_UPLOADED,
    CONTACT_IMPORT_STARTED,
    CONTACT_IMPORT_CHECKED,
    CONTACT_IMPORT_COMMITTED,
    CONTACT_IMPORTED,
    CONTACT_IMPORT_FAILED,
    CONTACT_IMPORT_CANCELLED,
    /** Held rows of a contacts import imported anyway (without consent) or dropped (details: import, rows, note). */
    CONTACT_IMPORT_ROWS_RELEASED,
    CONTACT_IMPORT_ROWS_DROPPED
}
