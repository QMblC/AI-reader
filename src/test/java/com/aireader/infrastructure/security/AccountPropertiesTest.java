package com.aireader.infrastructure.security;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

class AccountPropertiesTest {
    @Test void guestOnlyDeploymentDoesNotRequireAdminCredentialsOrEncryptionKey() {
        assertThatCode(() -> properties(false, "", "", Duration.ofMinutes(15))).doesNotThrowAnyException();
    }

    @Test void enabledAccountsRequireProjectAnd256BitKeyAndShortAccessTtl() {
        assertThatThrownBy(() -> properties(true, "", "", Duration.ofMinutes(15))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(true, "demo-project", "YQ==", Duration.ofMinutes(15))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(true, "demo-project", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", Duration.ofMinutes(30)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> properties(true, "demo-project", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", Duration.ofMinutes(15)))
                .doesNotThrowAnyException();
    }

    private AccountProperties properties(boolean enabled, String project, String key, Duration ttl) {
        return new AccountProperties(enabled, project, "", key, ttl, Duration.ofDays(30), 30, 20, 3);
    }
}
