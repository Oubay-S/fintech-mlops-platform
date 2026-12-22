package com.fintech.notification.repository;

import com.fintech.notification.domain.NotificationContact;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface NotificationContactRepository extends JpaRepository<NotificationContact, UUID> {

    List<NotificationContact> findByRoleIgnoreCase(String role);
}
