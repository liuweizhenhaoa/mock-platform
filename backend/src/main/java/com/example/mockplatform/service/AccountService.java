package com.example.mockplatform.service;

import com.example.mockplatform.entity.AppUser;
import com.example.mockplatform.repository.AppUserRepository;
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

/**
 * Persistent account store and first-login password policy.
 *
 * <p>The admin account is created once from MOCK_ADMIN_USER / MOCK_ADMIN_PASSWORD and
 * starts with mustChangePassword=true. Existing rows are never overwritten on restart,
 * so changing the environment password later does not silently reset an account.</p>
 */
@Slf4j
@Service
public class AccountService implements UserDetailsService {

    private static final String DEFAULT_ADMIN_PASSWORD = "admin123";
    private static final int MIN_PASSWORD_LENGTH = 8;

    private final AppUserRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final String adminUser;
    private final String adminPassword;
    private final String secondaryUser;
    private final String secondaryPassword;
    private final boolean skipPasswordChange;

    public AccountService(AppUserRepository repository,
                          PasswordEncoder passwordEncoder,
                          @Value("${MOCK_ADMIN_USER:admin}") String adminUser,
                          @Value("${MOCK_ADMIN_PASSWORD:admin123}") String adminPassword,
                          @Value("${MOCK_USER_USER:}") String secondaryUser,
                          @Value("${MOCK_USER_PASSWORD:}") String secondaryPassword,
                          @Value("${mock.skip-password-change:false}") boolean skipPasswordChange) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.adminUser = adminUser;
        this.adminPassword = adminPassword;
        this.secondaryUser = secondaryUser;
        this.secondaryPassword = secondaryPassword;
        this.skipPasswordChange = skipPasswordChange;
    }

    @PostConstruct
    void initialize() {
        if (repository.findByUsername(adminUser).isEmpty()) {
            AppUser admin = new AppUser();
            admin.setUsername(adminUser);
            admin.setPasswordHash(passwordEncoder.encode(adminPassword));
            admin.setMustChangePassword(true);
            admin.setRole("ADMIN");
            repository.save(admin);
            log.info("Persistent admin account '{}' created; password change is required on first login", adminUser);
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
        if (DEFAULT_ADMIN_PASSWORD.equals(adminPassword)) {
            log.warn("MOCK_ADMIN_PASSWORD is using the default value 'admin123'. "
                    + "The account must change it on first login; set MOCK_ADMIN_PASSWORD before sharing the machine.");
        }
        if (skipPasswordChange) {
            log.warn("MOCK_SKIP_PASSWORD_CHANGE=true: the forced password change gate is disabled. "
                    + "Use this only for temporary verification instances.");
        }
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
