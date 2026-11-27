package ca.nordencapital.masterdb.auth.session;

import ca.nordencapital.masterdb.auth.AuthProperties;
import ca.nordencapital.masterdb.auth.permission.PermissionService;
import ca.nordencapital.masterdb.auth.user.User;
import ca.nordencapital.masterdb.auth.user.UserStatus;
import ca.nordencapital.masterdb.workspace.WorkspaceRef;
import ca.nordencapital.masterdb.workspace.WorkspaceService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Sign-in sessions: start one at login, check one on every request, end one
 * at logout.
 *
 * <p><b>Opaque token, not a JWT.</b> The cookie carries 256 random bits and
 * the database keeps their SHA-256. Every request looks the row up anyway (so
 * that a revoked session stops working at once), and then a JWT would add
 * nothing but a signing key to keep secret and rotate, and claims that can be
 * stale. With an opaque token the row is the single truth: revoke it, disable
 * the user, or let it expire, and the very next request is refused.
 */
@Service
public class SessionService {

    static final int USER_AGENT_MAX = 255;
    static final int IP_MAX = 45;

    private final UserSessionRepository sessions;
    private final PermissionService permissions;
    private final AuthProperties.Session settings;
    private final Clock clock;
    private final WorkspaceService workspaces;

    public SessionService(UserSessionRepository sessions, PermissionService permissions, AuthProperties properties,
            Clock clock, WorkspaceService workspaces) {
        this.sessions = sessions;
        this.workspaces = workspaces;
        this.permissions = permissions;
        this.settings = properties.session();
        this.clock = clock;
    }

    /**
     * A new session for {@code user}. The returned token goes into the cookie
     * and nowhere else: it is not stored, logged or returned again. It starts in
     * the workspace used last (or the first one the user may use); the website
     * still lets the user choose when there are several.
     */
    @Transactional
    public IssuedSession start(User user, String ip, String userAgent) {
        String token = SessionTokens.generate();
        WorkspaceRef first = workspaces.initialFor(user.getId(), user.isOwner());
        UserSession session = sessions.save(UserSession.start(user, SessionTokens.hash(token), clock.instant(),
                settings.absoluteTimeout(), truncate(ip, IP_MAX), truncate(userAgent, USER_AGENT_MAX),
                first == null ? null : first.id()));
        return new IssuedSession(token, session.getPublicId(), session.getExpiresAt());
    }

    /**
     * The caller behind a cookie's token, or empty when the token is unknown,
     * revoked, expired, idle too long, or its user can no longer sign in.
     * Moves {@code last_seen_at} forward at most once per touch interval.
     *
     * <p>The workspaces the user may use are read again on every request, so a
     * workspace the Owner takes away is gone at once: a session working in it
     * is left with no workspace (403 {@code WORKSPACE_REQUIRED} until another is
     * chosen).
     */
    @Transactional
    public Optional<AuthPrincipal> authenticate(String token) {
        if (!SessionTokens.isWellFormed(token)) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        Optional<UserSession> found = sessions.findByTokenHashWithUser(SessionTokens.hash(token));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        UserSession session = found.get();
        User user = session.getUser();
        if (!session.isUsable(now, settings.idleTimeout()) || user.getStatus() != UserStatus.ACTIVE) {
            return Optional.empty();
        }
        if (!now.isBefore(session.getLastSeenAt().plus(settings.touchInterval()))) {
            sessions.touch(session.getId(), now);
        }
        List<WorkspaceRef> allowed = workspaces.allowed(user.getId(), user.isOwner());
        WorkspaceRef current = session.getWorkspaceId() == null ? null : allowed.stream()
                .filter(w -> w.id() == session.getWorkspaceId()).findFirst().orElse(null);
        Set<Long> allowedIds = new HashSet<>();
        allowed.forEach(w -> allowedIds.add(w.id()));
        return Optional.of(new AuthPrincipal(user.getId(), user.getPublicId(), user.getEmail(), user.getFullName(),
                user.isOwner(), session.getId(), session.getPublicId(), permissions.effective(user), current,
                allowedIds));
    }

    /** Ends one session. Ending an ended session changes nothing. */
    @Transactional
    public void revoke(Long sessionId) {
        sessions.revoke(sessionId, clock.instant());
    }

    /** A session as the sessions pages show it. {@code current}: the one making this request. */
    public record SessionView(UUID publicId, Instant createdAt, Instant lastSeenAt, Instant expiresAt, String ip,
            String userAgent, boolean current) {
    }

    /** The user's usable sessions, most recently used first. */
    @Transactional(readOnly = true)
    public java.util.List<SessionView> open(Long userId, Long currentSessionId) {
        Instant now = clock.instant();
        return sessions.findOpen(userId, now).stream()
                .filter(s -> s.isUsable(now, settings.idleTimeout()))
                .map(s -> new SessionView(s.getPublicId(), s.getCreatedAt(), s.getLastSeenAt(), s.getExpiresAt(),
                        s.getIp(), s.getUserAgent(), s.getId().equals(currentSessionId)))
                .toList();
    }

    /** Ends one of the user's sessions by its public id. False if the user has no such session. */
    @Transactional
    public boolean revoke(Long userId, UUID sessionPublicId) {
        return sessions.findByUserAndPublicId(userId, sessionPublicId)
                .map(s -> sessions.revoke(s.getId(), clock.instant()) >= 0)
                .orElse(false);
    }

    /** Ends every session of the user ("log out everywhere", disable, password reset). */
    @Transactional
    public int revokeAll(Long userId) {
        return sessions.revokeAllForUser(userId, clock.instant());
    }

    /** Ends every session of the user except {@code keepSessionId} (password change, "other devices"). */
    @Transactional
    public int revokeOthers(Long userId, Long keepSessionId) {
        return sessions.revokeAllExcept(userId, keepSessionId, clock.instant());
    }

    /** How long the cookie should live: the session's absolute limit. */
    public Duration cookieMaxAge() {
        return settings.absoluteTimeout();
    }

    private static String truncate(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    /** A freshly started session. {@link #toString()} never shows the token. */
    public record IssuedSession(String token, UUID publicId, Instant expiresAt) {
        @Override
        public String toString() {
            return "IssuedSession[" + publicId + "]";
        }
    }
}
