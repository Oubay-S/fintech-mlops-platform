package com.fintech.transaction.job;

import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.dto.DecisionRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.repository.TransferRepository;
import com.fintech.transaction.repository.WalletRepository;
import com.fintech.transaction.service.RiskClient;
import com.fintech.transaction.service.TransferService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Component
public class StuckTransferReconciler {

    private static final Logger log = LoggerFactory.getLogger(StuckTransferReconciler.class);

    private final TransferRepository transferRepository;
    private final WalletRepository walletRepository;
    private final RiskClient riskClient;
    private final TransferService transferService;

    @Value("${app.reconciler.stuck-after-seconds:120}")
    private long stuckAfterSeconds;

    public StuckTransferReconciler(TransferRepository transferRepository,
                                   WalletRepository walletRepository,
                                   RiskClient riskClient,
                                   TransferService transferService) {
        this.transferRepository = transferRepository;
        this.walletRepository = walletRepository;
        this.riskClient = riskClient;
        this.transferService = transferService;
    }

    @Scheduled(fixedDelayString = "${app.reconciler.interval-ms:30000}")
    public void reconcileStuckTransfers() {
        Instant threshold = Instant.now().minus(stuckAfterSeconds, ChronoUnit.SECONDS);
        List<Transfer> stuckTransfers = transferRepository.findStuckProcessingTransfers(threshold, PageRequest.of(0, 50));

        if (stuckTransfers.isEmpty()) {
            return;
        }

        log.info("Found {} stuck transfer(s) in PROCESSING state older than {}s. Reconciling...",
                stuckTransfers.size(), stuckAfterSeconds);

        for (Transfer transfer : stuckTransfers) {
            try {
                BigDecimal senderBal = walletRepository.findByUserId(transfer.getSenderId())
                        .map(w -> w.getBalance()).orElse(BigDecimal.ZERO);
                BigDecimal receiverBal = walletRepository.findByUserId(transfer.getReceiverId())
                        .map(w -> w.getBalance()).orElse(BigDecimal.ZERO);

                DecisionRequest request = new DecisionRequest(
                        transfer.getId(),
                        transfer.getSenderId(),
                        transfer.getReceiverId(),
                        transfer.getAmount(),
                        transfer.getType().name(),
                        senderBal,
                        senderBal.subtract(transfer.getAmount()),
                        receiverBal,
                        receiverBal.add(transfer.getAmount())
                );

                DecisionResponse decision = riskClient.evaluateTransfer(request);
                transferService.executeTx2(transfer.getId(), decision);
                log.info("Successfully reconciled stuck transfer {}", transfer.getId());
            } catch (Exception e) {
                log.error("Failed to reconcile stuck transfer {}: {}", transfer.getId(), e.getMessage());
            }
        }
    }
}
