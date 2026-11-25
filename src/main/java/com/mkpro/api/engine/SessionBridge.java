package com.mkpro.api.engine;

import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.SessionKey;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.core.MkProContext;
import com.mkpro.plugins.SmartEventFilterPlugin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Manages isolated {@link InMemorySessionService} sessions for API Gateway turns so that
 * interactive CLI / Web UI {@code MkProContext.currentSession} is never mutated or blocked.
 *
 * <p>Supports:
 * <ul>
 *   <li>Explicit sticky sessions via {@code X-MkPro-Session-Id}</li>
 *   <li>Response-chained sticky sessions via {@code previous_response_id}</li>
 *   <li>Prefix-hash sticky sessions with automatic fork/rewind detection</li>
 *   <li>Bounded LRU + idle TTL eviction with {@link SmartEventFilterPlugin#resetSessionState(String)}</li>
 * </ul>
 */
public final class SessionBridge {

    public static final String API_APP_NAME = "mkpro-api";
    public static final String API_USER_ID = "api-client";
    public static final int DEFAULT_MAX_SESSIONS = 256;
    public static final long DEFAULT_IDLE_TTL_MS = 30L * 60L * 1000L;

    public record ResolvedSession(
            String sessionId,
            String userId,
            SessionKey sessionKey,
            boolean reused,
            boolean forked,
            List<CanonicalDtos.CanonicalMessage> deltaMessages
    ) {}

    private static final class TrackedSession {
        final String sessionId;
        final String userId;
        final String systemPromptHash;
        final List<String> committedMessageHashes = new ArrayList<>();
        long lastAccessMs;

        TrackedSession(String sessionId, String userId, String systemPromptHash) {
            this.sessionId = sessionId;
            this.userId = userId;
            this.systemPromptHash = systemPromptHash;
            this.lastAccessMs = System.currentTimeMillis();
        }
    }

    private final InMemorySessionService sessionService = new InMemorySessionService();
    private final ResponseStateStore responseStateStore;
    private final int maxSessions;
    private final long idleTtlMs;

    // Direct reference to the API Coordinator Runner's own SmartEventFilterPlugin.
    // Eviction resets ONLY this plugin — NEVER MkProContext.getSmartEventFilterPlugin()
    // which belongs to the interactive CLI / Web UI session.
    private volatile SmartEventFilterPlugin apiFilterPlugin;

    // Access-ordered LRU of sessionId -> TrackedSession
    private final LinkedHashMap<String, TrackedSession> sessionsById;
    // Maps first-turn prefix fingerprint -> set of candidate sessionIds (supporting concurrent forks)
    private final Map<String, Set<String>> prefixIndex = new LinkedHashMap<>();

    public SessionBridge(ResponseStateStore responseStateStore) {
        this(responseStateStore, DEFAULT_MAX_SESSIONS, DEFAULT_IDLE_TTL_MS);
    }

    public SessionBridge(ResponseStateStore responseStateStore, int maxSessions, long idleTtlMs) {
        this.responseStateStore = responseStateStore != null ? responseStateStore : new ResponseStateStore();
        this.maxSessions = Math.max(16, maxSessions);
        this.idleTtlMs = Math.max(60_000L, idleTtlMs);
        this.sessionsById = new LinkedHashMap<>(64, 0.75f, true);
    }

    public InMemorySessionService getSessionService() {
        return sessionService;
    }

    public ResponseStateStore getResponseStateStore() {
        return responseStateStore;
    }

    /**
     * Registers the API Coordinator Runner's dedicated {@link SmartEventFilterPlugin} instance
     * so session eviction resets only API filter state without touching interactive CLI/Web state.
     */
    public void setApiFilterPlugin(SmartEventFilterPlugin apiFilterPlugin) {
        this.apiFilterPlugin = apiFilterPlugin;
    }

    public SmartEventFilterPlugin getApiFilterPlugin() {
        return apiFilterPlugin;
    }

    /**
     * Resolves or creates an isolated API session for the incoming request, returning only the
     * delta messages when an existing session's prefix matches cleanly, or the full message list
     * when starting fresh or when a conversation fork/edit is detected.
     */
    public synchronized ResolvedSession resolve(CanonicalDtos.CanonicalTurnRequest request,
                                                String targetAgent,
                                                MkProContext context) {
        evictExpiredLocked(context);

        String userId = (targetAgent != null && !targetAgent.isBlank()) ? targetAgent : API_USER_ID;
        List<CanonicalDtos.CanonicalMessage> messages = request != null ? request.messages() : Collections.emptyList();
        String sysHash = sha256(request != null && request.systemPrompt() != null ? request.systemPrompt() : "");
        List<String> incomingHashes = hashMessages(messages);

        // 1. Explicit X-MkPro-Session-Id header
        if (request != null && request.sessionIdHeader() != null && !request.sessionIdHeader().isBlank()) {
            String sanitized = sanitizeSessionId(request.sessionIdHeader());
            String explicitId = "hdr-" + sanitized;
            TrackedSession existing = sessionsById.get(explicitId);
            if (existing != null && existing.userId.equals(userId) && existing.systemPromptHash.equals(sysHash)) {
                if (isStrictPrefix(existing.committedMessageHashes, incomingHashes)) {
                    existing.lastAccessMs = System.currentTimeMillis();
                    List<CanonicalDtos.CanonicalMessage> delta = sliceTail(messages, existing.committedMessageHashes.size());
                    return new ResolvedSession(explicitId, userId, new SessionKey(API_APP_NAME, userId, explicitId),
                            true, false, delta);
                }
                // Explicit session ID reused with forked/edited history -> reset ADK session cleanly
                evictSessionLocked(explicitId, context);
                TrackedSession fresh = createTrackedLocked(explicitId, userId, sysHash, context);
                return new ResolvedSession(fresh.sessionId, userId, new SessionKey(API_APP_NAME, userId, fresh.sessionId),
                        false, true, messages);
            }
            if (existing != null) {
                evictSessionLocked(explicitId, context);
            }
            TrackedSession fresh = createTrackedLocked(explicitId, userId, sysHash, context);
            return new ResolvedSession(fresh.sessionId, userId, new SessionKey(API_APP_NAME, userId, fresh.sessionId),
                    false, false, messages);
        }

        // 2. previous_response_id chain lookup
        if (request != null && request.previousResponseId() != null && !request.previousResponseId().isBlank()) {
            Optional<String> chainedSid = responseStateStore.resolveSessionId(request.previousResponseId());
            if (chainedSid.isPresent()) {
                TrackedSession existing = sessionsById.get(chainedSid.get());
                if (existing != null && existing.userId.equals(userId) && existing.systemPromptHash.equals(sysHash)) {
                    if (isStrictPrefix(existing.committedMessageHashes, incomingHashes)) {
                        existing.lastAccessMs = System.currentTimeMillis();
                        List<CanonicalDtos.CanonicalMessage> delta = sliceTail(messages, existing.committedMessageHashes.size());
                        return new ResolvedSession(existing.sessionId, userId,
                                new SessionKey(API_APP_NAME, userId, existing.sessionId),
                                true, false, delta);
                    }
                    // Delta-only continuation (client sent only new turn without full transcript)
                    if (messages.size() == 1 && !existing.committedMessageHashes.isEmpty()) {
                        existing.lastAccessMs = System.currentTimeMillis();
                        return new ResolvedSession(existing.sessionId, userId,
                                new SessionKey(API_APP_NAME, userId, existing.sessionId),
                                true, false, messages);
                    }
                    // Diverged multi-message history (e.g. forked from an earlier response_id) -> isolate cleanly
                    String forkedId = "api-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                    TrackedSession fresh = createTrackedLocked(forkedId, userId, sysHash, context);
                    if (!incomingHashes.isEmpty()) {
                        indexPrefixLocked(buildRootPrefixKey(userId, sysHash, incomingHashes.get(0)), fresh.sessionId);
                    }
                    return new ResolvedSession(fresh.sessionId, userId,
                            new SessionKey(API_APP_NAME, userId, fresh.sessionId),
                            false, true, messages);
                }
            }
        }

        // 3. Prefix-hash sticky session (multi-turn stateless clients like Cursor / OpenWebUI / Claude Code)
        if (messages.size() > 1 && !incomingHashes.isEmpty()) {
            String rootKey = buildRootPrefixKey(userId, sysHash, incomingHashes.get(0));
            Set<String> candidates = prefixIndex.get(rootKey);
            if (candidates != null && !candidates.isEmpty()) {
                TrackedSession bestMatch = null;
                boolean sawSameRootSession = false;
                for (String candidateSid : candidates) {
                    TrackedSession existing = sessionsById.get(candidateSid);
                    if (existing != null && existing.userId.equals(userId) && existing.systemPromptHash.equals(sysHash)) {
                        sawSameRootSession = true;
                        if (isStrictPrefix(existing.committedMessageHashes, incomingHashes)) {
                            if (bestMatch == null
                                    || existing.committedMessageHashes.size() > bestMatch.committedMessageHashes.size()
                                    || (existing.committedMessageHashes.size() == bestMatch.committedMessageHashes.size()
                                        && existing.lastAccessMs > bestMatch.lastAccessMs)) {
                                bestMatch = existing;
                            }
                        }
                    }
                }
                if (bestMatch != null) {
                    bestMatch.lastAccessMs = System.currentTimeMillis();
                    List<CanonicalDtos.CanonicalMessage> delta = sliceTail(messages, bestMatch.committedMessageHashes.size());
                    return new ResolvedSession(bestMatch.sessionId, userId,
                            new SessionKey(API_APP_NAME, userId, bestMatch.sessionId),
                            true, false, delta);
                }
                if (sawSameRootSession) {
                    // Prefix matched first message but diverged from all active branches -> fork cleanly without clobbering parent!
                    String forkedId = "api-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                    TrackedSession fresh = createTrackedLocked(forkedId, userId, sysHash, context);
                    indexPrefixLocked(rootKey, fresh.sessionId);
                    return new ResolvedSession(fresh.sessionId, userId,
                            new SessionKey(API_APP_NAME, userId, fresh.sessionId),
                            false, true, messages);
                }
            }
        }

        // 4. Fresh isolated session
        String newSessionId = "api-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        TrackedSession fresh = createTrackedLocked(newSessionId, userId, sysHash, context);
        if (!incomingHashes.isEmpty()) {
            indexPrefixLocked(buildRootPrefixKey(userId, sysHash, incomingHashes.get(0)), fresh.sessionId);
        }
        return new ResolvedSession(fresh.sessionId, userId,
                new SessionKey(API_APP_NAME, userId, fresh.sessionId),
                false, false, messages);
    }

    /**
     * Records the committed message hashes (request messages + assistant reply) so subsequent
     * stateless multi-turn requests can match the prefix and reuse this session cleanly.
     */
    public synchronized void recordTurnCommitted(String sessionId,
                                                 List<CanonicalDtos.CanonicalMessage> requestMessages,
                                                 String assistantReplyText) {
        recordTurnCommitted(sessionId, requestMessages, assistantReplyText, Collections.emptyList());
    }

    /**
     * Records the committed message hashes (request messages + assistant reply and/or yielded tool calls)
     * so subsequent multi-turn tool-call → tool-result round-trips match the prefix cleanly.
     */
    public synchronized void recordTurnCommitted(String sessionId,
                                                 List<CanonicalDtos.CanonicalMessage> requestMessages,
                                                 String assistantReplyText,
                                                 List<CanonicalDtos.ToolCallYield> yieldedToolCalls) {
        if (sessionId == null) return;
        TrackedSession tracked = sessionsById.get(sessionId);
        if (tracked == null) return;

        tracked.lastAccessMs = System.currentTimeMillis();
        List<String> reqHashes = hashMessages(requestMessages);
        if (!reqHashes.isEmpty()) {
            // Preserve prior baseline when a delta-only single-message continuation arrived on an existing session
            boolean isDeltaOnlyContinuation = reqHashes.size() == 1
                    && !tracked.committedMessageHashes.isEmpty()
                    && !tracked.committedMessageHashes.get(0).equals(reqHashes.get(0));
            if (isDeltaOnlyContinuation) {
                tracked.committedMessageHashes.addAll(reqHashes);
            } else {
                tracked.committedMessageHashes.clear();
                tracked.committedMessageHashes.addAll(reqHashes);
            }
        }

        boolean hasText = assistantReplyText != null && !assistantReplyText.isEmpty();
        boolean hasTools = yieldedToolCalls != null && !yieldedToolCalls.isEmpty();
        if (hasText || hasTools) {
            List<CanonicalDtos.ToolCallItem> items = new ArrayList<>();
            if (hasTools) {
                for (CanonicalDtos.ToolCallYield tc : yieldedToolCalls) {
                    items.add(new CanonicalDtos.ToolCallItem(tc.id(), tc.name(), tc.argumentsJson()));
                }
            }
            CanonicalDtos.CanonicalMessage assistantMsg = new CanonicalDtos.CanonicalMessage(
                    "assistant",
                    hasText ? assistantReplyText : "",
                    Collections.emptyList(),
                    items,
                    null,
                    null
            );
            tracked.committedMessageHashes.add(hashSingleMessage(assistantMsg));
        }

        if (!tracked.committedMessageHashes.isEmpty() && !sessionId.startsWith("hdr-")) {
            indexPrefixLocked(
                    buildRootPrefixKey(tracked.userId, tracked.systemPromptHash, tracked.committedMessageHashes.get(0)),
                    sessionId);
        }
    }

    public synchronized int activeSessionCount() {
        return sessionsById.size();
    }

    public synchronized void clearAll(MkProContext context) {
        List<String> ids = new ArrayList<>(sessionsById.keySet());
        for (String id : ids) {
            evictSessionLocked(id, context);
        }
        prefixIndex.clear();
    }

    private void indexPrefixLocked(String rootKey, String sessionId) {
        Set<String> set = prefixIndex.computeIfAbsent(rootKey, k -> new LinkedHashSet<>());
        set.remove(sessionId);
        set.add(sessionId);
    }

    private TrackedSession createTrackedLocked(String sessionId, String userId, String sysHash, MkProContext context) {
        while (sessionsById.size() >= maxSessions) {
            Iterator<String> it = sessionsById.keySet().iterator();
            if (it.hasNext()) {
                evictSessionLocked(it.next(), context);
            } else {
                break;
            }
        }
        TrackedSession tracked = new TrackedSession(sessionId, userId, sysHash);
        sessionsById.put(sessionId, tracked);
        return tracked;
    }

    private void evictExpiredLocked(MkProContext context) {
        long now = System.currentTimeMillis();
        List<String> expired = new ArrayList<>();
        for (TrackedSession ts : sessionsById.values()) {
            if ((now - ts.lastAccessMs) > idleTtlMs) {
                expired.add(ts.sessionId);
            }
        }
        for (String id : expired) {
            evictSessionLocked(id, context);
        }
    }

    private void evictSessionLocked(String sessionId, MkProContext context) {
        TrackedSession removed = sessionsById.remove(sessionId);
        if (removed == null) return;

        Iterator<Map.Entry<String, Set<String>>> it = prefixIndex.entrySet().iterator();
        while (it.hasNext()) {
            Set<String> sids = it.next().getValue();
            sids.remove(sessionId);
            if (sids.isEmpty()) {
                it.remove();
            }
        }

        try {
            sessionService.deleteSession(API_APP_NAME, removed.userId, sessionId).blockingAwait();
        } catch (Exception ignored) {
            // Session may not have been materialized yet
        }

        // Reset ONLY the API Coordinator Runner's own SmartEventFilterPlugin (never interactive CLI/Web UI)
        SmartEventFilterPlugin plugin = this.apiFilterPlugin;
        if (plugin != null) {
            try {
                plugin.resetSessionState(sessionId);
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean isStrictPrefix(List<String> committed, List<String> incoming) {
        if (committed.isEmpty() || incoming.size() <= committed.size()) {
            return false;
        }
        for (int i = 0; i < committed.size(); i++) {
            if (!committed.get(i).equals(incoming.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static List<CanonicalDtos.CanonicalMessage> sliceTail(List<CanonicalDtos.CanonicalMessage> messages, int fromIndex) {
        if (fromIndex <= 0) return messages;
        if (fromIndex >= messages.size()) {
            return messages.isEmpty() ? Collections.emptyList() : List.of(messages.get(messages.size() - 1));
        }
        return List.copyOf(messages.subList(fromIndex, messages.size()));
    }

    private static List<String> hashMessages(List<CanonicalDtos.CanonicalMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> hashes = new ArrayList<>(messages.size());
        for (CanonicalDtos.CanonicalMessage m : messages) {
            hashes.add(hashSingleMessage(m));
        }
        return hashes;
    }

    private static String hashSingleMessage(CanonicalDtos.CanonicalMessage m) {
        if (m == null) {
            return sha256("user\n");
        }
        String r = m.role() != null ? m.role().trim().toLowerCase() : "user";
        String t = m.text() != null ? m.text().trim() : "";
        StringBuilder sb = new StringBuilder();
        sb.append(r).append("\n").append(t);
        if (m.toolCallId() != null && !m.toolCallId().isBlank()) {
            sb.append("\ntcid:").append(m.toolCallId().trim());
        }
        if (m.toolName() != null && !m.toolName().isBlank()) {
            sb.append("\ntname:").append(m.toolName().trim());
        }
        if (!m.toolCalls().isEmpty()) {
            for (CanonicalDtos.ToolCallItem tc : m.toolCalls()) {
                sb.append("\ntc:").append(tc.id() != null ? tc.id() : "")
                        .append(":").append(tc.name() != null ? tc.name() : "")
                        .append(":").append(tc.argumentsJson() != null ? tc.argumentsJson().trim() : "");
            }
        }
        if (!m.mediaBlobs().isEmpty()) {
            for (CanonicalDtos.MediaBlob blob : m.mediaBlobs()) {
                if (blob != null) {
                    sb.append("\nmedia:").append(blob.mimeType() != null ? blob.mimeType() : "")
                            .append(":").append(blob.data() != null ? blob.data().length : 0)
                            .append(":").append(sha256Bytes(blob.data()));
                }
            }
        }
        return sha256(sb.toString());
    }

    private static String sha256Bytes(byte[] data) {
        if (data == null || data.length == 0) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (Exception e) {
            return String.valueOf(data.length);
        }
    }

    private static String buildRootPrefixKey(String userId, String sysHash, String firstMsgHash) {
        return userId + "|" + sysHash + "|" + firstMsgHash;
    }

    private static String sanitizeSessionId(String raw) {
        String clean = raw.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (clean.length() > 64) {
            clean = clean.substring(0, 64);
        }
        return clean.isEmpty() ? "default" : clean;
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input != null ? input : "").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return String.valueOf(input != null ? input.hashCode() : 0);
        }
    }
}
