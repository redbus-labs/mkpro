package com.mkpro.infra.sandbox;

import com.mkpro.infra.computer.ComputerUseKillSwitch;
import com.mkpro.infra.computer.DesktopBackend;
import com.mkpro.infra.computer.backend.DockerDesktopBackend;
import com.mkpro.infra.computer.backend.LocalDesktopBackend;
import com.mkpro.infra.computer.backend.SshX11Backend;
import com.mkpro.infra.computer.backend.X11CommandBuilder;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages isolated per-sandbox {@link DesktopBackend} instances keyed by sandbox ID.
 */
public class DesktopBackendPool {

    private final Map<String, DesktopBackend> backends = new ConcurrentHashMap<>();
    private final ComputerUseKillSwitch killSwitch;

    public DesktopBackendPool() {
        this(ComputerUseKillSwitch.getInstance());
    }

    public DesktopBackendPool(ComputerUseKillSwitch killSwitch) {
        this.killSwitch = killSwitch != null ? killSwitch : ComputerUseKillSwitch.getInstance();
    }

    /**
     * Returns an existing or newly created {@link DesktopBackend} configured specifically for {@code profile}.
     * Recreates the backend if the profile's type changed (e.g. SSH_VM -> DOCKER).
     */
    public DesktopBackend getOrCreate(SandboxProfile profile) {
        if (profile == null) {
            throw new IllegalArgumentException("SandboxProfile must not be null");
        }
        String id = profile.getId();
        SandboxType type = profile.getType();
        String display = X11CommandBuilder.sanitizeDisplay(profile.getDisplay());

        return backends.compute(id, (key, existing) -> {
            if (type == SandboxType.LOCAL) {
                if (existing instanceof LocalDesktopBackend) {
                    return existing;
                }
                return new LocalDesktopBackend(killSwitch);
            }
            if (type == SandboxType.DOCKER) {
                String container = profile.getEffectiveContainerName();
                String image = !profile.getDockerImage().isBlank()
                        ? profile.getDockerImage()
                        : DockerDesktopBackend.DEFAULT_IMAGE;
                if (existing instanceof DockerDesktopBackend ddb) {
                    ddb.setContainerName(container);
                    ddb.setImageName(image);
                    ddb.setDisplay(display);
                    return ddb;
                }
                return new DockerDesktopBackend(container, image, display);
            }
            // Default: SSH_VM
            if (existing instanceof SshX11Backend sxb) {
                sxb.setAlias(id);
                sxb.setDisplay(display);
                return sxb;
            }
            return new SshX11Backend(id, display, DesktopSessionState.DEFAULT_WIDTH, DesktopSessionState.DEFAULT_HEIGHT);
        });
    }

    /**
     * Convenience lookup for ad-hoc or unregistered sandbox IDs.
     */
    public DesktopBackend getOrCreate(String sandboxId, SandboxType type, String display) {
        String id = (sandboxId != null && !sandboxId.isBlank()) ? sandboxId.trim() : "default";
        SandboxProfile synthetic = new SandboxProfile(id, type != null ? type : SandboxType.SSH_VM);
        synthetic.setDisplay(display);
        return getOrCreate(synthetic);
    }

    public DesktopBackend get(String sandboxId) {
        if (sandboxId == null || sandboxId.isBlank()) {
            return null;
        }
        return backends.get(sandboxId.trim());
    }

    public void evict(String sandboxId) {
        if (sandboxId != null && !sandboxId.isBlank()) {
            backends.remove(sandboxId.trim());
        }
    }

    public void clear() {
        backends.clear();
    }
}
