package com.mkpro.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkpro.infra.computer.ComputerUseMode;
import com.mkpro.utils.PathUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Fail-closed asynchronous approval queue and structured JSONL audit logger for Computer Use.
 *
 * <ul>
 *   <li>In {@link ComputerUseMode#VM_ONLY} or {@link ComputerUseMode#LOCAL_AUTONOMOUS},
 *       proposals resolve immediately to {@code true}.</li>
 *   <li>In {@link ComputerUseMode#LOCAL_SUPERVISED}, proposals are emitted over {@link MkProEventBus}
 *       and fail CLOSED to {@code false} (REJECTED) after {@link #DEFAULT_APPROVAL_TIMEOUT_MS} (30s).
 *       Timeout NEVER auto-approves.</li>
 *   <li>Every GUI action is appended as a structured JSON line to
 *       {@code <mkpro-data-dir>/computer_audit.jsonl} without ever logging raw secrets.</li>
 * </ul>
 */
public class ComputerApprovalService {

    public static final long DEFAULT_APPROVAL_TIMEOUT_MS = 30_000L;

    public static volatile ComputerApprovalService INSTANCE = new ComputerApprovalService();

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, PendingAction> pendingActions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "computer-approval-timeout");
        t.setDaemon(true);
        return t;
    });

    private final long approvalTimeoutMs;
    private final Path auditLogPath;
    private final Object auditFileLock = new Object();

    public record ComputerActionProposal(
            String id,
            ComputerUseMode mode,
            String backend,
            String action,
            String target,
            long createdAtMs
    ) {
        public static ComputerActionProposal create(ComputerUseMode mode, String backend, String action, String target) {
            return new ComputerActionProposal(
                    "cu-" + UUID.randomUUID().toString().substring(0, 8),
                    mode != null ? mode : ComputerUseMode.VM_ONLY,
                    backend != null ? backend : "unknown",
                    action != null ? action : "unknown",
                    target != null ? target : "",
                    System.currentTimeMillis()
            );
        }
    }

    public ComputerApprovalService() {
        this(DEFAULT_APPROVAL_TIMEOUT_MS, null);
    }

    public ComputerApprovalService(long approvalTimeoutMs, Path customAuditLogPath) {
        this.approvalTimeoutMs = Math.max(50L, approvalTimeoutMs);
        this.auditLogPath = customAuditLogPath;
    }

    public Path getAuditLogPath() {
        if (auditLogPath != null) {
            return auditLogPath;
        }
        Path dir = PathUtils.getMkproDataDir();
        PathUtils.ensureDirectory(dir);
        return dir.resolve("computer_audit.jsonl");
    }

    /**
     * Submits a Computer Use action proposal for approval.
     *
     * <p>In {@code VM_ONLY} or {@code LOCAL_AUTONOMOUS}, immediately returns a completed future ({@code true}).
     * In {@code LOCAL_SUPERVISED}, queues the proposal and schedules a fail-closed timeout resolving to {@code false}.
     */
    public CompletableFuture<Boolean> submitProposal(ComputerActionProposal proposal) {
        if (proposal == null) {
            return CompletableFuture.completedFuture(false);
        }
        if (proposal.mode() == ComputerUseMode.VM_ONLY || proposal.mode() == ComputerUseMode.LOCAL_AUTONOMOUS) {
            return CompletableFuture.completedFuture(true);
        }

        CompletableFuture<Boolean> future = new CompletableFuture<>();
        PendingAction pending = new PendingAction(proposal, future);
        pendingActions.put(proposal.id(), pending);

        if (MkProEventBus.INSTANCE != null) {
            MkProEventBus.INSTANCE.emit(MkProEvent.computerActionProposal(
                    proposal.id(),
                    proposal.mode().name(),
                    proposal.backend(),
                    proposal.action(),
                    proposal.target()
            ));
        }

        // Fail-closed timeout: NEVER auto-approve on timeout
        timeoutScheduler.schedule(() -> {
            PendingAction expired = pendingActions.remove(proposal.id());
            if (expired != null && !expired.future.isDone()) {
                expired.future.complete(false);
                if (MkProEventBus.INSTANCE != null) {
                    MkProEventBus.INSTANCE.emit(MkProEvent.computerActionRejected(
                            proposal.id(), proposal.action(), "approval_timeout_fail_closed"
                    ));
                }
            }
        }, approvalTimeoutMs, TimeUnit.MILLISECONDS);

        return future;
    }

    /**
     * Blocking convenience wrapper around {@link #submitProposal(ComputerActionProposal)}.
     * Always fails closed to {@code false} on timeout, interruption, or error.
     */
    public boolean awaitApproval(ComputerActionProposal proposal) {
        CompletableFuture<Boolean> future = submitProposal(proposal);
        try {
            Boolean res = future.get(approvalTimeoutMs + 1_000L, TimeUnit.MILLISECONDS);
            return Boolean.TRUE.equals(res);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reject(proposal.id(), "interrupted");
            return false;
        } catch (Exception e) {
            reject(proposal.id(), "timeout_fail_closed");
            return false;
        }
    }

    public boolean approve(String proposalId) {
        if (proposalId == null || proposalId.isBlank()) return false;
        PendingAction pending = pendingActions.remove(proposalId);
        if (pending != null) {
            pending.future.complete(true);
            if (MkProEventBus.INSTANCE != null) {
                MkProEventBus.INSTANCE.emit(MkProEvent.computerActionApproved(
                        proposalId, pending.proposal.action()
                ));
            }
            return true;
        }
        return false;
    }

    public boolean reject(String proposalId, String reason) {
        if (proposalId == null || proposalId.isBlank()) return false;
        PendingAction pending = pendingActions.remove(proposalId);
        if (pending != null) {
            pending.future.complete(false);
            if (MkProEventBus.INSTANCE != null) {
                MkProEventBus.INSTANCE.emit(MkProEvent.computerActionRejected(
                        proposalId, pending.proposal.action(), reason != null ? reason : "rejected"
                ));
            }
            return true;
        }
        return false;
    }

    public ComputerActionProposal getPendingProposal(String proposalId) {
        PendingAction p = pendingActions.get(proposalId);
        return p != null ? p.proposal : null;
    }

    public Map<String, ComputerActionProposal> getPendingProposals() {
        Map<String, ComputerActionProposal> out = new LinkedHashMap<>();
        pendingActions.forEach((id, pa) -> out.put(id, pa.proposal));
        return out;
    }

    public boolean hasPending() {
        return !pendingActions.isEmpty();
    }

    /**
     * Appends a structured JSONL audit record to {@code <mkpro-data-dir>/computer_audit.jsonl}.
     * Callers MUST sanitize targets via {@link com.mkpro.infra.computer.ScreenRedactor} so raw secrets are never logged.
     */
    public void logAudit(String mode,
                         String backend,
                         String action,
                         String target,
                         boolean approved,
                         String status,
                         String detail) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("timestamp", Instant.now().toString());
        record.put("epochMs", System.currentTimeMillis());
        record.put("mode", mode != null ? mode : "");
        record.put("backend", backend != null ? backend : "");
        record.put("action", action != null ? action : "");
        record.put("target", target != null ? target : "");
        record.put("approved", approved);
        record.put("status", status != null ? status : "");
        if (detail != null && !detail.isBlank()) {
            record.put("detail", detail);
        }

        synchronized (auditFileLock) {
            try {
                Path path = getAuditLogPath();
                if (path.getParent() != null) {
                    Files.createDirectories(path.getParent());
                }
                String line = JSON.writeValueAsString(record) + "\n";
                Files.writeString(
                        path,
                        line,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND
                );
            } catch (Exception ignored) {
                // Best-effort audit persistence; never crash tool execution on disk IO issue
            }
        }
    }

    private static final class PendingAction {
        final ComputerActionProposal proposal;
        final CompletableFuture<Boolean> future;

        PendingAction(ComputerActionProposal proposal, CompletableFuture<Boolean> future) {
            this.proposal = proposal;
            this.future = future;
        }
    }
}
