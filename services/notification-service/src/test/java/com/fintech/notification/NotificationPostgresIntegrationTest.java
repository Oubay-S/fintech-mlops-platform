package com.fintech.notification;

import com.fintech.notification.domain.EmailLog;
import com.fintech.notification.domain.EmailStatus;
import com.fintech.notification.domain.Notification;
import com.fintech.notification.job.EmailRetryJob;
import com.fintech.notification.repository.EmailLogRepository;
import com.fintech.notification.repository.NotificationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@Testcontainers
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.schemas=notification",
        "spring.flyway.default-schema=notification",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "app.mail.enabled=true",
        "app.mail.from=no-reply@fintech.test",
        "app.notification.email-retry-ms=600000",
        "app.outbox.poller.fixed-delay-ms=600000"
})
class NotificationPostgresIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("fintech_notification_test")
            .withUsername("test_user")
            .withPassword("test_pass");

    @DynamicPropertySource
    static void configureDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=notification");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        public JwtDecoder jwtDecoder() {
            return mock(JwtDecoder.class);
        }
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private NotificationRepository notificationRepository;

    @Autowired
    private EmailLogRepository emailLogRepository;

    @Autowired
    private EmailRetryJob emailRetryJob;

    @MockitoBean
    private JavaMailSender mailSender;

    @BeforeEach
    void clean() {
        jdbcTemplate.execute("TRUNCATE TABLE notification.email_log, notification.notifications, "
                + "notification.notification_contacts, notification.outbox CASCADE");
    }

    @Test
    @DisplayName("Flyway V1 validates cleanly, enforces unique (event_id, user_id), and SKIP LOCKED email retry delivers")
    void testSchemaUniqueConstraintAndEmailRetry() {
        UUID eventId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        Notification n1 = notificationRepository.saveAndFlush(new Notification(
                UUID.randomUUID(), userId, "TRANSFER_COMPLETED", "Transfer sent", "Body", "{}", eventId));

        assertThatThrownBy(() -> notificationRepository.saveAndFlush(new Notification(
                UUID.randomUUID(), userId, "TRANSFER_COMPLETED", "Dup", "Dup", "{}", eventId)))
                .isInstanceOf(DataIntegrityViolationException.class);

        EmailLog failedEmail = new EmailLog(UUID.randomUUID(), n1.getId(), "bob@fintech.test", EmailStatus.FAILED, "temp");
        failedEmail.setAttempts(1);
        failedEmail.setNextAttemptAt(Instant.now().minus(1, ChronoUnit.MINUTES));
        failedEmail = emailLogRepository.saveAndFlush(failedEmail);

        int retried = emailRetryJob.retryDueEmails();
        assertThat(retried).isEqualTo(1);
        verify(mailSender).send(any(SimpleMailMessage.class));

        EmailLog reloaded = emailLogRepository.findById(failedEmail.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(EmailStatus.SENT);
        assertThat(reloaded.getAttempts()).isEqualTo(2);
        assertThat(reloaded.getSentAt()).isNotNull();
    }
}
