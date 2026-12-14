package com.rathan.riskmonitor.user;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserCredentialsBootstrapTest {

    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private UserRepository repository;
    private User analyst;
    private User manager;

    @BeforeEach
    void setUp() {
        repository = mock(UserRepository.class);
        analyst = new User("analyst1", encoder.encode("Analyst123!"), Role.ROLE_ANALYST);
        manager = new User("manager1", encoder.encode("Manager123!"), Role.ROLE_MANAGER);
        when(repository.findByUsername("analyst1")).thenReturn(Optional.of(analyst));
        when(repository.findByUsername("manager1")).thenReturn(Optional.of(manager));
    }

    @Test
    @DisplayName("Replaces demo passwords with configured secrets")
    void appliesConfiguredPasswords() {
        new UserCredentialsBootstrap(repository, encoder, "analyst-secret-9f2k", "manager-secret-7x4q", true).run(null);

        assertThat(encoder.matches("analyst-secret-9f2k", analyst.getPasswordHash())).isTrue();
        assertThat(encoder.matches("manager-secret-7x4q", manager.getPasswordHash())).isTrue();
        assertThat(encoder.matches("Manager123!", manager.getPasswordHash())).isFalse();
        verify(repository).save(analyst);
        verify(repository).save(manager);
    }

    @Test
    @DisplayName("Is idempotent: an unchanged secret is not re-hashed on every restart")
    void skipsUnchangedPasswords() {
        analyst.setPasswordHash(encoder.encode("analyst-secret-9f2k"));
        manager.setPasswordHash(encoder.encode("manager-secret-7x4q"));

        new UserCredentialsBootstrap(repository, encoder, "analyst-secret-9f2k", "manager-secret-7x4q", true).run(null);

        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("Keeps demo credentials locally when nothing is configured")
    void localDevelopmentKeepsDemoUsers() {
        new UserCredentialsBootstrap(repository, encoder, "", "", false).run(null);
        verify(repository, never()).save(any());
        assertThat(encoder.matches("Analyst123!", analyst.getPasswordHash())).isTrue();
    }

    @Test
    @DisplayName("Production refuses to start without secrets or with weak ones")
    void productionGuards() {
        assertThatThrownBy(() -> new UserCredentialsBootstrap(repository, encoder, "analyst-secret-9f2k", "", true).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("manager1");
        assertThatThrownBy(() -> new UserCredentialsBootstrap(repository, encoder, "short", "manager-secret-7x4q", false).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("shorter than");
    }

    @Test
    @DisplayName("Skips seed users that do not exist")
    void missingUserIsSkipped() {
        when(repository.findByUsername("manager1")).thenReturn(Optional.empty());
        new UserCredentialsBootstrap(repository, encoder, "", "manager-secret-7x4q", false).run(null);
        verify(repository, never()).save(any());
    }
}
