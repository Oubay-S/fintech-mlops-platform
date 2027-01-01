package com.fintech.auth.service;

import com.fintech.auth.domain.AccountKind;
import com.fintech.auth.domain.Role;
import com.fintech.auth.dto.AdminCreateUserRequest;
import com.fintech.auth.dto.LoginRequest;
import com.fintech.auth.dto.LoginResult;
import com.fintech.auth.dto.RegisterRequest;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

@SpringBootTest
@ActiveProfiles("test")
class AuthBcryptTransactionBoundaryTest {

    @Autowired
    private AuthService authService;

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @Test
    @DisplayName("BCrypt encode/matches always execute with no active database transaction (no HikariCP starvation)")
    void testBcryptRunsOutsideDbTransaction() {
        List<Boolean> encodeTxStates = new ArrayList<>();
        List<Boolean> matchesTxStates = new ArrayList<>();

        doAnswer(inv -> {
            encodeTxStates.add(TransactionSynchronizationManager.isActualTransactionActive());
            return inv.callRealMethod();
        }).when(passwordEncoder).encode(anyString());

        doAnswer(inv -> {
            matchesTxStates.add(TransactionSynchronizationManager.isActualTransactionActive());
            return inv.callRealMethod();
        }).when(passwordEncoder).matches(anyString(), anyString());

        RegisterRequest registerReq = new RegisterRequest(
                "txboundary@example.com",
                "txboundary",
                "+212699000001",
                "StrongPassword123!",
                AccountKind.PERSONAL,
                "Tx Boundary"
        );
        authService.registerCustomer(registerReq);

        AdminCreateUserRequest adminReq = new AdminCreateUserRequest(
                "analyst_tx@example.com",
                "analyst_tx",
                "+212699000002",
                "StrongPassword123!",
                Role.ANALYST,
                AccountKind.PERSONAL,
                "Analyst Tx"
        );
        authService.createStaffOrAgentUser(adminReq, UUID.randomUUID());

        LoginResult loginResult = authService.login(
                new LoginRequest("txboundary", "StrongPassword123!"),
                "127.0.0.1",
                "JUnit"
        );
        assertThat(loginResult.response().accessToken()).isNotBlank();

        assertThat(encodeTxStates).containsExactly(false, false);
        assertThat(matchesTxStates).containsExactly(false);

        // Duplicate registration fails fast before calling BCrypt
        reset(passwordEncoder);
        assertThatThrownBy(() -> authService.registerCustomer(registerReq))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.EMAIL_ALREADY_EXISTS));
        verify(passwordEncoder, never()).encode(anyString());
    }
}
