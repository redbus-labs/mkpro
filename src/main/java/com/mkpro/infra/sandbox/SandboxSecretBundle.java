package com.mkpro.infra.sandbox;

import java.io.Serializable;

/**
 * Immutable secret bundle stored exclusively in the AES-GCM encrypted {@code sandbox_vault}
 * inside {@link com.mkpro.CentralMemory}. NEVER persisted in {@code sandboxes.yaml}.
 *
 * <p>{@link #toString()} is guaranteed to NEVER print raw secret values.
 */
public record SandboxSecretBundle(
        String password,
        String passphrase,
        String privateKeyContent
) implements Serializable {

    private static final long serialVersionUID = 1L;

    public SandboxSecretBundle {
        password = password != null ? password : "";
        passphrase = passphrase != null ? passphrase : "";
        privateKeyContent = privateKeyContent != null ? privateKeyContent : "";
    }

    public static SandboxSecretBundle empty() {
        return new SandboxSecretBundle("", "", "");
    }

    public static SandboxSecretBundle ofPassword(String password) {
        return new SandboxSecretBundle(password, "", "");
    }

    public String getPassword() {
        return password;
    }

    public String getPassphrase() {
        return passphrase;
    }

    public String getPrivateKeyContent() {
        return privateKeyContent;
    }

    public boolean hasPassword() {
        return password != null && !password.isBlank();
    }

    public boolean hasPassphrase() {
        return passphrase != null && !passphrase.isBlank();
    }

    public boolean hasPrivateKeyContent() {
        return privateKeyContent != null && !privateKeyContent.isBlank();
    }

    public boolean isEmpty() {
        return !hasPassword() && !hasPassphrase() && !hasPrivateKeyContent();
    }

    /**
     * Merges non-blank fields from {@code incoming} onto this bundle (preserving existing secrets when omitted).
     */
    public SandboxSecretBundle mergeWith(SandboxSecretBundle incoming) {
        if (incoming == null) {
            return this;
        }
        String mergedPassword = incoming.hasPassword() ? incoming.password : this.password;
        String mergedPassphrase = incoming.hasPassphrase() ? incoming.passphrase : this.passphrase;
        String mergedKeyContent = incoming.hasPrivateKeyContent() ? incoming.privateKeyContent : this.privateKeyContent;
        return new SandboxSecretBundle(mergedPassword, mergedPassphrase, mergedKeyContent);
    }

    @Override
    public String toString() {
        return "SandboxSecretBundle{" +
                "hasPassword=" + hasPassword() +
                ", hasPassphrase=" + hasPassphrase() +
                ", hasPrivateKeyContent=" + hasPrivateKeyContent() +
                '}';
    }
}
