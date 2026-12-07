package com.example.mockplatform.service;

import com.example.mockplatform.entity.AppUser;
import com.example.mockplatform.repository.AppUserRepository;
import com.example.mockplatform.security.AuthMode;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;

/**
 * Persistent account store and first-login password policy.
 *
 * <p>Local single-user mode does not create any account. Authentication mode creates the admin
 * once from MOCK_ADMIN_USER / MOCK_ADMIN_PASSWORD, or from a generated temporary password that
 * must be changed on first login. Existing rows are never overwritten on restart.</p>
 */
@Slf4j
@Service
public class AccountService implements UserDetailsService {

    private static final String DEFAULT_ADMIN_PASSWORD = "admin123";
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final SecureRandom TEMP_PASSWORD_RANDOM = new SecureRandom();
    private static final char[] TEMP_PASSWORD_ALPHABET =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789".toCharArray();

    private final AppUserRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final AuthMode authMode;
    private final String adminUser;
    private final String adminPassword;
    private final String secondaryUser;
    private final String secondaryPassword;
    private final boolean skipPasswordChange;

    public AccountService(AppUserRepository repository,
                          PasswordEncoder passwordEncoder,
                          AuthMode authMode,
                          @Value("${MOCK_ADMIN_USER:admin}") String adminUser,
                          @Value("${MOCK_ADMIN_PASSWORD:}") String adminPassword,
                          @Value("${MOCK_USER_USER:}") String secondaryUser,
                          @Value("${MOCK_USER_PASSWORD:}") String secondaryPassword,
                          @Value("${mock.skip-password-change:false}") boolean skipPasswordChange) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.authMode = authMode;
        this.adminUser = adminUser;
        this.adminPassword = adminPassword;
        this.secondaryUser = secondaryUser;
        this.secondaryPassword = secondaryPassword;
        this.skipPasswordChange = skipPasswordChange;
    }

    @PostConstruct
    void initialize() {
        if (authMode.isLocalMode()) {
            log.info("Local single-user mode: no account is seeded; requests run as '{}' ({}). "
                            + "Set MOCK_ADMIN_PASSWORD or bind a non-loopback address to enable login.",
                    AuthMode.LOCAL_USERNAME, AuthMode.LOCAL_DISPLAY_NAME);
            return;
        }

        if (repository.findByUsername(adminUser).isEmpty()) {
            String configuredPassword = adminPassword == null ? "" : adminPassword;
            boolean temporaryPassword = configuredPassword.isBlank();
            String initialPassword = temporaryPassword ? generateTemporaryPassword() : configuredPassword;
            boolean mustChange = temporaryPassword || DEFAULT_ADMIN_PASSWORD.equals(initialPassword);

            AppUser admin = new AppUser();
            admin.setUsername(adminUser);
            admin.setPasswordHash(passwordEncoder.encode(initialPassword));
            admin.setMustChangePassword(mustChange);
            admin.setRole("ADMIN");
            repository.save(admin);

            if (temporaryPassword) {
                log.warn("Authentication enabled without MOCK_ADMIN_PASSWORD. Temporary password for '{}': {} "
                                + "(must be changed on first login; it is never stored in clear text)",
                        adminUser, initialPassword);
            } else if (mustChange) {
                log.warn("MOCK_ADMIN_PASSWORD is the default 'admin123'. Account '{}' must change it on first login.",
                        adminUser);
            } else {
                log.info("Persistent admin account '{}' created from MOCK_ADMIN_PASSWORD.", adminUser);
            }
        }
        if (!secondaryUser.isBlank() && !secondaryPassword.isBlank()
                && repository.findByUsername(secondaryUser).isEmpty()) {
            AppUser user = new AppUser();
            user.setUsername(secondaryUser);
            user.setPasswordHash(passwordEncoder.encode(secondaryPassword));
            user.setMustChangePassword(false);
            user.setRole("USER");
            repository.save(user);
            log.info("Secondary local account '{}' created (role USER)", secondaryUser);
        }
        if (skipPasswordChange) {
            log.warn("MOCK_SKIP_PASSWORD_CHANGE=true: the forced password change gate is disabled. "
                    + "Use this only for temporary verification instances.");
        }
    }

    private String generateTemporaryPassword() {
        StringBuilder builder = new StringBuilder(16);
        for (int i = 0; i < 16; i++) {
            builder.append(TEMP_PASSWORD_ALPHABET[TEMP_PASSWORD_RANDOM.nextInt(TEMP_PASSWORD_ALPHABET.length)]);
        }
        return builder.toString();
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        AppUser user = repository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("Unknown user"));
        User.UserBuilder builder = User.withUsername(user.getUsername())
                .password(user.getPasswordHash())
                .roles(user.getRole());
        if (!user.isEnabled()) {
            builder.disabled(true);
        }
        return builder.build();
    }

    public boolean isSkipPasswordChange() {
        return skipPasswordChange;
    }

    /**
     * Effective flag for the current runtime. MOCK_SKIP_PASSWORD_CHANGE=true disables the
     * gate for temporary test instances without mutating stored account state.
     */
    public boolean mustChangePassword(String username) {
        if (skipPasswordChange) {
            return false;
        }
        return repository.findByUsername(username)
                .map(AppUser::isMustChangePassword)
                .orElse(false);
    }

    @Transactional
    public void changePassword(String username, String oldPassword, String newPassword) {
        AppUser user = repository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("Current password is incorrect"));
        if (oldPassword == null || !passwordEncoder.matches(oldPassword, user.getPasswordHash())) {
            throw new IllegalArgumentException("Current password is incorrect");
        }
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("New password must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }
        if (DEFAULT_ADMIN_PASSWORD.equals(newPassword)) {
            throw new IllegalArgumentException("New password must not be the default password 'admin123'");
        }
        if (newPassword.equals(oldPassword)) {
            throw new IllegalArgumentException("New password must differ from the current password");
        }
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setMustChangePassword(false);
        repository.save(user);
        log.info("Password changed for account '{}'", username);
    }
}
