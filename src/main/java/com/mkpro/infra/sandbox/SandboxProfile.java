package com.mkpro.infra.sandbox;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.mkpro.infra.computer.backend.X11CommandBuilder;
import com.mkpro.infra.ssh.AuthType;

import java.io.Serializable;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Persistent YAML profile describing a managed sandbox target (SSH VM, Docker container, or Local host).
 *
 * <p>SECURITY INVARIANT: This profile NEVER stores plaintext {@code password}, {@code passphrase},
 * or {@code privateKeyContent}. All sensitive credentials live in the AES-GCM encrypted
 * {@code sandbox_vault} in {@link com.mkpro.CentralMemory} referenced via {@link #secretRef}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SandboxProfile implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final Pattern VALID_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]+$");

    private String id = "default";
    private String name = "";
    private SandboxType type = SandboxType.SSH_VM;
    private String host = "";
    private int port = 22;
    private String username = "";
    private AuthType authType = AuthType.PASSWORD;
    private String privateKeyPath = "";
    private String secretRef = "";
    private String dockerImage = "";
    private String containerName = "";
    private String display = X11CommandBuilder.DEFAULT_DISPLAY;
    private String defaultWorkdir = "";
    private List<String> tags = new ArrayList<>();
    private boolean autoConnect = false;
    private String notes = "";

    public SandboxProfile() {}

    public SandboxProfile(String id, SandboxType type) {
        setId(id);
        setType(type);
        this.name = this.id;
    }

    /**
     * Validates a sandbox ID against {@code [a-zA-Z0-9._-]+} and rejects path traversal tokens ({@code ..}).
     */
    public static String validateId(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            throw new IllegalArgumentException("Sandbox ID must not be null or blank.");
        }
        String trimmed = rawId.trim();
        if (trimmed.contains("..") || !VALID_ID_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Invalid sandbox ID '" + rawId + "'. Must match [a-zA-Z0-9._-]+ and must not contain '..'."
            );
        }
        return trimmed;
    }

    /**
     * Sanitizes an arbitrary string into a valid sandbox ID matching {@code [a-zA-Z0-9._-]+}.
     */
    public static String sanitizeId(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return "default";
        }
        String cleaned = rawId.trim()
                .replaceAll("\\.\\.+", "-")
                .replaceAll("[^a-zA-Z0-9._-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (cleaned.isEmpty()) {
            return "default";
        }
        return cleaned;
    }

    /**
     * Creates the built-in {@code "local"} host sandbox profile.
     */
    public static SandboxProfile builtInLocal() {
        SandboxProfile p = new SandboxProfile("local", SandboxType.LOCAL);
        p.setName("Local Host");
        p.setDisplay(X11CommandBuilder.DEFAULT_DISPLAY);
        p.setTags(List.of("local", "builtin"));
        p.setNotes("Built-in local host sandbox");
        return p;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = validateId(id);
    }

    public String getName() {
        return (name != null && !name.isBlank()) ? name : id;
    }

    public void setName(String name) {
        this.name = name != null ? name.trim() : "";
    }

    public SandboxType getType() {
        return type != null ? type : SandboxType.SSH_VM;
    }

    public void setType(SandboxType type) {
        this.type = type != null ? type : SandboxType.SSH_VM;
    }

    public String getHost() {
        return host != null ? host : "";
    }

    public void setHost(String host) {
        this.host = host != null ? host.trim() : "";
    }

    public int getPort() {
        return port > 0 ? port : 22;
    }

    public void setPort(int port) {
        this.port = port > 0 ? port : 22;
    }

    public String getUsername() {
        return username != null ? username : "";
    }

    public void setUsername(String username) {
        this.username = username != null ? username.trim() : "";
    }

    public AuthType getAuthType() {
        return authType != null ? authType : AuthType.PASSWORD;
    }

    public void setAuthType(AuthType authType) {
        this.authType = authType != null ? authType : AuthType.PASSWORD;
    }

    public String getPrivateKeyPath() {
        return privateKeyPath != null ? privateKeyPath : "";
    }

    public void setPrivateKeyPath(String privateKeyPath) {
        this.privateKeyPath = privateKeyPath != null ? privateKeyPath.trim() : "";
    }

    public String getSecretRef() {
        return secretRef != null ? secretRef : "";
    }

    public void setSecretRef(String secretRef) {
        this.secretRef = secretRef != null ? secretRef.trim() : "";
    }

    public String getDockerImage() {
        return dockerImage != null ? dockerImage : "";
    }

    public void setDockerImage(String dockerImage) {
        this.dockerImage = dockerImage != null ? dockerImage.trim() : "";
    }

    public String getContainerName() {
        return containerName != null ? containerName : "";
    }

    public void setContainerName(String containerName) {
        this.containerName = containerName != null ? containerName.trim() : "";
    }

    public String getDisplay() {
        return X11CommandBuilder.sanitizeDisplay(display);
    }

    public void setDisplay(String display) {
        this.display = X11CommandBuilder.sanitizeDisplay(display);
    }

    public String getDefaultWorkdir() {
        return defaultWorkdir != null ? defaultWorkdir : "";
    }

    public void setDefaultWorkdir(String defaultWorkdir) {
        this.defaultWorkdir = defaultWorkdir != null ? defaultWorkdir.trim() : "";
    }

    public List<String> getTags() {
        return tags != null ? tags : Collections.emptyList();
    }

    public void setTags(List<String> tags) {
        List<String> cleaned = new ArrayList<>();
        if (tags != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (String t : tags) {
                if (t != null && !t.isBlank()) {
                    String norm = t.trim();
                    if (seen.add(norm.toLowerCase(Locale.ROOT))) {
                        cleaned.add(norm);
                    }
                }
            }
        }
        this.tags = cleaned;
    }

    public boolean isAutoConnect() {
        return autoConnect;
    }

    public void setAutoConnect(boolean autoConnect) {
        this.autoConnect = autoConnect;
    }

    public String getNotes() {
        return notes != null ? notes : "";
    }

    public void setNotes(String notes) {
        this.notes = notes != null ? notes.trim() : "";
    }

    @JsonIgnore
    public boolean hasTag(String tag) {
        if (tag == null || tag.isBlank() || tags == null) {
            return false;
        }
        String needle = tag.trim().toLowerCase(Locale.ROOT);
        for (String t : tags) {
            if (t != null && t.trim().toLowerCase(Locale.ROOT).equals(needle)) {
                return true;
            }
        }
        return false;
    }

    @JsonIgnore
    public String getEffectiveContainerName() {
        if (containerName != null && !containerName.isBlank()) {
            return containerName;
        }
        return "mkpro-" + sanitizeId(id);
    }

    @JsonIgnore
    public String getEndpointSummary() {
        return switch (getType()) {
            case SSH_VM -> (getUsername().isEmpty() ? "" : getUsername() + "@")
                    + (getHost().isEmpty() ? "(unconfigured)" : getHost() + ":" + getPort());
            case DOCKER -> getEffectiveContainerName()
                    + (getDockerImage().isEmpty() ? "" : " (" + getDockerImage() + ")");
            case LOCAL -> "localhost";
        };
    }

    public SandboxProfile copy() {
        SandboxProfile c = new SandboxProfile();
        c.id = this.id;
        c.name = this.name;
        c.type = this.type;
        c.host = this.host;
        c.port = this.port;
        c.username = this.username;
        c.authType = this.authType;
        c.privateKeyPath = this.privateKeyPath;
        c.secretRef = this.secretRef;
        c.dockerImage = this.dockerImage;
        c.containerName = this.containerName;
        c.display = this.display;
        c.defaultWorkdir = this.defaultWorkdir;
        c.tags = new ArrayList<>(getTags());
        c.autoConnect = this.autoConnect;
        c.notes = this.notes;
        return c;
    }

    public Map<String, Object> toSafeMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", getId());
        map.put("name", getName());
        map.put("type", getType().name());
        map.put("host", getHost());
        map.put("port", getPort());
        map.put("username", getUsername());
        map.put("authType", getAuthType().name());
        map.put("privateKeyPath", getPrivateKeyPath());
        map.put("secretRef", getSecretRef());
        map.put("dockerImage", getDockerImage());
        map.put("containerName", getContainerName());
        map.put("display", getDisplay());
        map.put("defaultWorkdir", getDefaultWorkdir());
        map.put("tags", new ArrayList<>(getTags()));
        map.put("autoConnect", isAutoConnect());
        map.put("notes", getNotes());
        return map;
    }

    @Override
    public String toString() {
        return "SandboxProfile{" +
                "id='" + id + '\'' +
                ", type=" + type +
                ", endpoint='" + getEndpointSummary() + '\'' +
                ", display='" + display + '\'' +
                ", autoConnect=" + autoConnect +
                ", tags=" + tags +
                '}';
    }
}
