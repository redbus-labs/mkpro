package com.mkpro.infra.sandbox;

import com.mkpro.infra.computer.DesktopBackend;

import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Per-sandbox isolated runtime bundling its {@link SandboxProfile}, dedicated {@link DesktopBackend},
 * isolated {@link DesktopSessionState}, and a per-sandbox {@link ReentrantLock} so concurrent
 * threads driving separate sandboxes never contend or corrupt each other's state.
 */
public class SandboxRuntime {

    private volatile SandboxProfile profile;
    private volatile DesktopBackend backend;
    private final DesktopSessionState state;
    private final ReentrantLock lock = new ReentrantLock();

    public SandboxRuntime(SandboxProfile profile, DesktopBackend backend, DesktopSessionState state) {
        this.profile = Objects.requireNonNull(profile, "profile must not be null");
        this.backend = Objects.requireNonNull(backend, "backend must not be null");
        this.state = state != null ? state : new DesktopSessionState();
    }

    public String getSandboxId() {
        return profile.getId();
    }

    public SandboxProfile getProfile() {
        return profile;
    }

    public DesktopBackend getBackend() {
        return backend;
    }

    public DesktopSessionState getState() {
        return state;
    }

    public ReentrantLock getLock() {
        return lock;
    }

    public void updateProfileAndBackend(SandboxProfile updatedProfile, DesktopBackend updatedBackend) {
        if (updatedProfile != null) {
            this.profile = updatedProfile;
            if (updatedProfile.getDisplay() != null && !updatedProfile.getDisplay().isBlank()) {
                this.state.setDisplay(updatedProfile.getDisplay());
            }
        }
        if (updatedBackend != null) {
            this.backend = updatedBackend;
        }
    }
}
