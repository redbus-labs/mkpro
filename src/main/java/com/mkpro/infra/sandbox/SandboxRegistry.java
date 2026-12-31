package com.mkpro.infra.sandbox;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.mkpro.CentralMemory;
import com.mkpro.infra.ssh.SshSandboxConfig;
import com.mkpro.utils.PathUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Persistent YAML registry for Multi-Sandbox profiles ({@code <configDir>/sandboxes.yaml}).
 *
 * <p>Stores non-secret metadata in YAML via Jackson YAML with atomic temp+rename writes and an
 * explicit secret-hygiene guard ensuring serialized YAML NEVER contains plaintext passwords,
 * passphrases, or PEM private key headers. All secrets are stored encrypted via
 * {@link CentralMemory#saveSandboxSecrets(String, SandboxSecretBundle)}.
 */
public class SandboxRegistry {

    private static final Logger logger = LoggerFactory.getLogger(SandboxRegistry.class);
    public static final String SANDBOXES_FILENAME = "sandboxes.yaml";

    private static final Pattern PEM_PRIVATE_KEY_PATTERN =
            Pattern.compile("-----BEGIN\\s+[A-Z0-9 ]*PRIVATE KEY-----", Pattern.CASE_INSENSITIVE);
    private static final Pattern FORBIDDEN_SECRET_YAML_KEY_PATTERN =
            Pattern.compile("(?mi)^[ \\t]*(password|passphrase|privateKeyContent|private_key_content|encryptedPassword|encryptedPassphrase|encryptedPrivateKeyContent)[ \\t]*:");

    private final ObjectMapper yamlMapper;
    private final Path yamlPath;
    private final boolean allowGlobalCentralMemoryFallback;
    private volatile CentralMemory centralMemory;
    private final Map<String, SandboxProfile> profiles = new LinkedHashMap<>();
    private volatile String savedActiveSandboxId = "default";
    private volatile boolean loaded = false;

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class SandboxesDocument {
        public int version = 1;
        public String activeSandbox = "default";
        public List<SandboxProfile> sandboxes = new ArrayList<>();
    }

    public SandboxRegistry() {
        this(PathUtils.getConfigDir().resolve(SANDBOXES_FILENAME), null, true);
    }

    public SandboxRegistry(Path yamlPath, CentralMemory centralMemory) {
        this(yamlPath, centralMemory, false);
    }

    private SandboxRegistry(Path yamlPath, CentralMemory centralMemory, boolean allowGlobalCentralMemoryFallback) {
        this.yamlPath = Objects.requireNonNull(yamlPath, "yamlPath must not be null");
        this.centralMemory = centralMemory;
        this.allowGlobalCentralMemoryFallback = allowGlobalCentralMemoryFallback;
        this.yamlMapper = createYamlMapper();
    }

    private static ObjectMapper createYamlMapper() {
        YAMLFactory factory = new YAMLFactory();
        factory.disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER);
        factory.enable(YAMLGenerator.Feature.MINIMIZE_QUOTES);
        return new ObjectMapper(factory);
    }

    public Path getYamlPath() {
        return yamlPath;
    }

    public void setCentralMemory(CentralMemory centralMemory) {
        this.centralMemory = centralMemory;
    }

    private CentralMemory resolveCentralMemory() {
        if (this.centralMemory != null) {
            return this.centralMemory;
        }
        if (!allowGlobalCentralMemoryFallback) {
            return null;
        }
        try {
            return CentralMemory.getInstance();
        } catch (Exception ignored) {
            return null;
        }
    }

    public String getSavedActiveSandboxId() {
        return savedActiveSandboxId;
    }

    public synchronized void setSavedActiveSandboxId(String id) {
        if (id != null && !id.isBlank()) {
            this.savedActiveSandboxId = SandboxProfile.validateId(id);
            try {
                save();
            } catch (IOException e) {
                logger.warn("Failed to persist active sandbox '{}': {}", id, e.getMessage());
            }
        }
    }

    /**
     * Loads profiles from {@code sandboxes.yaml}. Safe to call repeatedly.
     */
    public synchronized void load() {
        profiles.clear();
        if (!Files.exists(yamlPath)) {
            loaded = true;
            return;
        }
        try {
            String raw = Files.readString(yamlPath, StandardCharsets.UTF_8);
            if (raw == null || raw.isBlank()) {
                loaded = true;
                return;
            }
            JsonNode root = yamlMapper.readTree(raw);
            if (root == null || root.isNull()) {
                loaded = true;
                return;
            }

            List<SandboxProfile> parsed = new ArrayList<>();
            if (root.isArray()) {
                for (JsonNode item : root) {
                    SandboxProfile p = yamlMapper.treeToValue(item, SandboxProfile.class);
                    if (p != null) {
                        parsed.add(p);
                    }
                }
            } else {
                SandboxesDocument doc = yamlMapper.treeToValue(root, SandboxesDocument.class);
                if (doc != null) {
                    if (doc.activeSandbox != null && !doc.activeSandbox.isBlank()) {
                        try {
                            this.savedActiveSandboxId = SandboxProfile.validateId(doc.activeSandbox);
                        } catch (IllegalArgumentException ignored) {}
                    }
                    if (doc.sandboxes != null) {
                        parsed.addAll(doc.sandboxes);
                    }
                }
            }

            for (SandboxProfile p : parsed) {
                if (p != null && p.getId() != null && !p.getId().isBlank()) {
                    try {
                        String validId = SandboxProfile.validateId(p.getId());
                        p.setId(validId);
                        profiles.put(validId, p);
                    } catch (IllegalArgumentException e) {
                        logger.warn("Skipping invalid sandbox profile ID '{}': {}", p.getId(), e.getMessage());
                    }
                }
            }
            loaded = true;
        } catch (Exception e) {
            logger.warn("Failed to load sandboxes.yaml from {}: {}", yamlPath, e.getMessage());
            loaded = true;
        }
    }

    private synchronized void ensureLoaded() {
        if (!loaded) {
            load();
        }
    }

    /**
     * Atomically serializes and writes profiles to {@code sandboxes.yaml} after passing the secret-hygiene guard.
     */
    public synchronized void save() throws IOException {
        SandboxesDocument doc = new SandboxesDocument();
        doc.version = 1;
        doc.activeSandbox = savedActiveSandboxId != null && !savedActiveSandboxId.isBlank()
                ? savedActiveSandboxId : "default";
        doc.sandboxes = new ArrayList<>();
        for (SandboxProfile p : profiles.values()) {
            doc.sandboxes.add(p.copy());
        }

        String yaml = yamlMapper.writeValueAsString(doc);
        assertNoPlaintextSecrets(yaml);

        Path parent = yamlPath.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }

        Path tmpFile = (parent != null ? parent : Path.of("."))
                .resolve(yamlPath.getFileName().toString() + "." + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
        try {
            Files.writeString(tmpFile, yaml, StandardCharsets.UTF_8);
            try {
                Files.move(tmpFile, yamlPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile, yamlPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmpFile);
            } catch (IOException ignored) {}
            throw e;
        }
    }

    /**
     * Explicit secret-hygiene guard ensuring serialized YAML never leaks raw secrets or PEM private keys.
     */
    public static void assertNoPlaintextSecrets(String yamlContent) {
        if (yamlContent == null || yamlContent.isEmpty()) {
            return;
        }
        if (PEM_PRIVATE_KEY_PATTERN.matcher(yamlContent).find()) {
            throw new SecurityException("Secret-hygiene violation: refusing to write PEM private key content into sandboxes.yaml");
        }
        if (FORBIDDEN_SECRET_YAML_KEY_PATTERN.matcher(yamlContent).find()) {
            throw new SecurityException("Secret-hygiene violation: refusing to write plaintext secret fields into sandboxes.yaml");
        }
    }

    /**
     * Returns all saved profiles plus the built-in {@code "local"} profile if not explicitly customized.
     */
    public synchronized List<SandboxProfile> listProfiles() {
        ensureLoaded();
        List<SandboxProfile> result = new ArrayList<>();
        boolean hasLocal = false;
        for (SandboxProfile p : profiles.values()) {
            result.add(p.copy());
            if ("local".equalsIgnoreCase(p.getId())) {
                hasLocal = true;
            }
        }
        if (!hasLocal) {
            result.add(SandboxProfile.builtInLocal());
        }
        return result;
    }

    /**
     * Returns a profile by ID (always providing built-in {@code "local"} if not customized).
     */
    public synchronized Optional<SandboxProfile> getProfile(String id) {
        ensureLoaded();
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String key = id.trim();
        SandboxProfile p = profiles.get(key);
        if (p != null) {
            return Optional.of(p.copy());
        }
        if ("local".equalsIgnoreCase(key)) {
            return Optional.of(SandboxProfile.builtInLocal());
        }
        return Optional.empty();
    }

    /**
     * Returns all profiles containing the specified tag (case-insensitive).
     */
    public synchronized List<SandboxProfile> findByTag(String tag) {
        ensureLoaded();
        if (tag == null || tag.isBlank()) {
            return Collections.emptyList();
        }
        List<SandboxProfile> matches = new ArrayList<>();
        for (SandboxProfile p : listProfiles()) {
            if (p.hasTag(tag)) {
                matches.add(p);
            }
        }
        return matches;
    }

    /**
     * Inserts or updates a sandbox profile in {@code sandboxes.yaml} and optionally encrypts secrets
     * into {@link CentralMemory#saveSandboxSecrets(String, SandboxSecretBundle)}.
     */
    public synchronized SandboxProfile upsertProfile(SandboxProfile profile, SandboxSecretBundle optionalSecrets) throws IOException {
        ensureLoaded();
        Objects.requireNonNull(profile, "profile must not be null");
        String validId = SandboxProfile.validateId(profile.getId());
        SandboxProfile copy = profile.copy();
        copy.setId(validId);

        CentralMemory cm = resolveCentralMemory();
        if (optionalSecrets != null && !optionalSecrets.isEmpty()) {
            if (copy.getSecretRef().isBlank()) {
                copy.setSecretRef("vault:" + validId);
            }
            if (cm != null) {
                SandboxSecretBundle existing = cm.getSandboxSecrets(validId);
                SandboxSecretBundle merged = existing != null ? existing.mergeWith(optionalSecrets) : optionalSecrets;
                cm.saveSandboxSecrets(validId, merged);
            }
        }

        profiles.put(validId, copy);
        save();
        return copy.copy();
    }

    /**
     * Removes a sandbox profile from {@code sandboxes.yaml} and purges its encrypted secrets from {@code sandbox_vault}.
     * The built-in {@code "local"} sandbox cannot be permanently removed (returns {@code false} if no custom override existed).
     */
    public synchronized boolean removeProfile(String id) throws IOException {
        ensureLoaded();
        if (id == null || id.isBlank()) {
            return false;
        }
        String key = id.trim();
        if ("local".equalsIgnoreCase(key) && !profiles.containsKey(key)) {
            return false;
        }
        SandboxProfile removed = profiles.remove(key);
        if (removed == null) {
            return false;
        }
        save();
        CentralMemory cm = resolveCentralMemory();
        if (cm != null) {
            cm.deleteSandboxSecrets(key);
        }
        return true;
    }

    /**
     * Idempotently migrates the legacy single-host {@link SshSandboxConfig} from {@link CentralMemory}
     * into {@code sandboxes.yaml} + {@code sandbox_vault} if it does not already exist in the registry.
     *
     * @return {@code true} if a legacy entry was migrated, {@code false} if nothing needed migration.
     */
    public synchronized boolean migrateLegacyDefault(CentralMemory cm) {
        ensureLoaded();
        CentralMemory targetCm = cm != null ? cm : resolveCentralMemory();
        if (targetCm == null) {
            return false;
        }
        this.centralMemory = targetCm;

        SshSandboxConfig legacy;
        try {
            legacy = targetCm.getSshSandboxConfig();
        } catch (Exception e) {
            logger.warn("Legacy SSH sandbox migration skipped: {}", e.getMessage());
            return false;
        }

        if (legacy == null || !legacy.isValid()) {
            return false;
        }

        String targetId = SandboxProfile.sanitizeId(legacy.getAlias());
        if (profiles.containsKey(targetId)) {
            return false; // Already migrated or user-defined — idempotent!
        }

        SandboxProfile profile = new SandboxProfile(targetId, SandboxType.SSH_VM);
        profile.setName("default".equals(targetId) ? "Default SSH Sandbox" : targetId);
        profile.setHost(legacy.getHost());
        profile.setPort(legacy.getPort());
        profile.setUsername(legacy.getUsername());
        profile.setAuthType(legacy.getAuthType());
        profile.setPrivateKeyPath(legacy.getPrivateKeyPath());
        profile.setAutoConnect(legacy.isAutoConnect());
        profile.setTags(List.of("legacy-migrated"));
        profile.setNotes("Migrated from legacy ssh_sandbox_config");

        SandboxSecretBundle secrets = new SandboxSecretBundle(
                legacy.getPassword(),
                legacy.getPassphrase(),
                legacy.getPrivateKeyContent()
        );
        if (!secrets.isEmpty()) {
            profile.setSecretRef("vault:" + targetId);
        }

        try {
            upsertProfile(profile, secrets.isEmpty() ? null : secrets);
            return true;
        } catch (IOException e) {
            logger.warn("Failed to migrate legacy SSH sandbox '{}': {}", targetId, e.getMessage());
            return false;
        }
    }
}
