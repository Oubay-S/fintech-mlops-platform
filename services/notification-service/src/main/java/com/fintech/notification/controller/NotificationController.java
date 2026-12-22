package com.fintech.notification.controller;

import com.fintech.notification.dto.MarkAllReadResponse;
import com.fintech.notification.dto.NotificationResponse;
import com.fintech.notification.dto.UnreadCountResponse;
import com.fintech.notification.service.NotificationService;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.security.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/notifications")
@Tag(name = "Notifications", description = "In-app notification inbox for the authenticated user")
public class NotificationController {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of("createdAt", "readAt", "type");

    private final NotificationService notificationService;

    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @GetMapping
    @Operation(summary = "List notifications for the authenticated user (optionally unread only)")
    public Page<NotificationResponse> listNotifications(
            @RequestParam(name = "unread", defaultValue = "false") boolean unread,
            @PageableDefault(size = 20) Pageable pageable) {
        UUID userId = requireUserId();
        return notificationService.listNotifications(userId, unread, sanitizePageable(pageable));
    }

    @GetMapping("/unread-count")
    @Operation(summary = "Return unread notification count for the authenticated user")
    public UnreadCountResponse getUnreadCount() {
        UUID userId = requireUserId();
        return new UnreadCountResponse(notificationService.getUnreadCount(userId));
    }

    @PatchMapping("/{id}/read")
    @Operation(summary = "Mark a single notification as read")
    public NotificationResponse markRead(@PathVariable("id") UUID id) {
        UUID userId = requireUserId();
        return notificationService.markRead(userId, id);
    }

    @PostMapping("/read-all")
    @Operation(summary = "Mark all unread notifications for the authenticated user as read")
    public MarkAllReadResponse markAllRead() {
        UUID userId = requireUserId();
        return new MarkAllReadResponse(notificationService.markAllRead(userId));
    }

    private UUID requireUserId() {
        UUID userId = SecurityUtils.getAuthenticatedUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Missing authenticated user subject");
        }
        return userId;
    }

    private static Pageable sanitizePageable(Pageable pageable) {
        int size = Math.min(Math.max(pageable.getPageSize(), 1), MAX_PAGE_SIZE);
        for (Sort.Order order : pageable.getSort()) {
            if (!ALLOWED_SORT_FIELDS.contains(order.getProperty())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "Unsupported sort field: " + order.getProperty());
            }
        }
        return PageRequest.of(pageable.getPageNumber(), size, pageable.getSort());
    }
}
