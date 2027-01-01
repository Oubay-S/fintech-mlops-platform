package com.fintech.auth.service;

import com.fintech.auth.domain.*;
import com.fintech.auth.dto.*;
import com.fintech.auth.repository.*;
import com.fintech.auth.security.JwtService;
import com.fintech.auth.security.PasswordConfig;
import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final LoginAttemptRepository loginAttemptRepository;
    private final LoginAttemptService loginAttemptService;
    private final ServiceClientRepository serviceClientRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final OutboxService outboxService;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate readOnlyTxTemplate;

    @Value("${app.security.lockout.max-failed-attempts:5}")
    private int maxFailedAttempts = 5;

    @Value("${app.security.lockout.window-minutes:15}")
    private int lockoutWindowMinutes = 15;

    @Value("${app.jwt.refresh-token-ttl-seconds:604800}") // 7 days
    private long refreshTokenTtlSeconds = 604800;

    public AuthService(
            UserRepository userRepository,
            RefreshTokenRepository refreshTokenRepository,
            LoginAttemptRepository loginAttemptRepository,
            LoginAttemptService loginAttemptService,
            ServiceClientRepository serviceClientRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            OutboxService outboxService
    ) {
        this(
                userRepository,
                refreshTokenRepository,
                loginAttemptRepository,
                loginAttemptService,
                serviceClientRepository,
                passwordEncoder,
                jwtService,
                outboxService,
                null
        );
    }

    @Autowired
    public AuthService(
            UserRepository userRepository,
            RefreshTokenRepository refreshTokenRepository,
            LoginAttemptRepository loginAttemptRepository,
            LoginAttemptService loginAttemptService,
            ServiceClientRepository serviceClientRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            OutboxService outboxService,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.loginAttemptRepository = loginAttemptRepository;
        this.loginAttemptService = loginAttemptService;
        this.serviceClientRepository = serviceClientRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.outboxService = outboxService;
        PlatformTransactionManager txManager = transactionManagerProvider != null
                ? transactionManagerProvider.getIfAvailable()
                : null;
        if (txManager != null) {
            this.txTemplate = new TransactionTemplate(txManager);
            this.readOnlyTxTemplate = new TransactionTemplate(txManager);
            this.readOnlyTxTemplate.setReadOnly(true);
        } else {
            this.txTemplate = null;
            this.readOnlyTxTemplate = null;
        }
    }

    /**
     * Customer registration.
     * Hashes the password with BCrypt strictly OUTSIDE any database transaction so
     * CPU-bound hashing never holds a HikariCP connection under burst traffic.
     */
    public User registerCustomer(RegisterRequest request) {
        String displayName = (request.displayName() != null && !request.displayName().isBlank())
                ? request.displayName()
                : request.username();
        return createUserWithOutbox(
                request.email(),
                request.username(),
                request.phone(),
                request.password(),
                Role.CUSTOMER,
                request.accountKind(),
                displayName,
                null,
                "CUSTOMER"
        );
    }

    /**
     * Admin staff provisioning (ANALYST, ADMIN, AGENT).
     * Hashes the password with BCrypt strictly OUTSIDE any database transaction.
     */
    public User createStaffOrAgentUser(AdminCreateUserRequest request, UUID adminActorId) {
        if (request.role() != Role.AGENT && request.role() != Role.ANALYST && request.role() != Role.ADMIN) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Staff provisioning only allows AGENT, ANALYST, or ADMIN roles");
        }
        String displayName = (request.displayName() != null && !request.displayName().isBlank())
                ? request.displayName()
                : request.username();
        return createUserWithOutbox(
                request.email(),
                request.username(),
                request.phone(),
                request.password(),
                request.role(),
                request.accountKind(),
                displayName,
                adminActorId,
                "ADMIN"
        );
    }

    private User createUserWithOutbox(
            String email,
            String username,
            String phone,
            String rawPassword,
            Role role,
            AccountKind accountKind,
            String displayName,
            UUID actorId,
            String actorRole
    ) {
        // Fast pre-check avoids wasting BCrypt CPU on obviously duplicate registrations.
        inReadOnlyTx(() -> {
            assertUniqueIdentity(email, username, phone);
            return null;
        });

        // CPU-intensive BCrypt hashing runs with ZERO database connection held.
        String hashedPassword = passwordEncoder.encode(rawPassword);

        // Short atomic write transaction: re-verify uniqueness, insert User, and enqueue Outbox event.
        return inWriteTx(() -> {
            assertUniqueIdentity(email, username, phone);

            UUID userId = UUID.randomUUID();
            User user = new User(
                    userId,
                    email,
                    username,
                    phone,
                    hashedPassword,
                    role,
                    accountKind
            );
            user = userRepository.save(user);

            UserRegisteredEvent eventData = new UserRegisteredEvent(
                    user.getId(),
                    user.getEmail(),
                    user.getUsername(),
                    user.getPhone(),
                    user.getRole(),
                    user.getAccountKind(),
                    displayName,
                    Instant.now()
            );

            UUID effectiveActorId = actorId != null ? actorId : user.getId();
            EventEnvelope<UserRegisteredEvent> envelope = new EventEnvelope<>(
                    UUID.randomUUID(),
                    "auth.user.registered",
                    Instant.now(),
                    CorrelationContext.getCorrelationId(),
                    new EventEnvelope.Actor(effectiveActorId, actorRole),
                    new EventEnvelope.Resource("USER", user.getId()),
                    eventData
            );

            outboxService.enqueue(envelope);
            if ("ADMIN".equals(actorRole)) {
                log.info("Admin created staff/agent user {} with role {}", user.getId(), user.getRole());
            } else {
                log.info("Registered customer {} with username {}", user.getId(), user.getUsername());
            }
            return user;
        });
    }

    private void assertUniqueIdentity(String email, String username, String phone) {
        if (userRepository.existsByEmail(email)) {
            throw new BusinessException(ErrorCode.EMAIL_ALREADY_EXISTS, "Email is already registered: " + email);
        }
        if (userRepository.existsByUsername(username)) {
            throw new BusinessException(ErrorCode.USERNAME_TAKEN, "Username is already taken: " + username);
        }
        if (userRepository.existsByPhone(phone)) {
            throw new BusinessException(ErrorCode.PHONE_ALREADY_EXISTS, "Phone number is already registered: " + phone);
        }
    }

    /**
     * Login with lockout check (5 failures within 15 mins for identifier + IP -> 429).
     * Runs BCrypt verification strictly OUTSIDE any database transaction and avoids
     * holding a second HikariCP connection when LoginAttemptService opens REQUIRES_NEW.
     */
    public LoginResult login(LoginRequest request, String ipAddress, String deviceInfo) {
        String identifier = request.identifier().trim();
        Instant windowStart = Instant.now().minus(lockoutWindowMinutes, ChronoUnit.MINUTES);

        Optional<User> userOpt = inReadOnlyTx(() -> {
            long failedAttempts = loginAttemptRepository.countFailedAttemptsSince(identifier, ipAddress, windowStart);
            if (failedAttempts >= maxFailedAttempts) {
                log.warn("Login rejected for identifier {} from IP {}: account locked due to {} recent failures",
                        identifier, ipAddress, failedAttempts);
                throw new BusinessException(ErrorCode.ACCOUNT_LOCKED, "Too many failed login attempts. Please try again later.");
            }
            return findByIdentifier(identifier);
        });

        // CPU-intensive BCrypt check runs with ZERO database connection held.
        if (userOpt.isEmpty() || !passwordEncoder.matches(request.password(), userOpt.get().getPasswordHash())) {
            loginAttemptService.recordAttempt(identifier, ipAddress, false, "INVALID_CREDENTIALS");
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS, "Invalid identifier or password");
        }

        User user = userOpt.get();
        if (!user.isEnabled()) {
            loginAttemptService.recordAttempt(identifier, ipAddress, false, "ACCOUNT_DISABLED");
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Account is disabled");
        }

        loginAttemptService.recordAttempt(identifier, ipAddress, true, null);

        // Short write transaction strictly for persisting the new refresh token.
        return inWriteTx(() -> {
            List<String> roles = List.of(user.getRole().name());
            String accessToken = jwtService.issueAccessToken(user.getId(), roles);

            String rawRefreshToken = generateSecureOpaqueToken();
            String tokenHash = PasswordConfig.sha256Hex(rawRefreshToken);

            RefreshToken refreshToken = new RefreshToken(
                    UUID.randomUUID(),
                    user,
                    tokenHash,
                    deviceInfo,
                    ipAddress,
                    Instant.now().plusSeconds(refreshTokenTtlSeconds)
            );
            refreshTokenRepository.save(refreshToken);

            AuthResponse authResponse = AuthResponse.of(
                    accessToken,
                    jwtService.getAccessTokenTtlSeconds(),
                    user.getId(),
                    user.getUsername(),
                    roles
            );

            return new LoginResult(authResponse, rawRefreshToken);
        });
    }

    /**
     * Rotating refresh token with reuse detection.
     * Rollback is disabled for BusinessException so that token revocation commits
     * immediately upon reuse detection, avoiding cross-transaction deadlocks.
     */
    @Transactional(noRollbackFor = BusinessException.class)
    public LoginResult refreshToken(String rawRefreshToken, String ipAddress, String deviceInfo) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Refresh token is missing");
        }

        String tokenHash = PasswordConfig.sha256Hex(rawRefreshToken);
        Optional<RefreshToken> tokenOpt = refreshTokenRepository.findByTokenHash(tokenHash);

        if (tokenOpt.isEmpty()) {
            log.warn("Unknown refresh token presented from IP {}", ipAddress);
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid refresh token");
        }

        RefreshToken token = tokenOpt.get();

        // Reuse detection: If previously replaced or revoked, revoke entire user chain!
        // Because noRollbackFor = BusinessException.class, this update commits even though an exception is thrown.
        if (token.getReplacedBy() != null || token.isRevoked()) {
            log.error("ALERT: Reuse of revoked/replaced refresh token detected for user {}! Revoking all sessions.", token.getUser().getId());
            refreshTokenRepository.revokeAllForUser(token.getUser(), Instant.now());
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Token reuse detected. Session terminated.");
        }

        if (token.isExpired()) {
            token.setRevokedAt(Instant.now());
            refreshTokenRepository.save(token);
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Refresh token has expired");
        }

        User user = token.getUser();
        if (!user.isEnabled()) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Account is disabled");
        }

        // Issue new access token and new rotated refresh token
        String newAccessToken = jwtService.issueAccessToken(user.getId(), List.of(user.getRole().name()));
        String newRawRefreshToken = generateSecureOpaqueToken();
        String newTokenHash = PasswordConfig.sha256Hex(newRawRefreshToken);

        UUID newRefreshTokenId = UUID.randomUUID();
        RefreshToken newRefreshToken = new RefreshToken(
                newRefreshTokenId,
                user,
                newTokenHash,
                deviceInfo,
                ipAddress,
                Instant.now().plusSeconds(refreshTokenTtlSeconds)
        );

        // Mark current token replaced
        token.setReplacedBy(newRefreshTokenId);
        token.setRevokedAt(Instant.now());

        refreshTokenRepository.save(token);
        refreshTokenRepository.save(newRefreshToken);

        AuthResponse authResponse = AuthResponse.of(
                newAccessToken,
                jwtService.getAccessTokenTtlSeconds(),
                user.getId(),
                user.getUsername(),
                List.of(user.getRole().name())
        );

        return new LoginResult(authResponse, newRawRefreshToken);
    }

    /**
     * Revoke refresh token on logout.
     */
    @Transactional
    public void logout(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return;
        }
        String tokenHash = PasswordConfig.sha256Hex(rawRefreshToken);
        refreshTokenRepository.findByTokenHash(tokenHash).ifPresent(token -> {
            token.setRevokedAt(Instant.now());
            refreshTokenRepository.save(token);
        });
    }

    /**
     * Machine-to-machine service token generation.
     * The SERVICE role is always hardcoded regardless of what the DB row stores,
     * preventing a misconfigured client row from producing an elevated token.
     */
    @Transactional(readOnly = true)
    public ServiceTokenResponse issueServiceToken(ServiceTokenRequest request) {
        ServiceClient client = serviceClientRepository.findById(request.clientId())
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid client credentials"));

        String hash = PasswordConfig.sha256Hex(request.clientSecret());
        if (!MessageDigest.isEqual(
                client.getSecretHash().getBytes(StandardCharsets.UTF_8),
                hash.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid client credentials");
        }

        // Guard: reject DB rows that are misconfigured with a non-SERVICE role
        if (!"SERVICE".equals(client.getRole())) {
            log.error("Service client {} has unexpected role '{}' in DB; rejecting token issuance.",
                    client.getClientId(), client.getRole());
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid client credentials");
        }

        // Always issue SERVICE role — never copy the DB column into the token to prevent elevation
        String token = jwtService.issueServiceToken(client.getClientId(), "SERVICE");
        return ServiceTokenResponse.of(token, 300);
    }

    /**
     * Updates user enabled flag based on customer account status changes.
     * When an account is BLOCKED or SUSPENDED, enabled is set to false and all active sessions are revoked.
     * When ACTIVE, enabled is restored to true.
     */
    @Transactional
    public void handleAccountStatusChanged(UUID userId, String newStatus, String reason) {
        Optional<User> userOpt = userRepository.findById(userId);
        if (userOpt.isEmpty()) {
            log.warn("AccountStatusChanged event received for unknown user ID: {}", userId);
            return;
        }

        User user = userOpt.get();
        boolean shouldEnable = "ACTIVE".equalsIgnoreCase(newStatus);
        user.setEnabled(shouldEnable);
        userRepository.save(user);

        if (!shouldEnable) {
            log.info("User {} disabled due to status change to {} (reason: {}). Revoking all active refresh tokens.",
                    userId, newStatus, reason);
            refreshTokenRepository.revokeAllForUser(user, Instant.now());
        } else {
            log.info("User {} re-enabled due to status change to {}", userId, newStatus);
        }
    }

    private <T> T inReadOnlyTx(java.util.function.Supplier<T> action) {
        return readOnlyTxTemplate != null ? readOnlyTxTemplate.execute(status -> action.get()) : action.get();
    }

    private <T> T inWriteTx(java.util.function.Supplier<T> action) {
        return txTemplate != null ? txTemplate.execute(status -> action.get()) : action.get();
    }

    private Optional<User> findByIdentifier(String identifier) {
        Optional<User> byEmail = userRepository.findByEmail(identifier);
        if (byEmail.isPresent()) return byEmail;

        Optional<User> byUsername = userRepository.findByUsername(identifier);
        if (byUsername.isPresent()) return byUsername;

        return userRepository.findByPhone(identifier);
    }

    private String generateSecureOpaqueToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}

