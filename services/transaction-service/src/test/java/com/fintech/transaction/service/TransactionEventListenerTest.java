package com.fintech.transaction.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(MockitoExtension.class)
class TransactionEventListenerTest {

    @Mock
    private WalletService walletService;

    private TransactionEventListener listener;

    @BeforeEach
    void setUp() {
        listener = new TransactionEventListener(walletService, new ObjectMapper());
    }

    @Test
    @DisplayName("Malformed JSON throws AmqpRejectAndDontRequeueException so broker routes to DLQ")
    void testMalformedJsonRejectedToDlq() {
        assertThatThrownBy(() -> listener.onMessage("{not-valid-json"))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    @Test
    @DisplayName("Known event missing data node throws AmqpRejectAndDontRequeueException")
    void testMissingDataNodeRejectedToDlq() {
        String payload = "{\"type\":\"auth.user.registered\"}";
        assertThatThrownBy(() -> listener.onMessage(payload))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    @Test
    @DisplayName("Invalid account status enum throws AmqpRejectAndDontRequeueException")
    void testInvalidAccountStatusRejectedToDlq() {
        String payload = """
                {
                  "type": "customer.account.status-changed",
                  "data": {
                    "userId": "%s",
                    "previousStatus": "ACTIVE",
                    "newStatus": "BOGUS_STATUS"
                  }
                }
                """.formatted(UUID.randomUUID());

        assertThatThrownBy(() -> listener.onMessage(payload))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }
}
