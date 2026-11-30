package com.ownsudo.service;

import com.ownsudo.repository.GitRepositoryEntityRepository;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class GitSecretEncryptionServiceTest {

    @Test
    void encryptsAndDecryptsGitCredentials() {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        GitSecretEncryptionService service = new GitSecretEncryptionService(
                mock(GitRepositoryEntityRepository.class), key
        );

        String encrypted = service.encrypt("github_pat_test_secret");

        assertNotEquals("github_pat_test_secret", encrypted);
        assertTrue(service.isEncrypted(encrypted));
        assertEquals("github_pat_test_secret", service.decryptForUse(encrypted));
    }

    @Test
    void refusesToEncryptWhenKeyIsNotConfigured() {
        GitSecretEncryptionService service = new GitSecretEncryptionService(
                mock(GitRepositoryEntityRepository.class), ""
        );

        assertThrows(IllegalStateException.class, () -> service.encrypt("secret"));
    }

    @Test
    void acceptsPlaintextOnlyForIncomingRequestValues() {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        GitSecretEncryptionService service = new GitSecretEncryptionService(
                mock(GitRepositoryEntityRepository.class), key
        );

        assertEquals("new-request-secret", service.decryptForUse("new-request-secret"));
    }
}
