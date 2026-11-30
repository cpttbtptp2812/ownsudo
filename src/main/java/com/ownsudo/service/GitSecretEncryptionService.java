package com.ownsudo.service;

import com.ownsudo.entity.GitRepositoryEntity;
import com.ownsudo.repository.GitRepositoryEntityRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

@Component
public class GitSecretEncryptionService implements ApplicationRunner {

    private static final String PREFIX = "enc:v1:";
    private static final int IV_LENGTH = 12;
    private static final int TAG_LENGTH_BITS = 128;

    private final GitRepositoryEntityRepository repository;
    private final String encodedKey;
    private final SecureRandom secureRandom = new SecureRandom();

    public GitSecretEncryptionService(
            GitRepositoryEntityRepository repository,
            @Value("${ownagent.git.secret-encryption-key:}") String encodedKey
    ) {
        this.repository = repository;
        this.encodedKey = encodedKey == null ? "" : encodedKey.trim();
    }

    public boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    public String encrypt(String value) {
        if (value == null || value.isBlank()) return null;
        if (isEncrypted(value)) return value;
        try {
            byte[] iv = new byte[IV_LENGTH];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] ciphertext = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            ByteBuffer payload = ByteBuffer.allocate(iv.length + ciphertext.length);
            payload.put(iv);
            payload.put(ciphertext);
            return PREFIX + Base64.getEncoder().encodeToString(payload.array());
        } catch (Exception error) {
            throw new IllegalStateException("Unable to encrypt Git credential", error);
        }
    }

    public String decryptForUse(String value) {
        if (value == null || value.isBlank()) return "";
        if (!isEncrypted(value)) {
            // Plaintext is accepted only when it comes directly from the current request.
            return value;
        }
        try {
            byte[] payload = Base64.getDecoder().decode(value.substring(PREFIX.length()));
            if (payload.length <= IV_LENGTH) throw new IllegalArgumentException("Invalid encrypted Git credential");
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            byte[] iv = new byte[IV_LENGTH];
            buffer.get(iv);
            byte[] ciphertext = new byte[buffer.remaining()];
            buffer.get(ciphertext);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to decrypt stored Git credential; verify OWNAGENT_GIT_SECRET_ENCRYPTION_KEY", error);
        }
    }

    private SecretKeySpec key() {
        if (encodedKey.isBlank()) {
            throw new IllegalStateException("OWNAGENT_GIT_SECRET_ENCRYPTION_KEY is required when Git credentials are stored");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encodedKey);
        } catch (IllegalArgumentException error) {
            throw new IllegalStateException("OWNAGENT_GIT_SECRET_ENCRYPTION_KEY must be Base64-encoded 32-byte key material", error);
        }
        if (bytes.length != 32) {
            throw new IllegalStateException("OWNAGENT_GIT_SECRET_ENCRYPTION_KEY must decode to exactly 32 bytes");
        }
        return new SecretKeySpec(bytes, "AES");
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        List<GitRepositoryEntity> repositories = repository.findAll();
        boolean hasStoredCredentials = repositories.stream().anyMatch(item ->
                (item.getAccessToken() != null && !item.getAccessToken().isBlank())
                        || (item.getSshKey() != null && !item.getSshKey().isBlank()));
        if (!hasStoredCredentials) return;

        // Fail closed if existing credentials cannot be protected or decrypted.
        key();
        boolean changed = false;
        for (GitRepositoryEntity item : repositories) {
            if (item.getAccessToken() != null && !item.getAccessToken().isBlank() && !isEncrypted(item.getAccessToken())) {
                item.setAccessToken(encrypt(item.getAccessToken()));
                changed = true;
            }
            if (item.getSshKey() != null && !item.getSshKey().isBlank() && !isEncrypted(item.getSshKey())) {
                item.setSshKey(encrypt(item.getSshKey()));
                changed = true;
            }
        }
        if (changed) repository.saveAll(repositories);
    }
}
