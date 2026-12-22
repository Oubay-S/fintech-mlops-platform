package com.fintech.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fintech.notification.domain.Notification;
import com.fintech.notification.dto.NotificationResponse;
import com.fintech.notification.repository.NotificationRepository;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final NotificationRepository notificationRepository;
    private final NotificationEventMapper eventMapper;
    private final NotificationTxHelper txHelper;

    public NotificationService(NotificationRepository notificationRepository,
                               NotificationEventMapper eventMapper,
                               NotificationTxHelper txHelper) {
        this.notificationRepository = notificationRepository;
        this.eventMapper = eventMapper;
        this.txHelper = txHelper;
    }

    /**
     * Ingests a parsed EventEnvelope JSON payload idempotently.
     * Email dispatch is intentionally decoupled and drained asynchronously by EmailRetryJob.
     *
     * @return number of newly created in-app notifications (0 if duplicate or non-notifiable)
     */
    public int processEvent(JsonNode root) {
        if (root == null || root.isMissingNode() || root.isNull()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Event envelope must not be empty");
        }

        String eventType = root.path("type").asText(null);
        if (eventType == null || eventType.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Event envelope missing required field 'type'");
        }

        JsonNode eventIdNode = root.path("eventId");
        if (eventIdNode.isMissingNode() || eventIdNode.isNull() || eventIdNode.asText().isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Event envelope missing required field 'eventId'");
        }
        UUID eventId = parseUuid(eventIdNode.asText(), "eventId");
        JsonNode dataNode = root.path("data");

        String normalized = eventType.toLowerCase();
        if ("auth.user.registered".equals(normalized) || "userregistered".equals(normalized)) {
            syncContact(dataNode);
            return 0;
        }

        List<NotificationEventMapper.NotificationDraft> drafts = eventMapper.map(eventType, dataNode);
        int createdCount = 0;

        for (NotificationEventMapper.NotificationDraft draft : drafts) {
            try {
                Optional<NotificationTxHelper.CreatedNotification> created =
                        txHelper.createNotificationWithEmailLog(eventId, draft);
                if (created.isPresent()) {
                    createdCount++;
                } else {
                    log.debug("Duplicate notification skipped for eventId={} userId={}", eventId, draft.userId());
                }
            } catch (DataIntegrityViolationException dup) {
                log.debug("Concurrent duplicate notification skipped for eventId={} userId={}", eventId, draft.userId());
            }
        }
        return createdCount;
    }

    private void syncContact(JsonNode dataNode) {
        if (dataNode == null || dataNode.isMissingNode() || dataNode.isNull()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Missing data for auth.user.registered event");
        }
        String userIdStr = dataNode.path("userId").asText(null);
        String email = dataNode.path("email").asText(null);
        if (userIdStr == null || userIdStr.isBlank() || email == null || email.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "auth.user.registered missing userId or email");
        }
        UUID userId = parseUuid(userIdStr, "userId");
        String displayName = dataNode.path("displayName").asText(null);
        String role = dataNode.path("role").asText("CUSTOMER");
        txHelper.upsertContact(userId, email, displayName, role);
    }

    private static UUID parseUuid(String raw, String fieldName) {
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Invalid UUID for field '" + fieldName + "'");
        }
    }

    @Transactional(readOnly = true)
    public Page<NotificationResponse> listNotifications(UUID userId, boolean unreadOnly, Pageable pageable) {
        Page<Notification> page = unreadOnly
                ? notificationRepository.findByUserIdAndReadAtIsNullOrderByCreatedAtDesc(userId, pageable)
                : notificationRepository.findByUserIdOrderByCreatedAtDesc(userId, pageable);
        return page.map(NotificationResponse::from);
    }

    @Transactional(readOnly = true)
    public long getUnreadCount(UUID userId) {
        return notificationRepository.countByUserIdAndReadAtIsNull(userId);
    }

    @Transactional
    public NotificationResponse markRead(UUID userId, UUID notificationId) {
        Notification notification = notificationRepository.findByIdAndUserId(notificationId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Notification not found"));
        if (notification.getReadAt() == null) {
            notification.setReadAt(Instant.now());
            notification = notificationRepository.save(notification);
        }
        return NotificationResponse.from(notification);
    }

    @Transactional
    public int markAllRead(UUID userId) {
        return notificationRepository.markAllReadByUserId(userId, Instant.now());
    }
}
