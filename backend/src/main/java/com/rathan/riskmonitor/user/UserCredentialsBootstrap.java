package com.rathan.riskmonitor.user;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Replaces the publicly documented demo passwords seeded by V3__seed_users.sql with secrets
 * injected at deploy time (Secrets Manager on ECS). Runs before the application reports ready,
 * is idempotent (only re-hashes when the secret changed, so rotation is a redeploy), and with
 * {@code app.security.require-custom-passwords=true} refuses to start without them.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class UserCredentialsBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(UserCredentialsBootstrap.class);
    static final int MIN_PASSWORD_LENGTH = 12;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final Map<String, String> configured = new LinkedHashMap<>();
    private final boolean requireCustomPasswords;

    public UserCredentialsBootstrap(UserRepository userRepository,
                                    PasswordEncoder passwordEncoder,
                                    @Value("${app.security.analyst-password:}") String analystPassword,
                                    @Value("${app.security.manager-password:}") String managerPassword,
                                    @Value("${app.security.require-custom-passwords:false}") boolean requireCustomPasswords) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.configured.put("analyst1", analystPassword);
        this.configured.put("manager1", managerPassword);
        this.requireCustomPasswords = requireCustomPasswords;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        for (Map.Entry<String, String> entry : configured.entrySet()) {
            String username = entry.getKey();
            String password = entry.getValue();
            if (password == null || password.isBlank()) {
                if (requireCustomPasswords) {
                    throw new IllegalStateException("No password configured for " + username
                            + "; refusing to start with the public demo credentials");
                }
                continue;
            }
            if (password.length() < MIN_PASSWORD_LENGTH) {
                throw new IllegalStateException("Configured password for " + username + " is shorter than "
                        + MIN_PASSWORD_LENGTH + " characters");
            }
            userRepository.findByUsername(username).ifPresentOrElse(user -> {
                if (!passwordEncoder.matches(password, user.getPasswordHash())) {
                    user.setPasswordHash(passwordEncoder.encode(password));
                    userRepository.save(user);
                    log.info("Applied configured credentials for user {}", username);
                }
            }, () -> log.warn("Seed user {} not found; skipping credential bootstrap", username));
        }
    }
}
