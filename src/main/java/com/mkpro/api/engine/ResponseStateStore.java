package com.mkpro.api.engine;

import com.mkpro.api.model.CanonicalDtos;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Bounded LRU + 30-minute TTL store for OpenAI {@code /v1/responses}
 * {@code previous_response_id} chains and session correlation.
 */
public final class ResponseStateStore {

    public static final int DEFAULT_MAX_ENTRIES = 1024;
    public static final long DEFAULT_TTL_MS = 30L * 60L * 1000L; // 30 minutes

    public record ResponseRecord(
            String responseId,
            String sessionId,
            String model,
            String outputText,
            List<CanonicalDtos.CanonicalMessage> transcriptSnapshot,
            CanonicalDtos.UsageRollup usage,
            long createdAtMs
    ) {
        public ResponseRecord {
            transcriptSnapshot = transcriptSnapshot != null ? List.copyOf(transcriptSnapshot) : Collections.emptyList();
            usage = usage != null ? usage : CanonicalDtos.UsageRollup.ZERO;
        }
    }

    private final int maxEntries;
    private final long ttlMs;
    private final LinkedHashMap<String, ResponseRecord> lruMap;

    public ResponseStateStore() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_TTL_MS);
    }

    public ResponseStateStore(int maxEntries, long ttlMs) {
        this.maxEntries = Math.max(16, maxEntries);
        this.ttlMs = Math.max(60_000L, ttlMs);
        this.lruMap = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ResponseRecord> eldest) {
                return size() > ResponseStateStore.this.maxEntries;
            }
        };
    }

    public synchronized void put(ResponseRecord record) {
        if (record == null || record.responseId() == null || record.responseId().isBlank()) {
            return;
        }
        evictExpiredLocked();
        lruMap.put(record.responseId(), record);
    }

    public synchronized Optional<ResponseRecord> get(String responseId) {
        if (responseId == null || responseId.isBlank()) {
            return Optional.empty();
        }
        evictExpiredLocked();
        ResponseRecord rec = lruMap.get(responseId);
        if (rec == null) {
            return Optional.empty();
        }
        if (isExpired(rec, System.currentTimeMillis())) {
            lruMap.remove(responseId);
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public synchronized Optional<String> resolveSessionId(String previousResponseId) {
        return get(previousResponseId).map(ResponseRecord::sessionId);
    }

    public synchronized int size() {
        evictExpiredLocked();
        return lruMap.size();
    }

    public synchronized void clear() {
        lruMap.clear();
    }

    private void evictExpiredLocked() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, ResponseRecord>> it = lruMap.entrySet().iterator();
        while (it.hasNext()) {
            if (isExpired(it.next().getValue(), now)) {
                it.remove();
            }
        }
    }

    private boolean isExpired(ResponseRecord record, long nowMs) {
        return (nowMs - record.createdAtMs()) > ttlMs;
    }
}
