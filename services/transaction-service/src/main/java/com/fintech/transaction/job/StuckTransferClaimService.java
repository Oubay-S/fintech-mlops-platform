package com.fintech.transaction.job;

import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.repository.TransferRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Claims stuck PROCESSING transfers in a short committed transaction using
 * {@code FOR UPDATE SKIP LOCKED} so multiple replicas never reconcile the same transfer
 * concurrently and no DB connection/lock is held open during the Risk HTTP call.
 */
@Service
public class StuckTransferClaimService {

    private final TransferRepository transferRepository;

    public StuckTransferClaimService(TransferRepository transferRepository) {
        this.transferRepository = transferRepository;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Transfer> claimStuckTransfers(Instant threshold, int batchSize) {
        List<Transfer> locked = transferRepository.findStuckProcessingTransfersForUpdate(
                threshold, PageRequest.of(0, batchSize)
        );
        if (locked.isEmpty()) {
            return List.of();
        }
        Instant claimTime = Instant.now();
        List<Transfer> claimed = new ArrayList<>(locked.size());
        for (Transfer transfer : locked) {
            transfer.setUpdatedAt(claimTime);
            claimed.add(transferRepository.save(transfer));
        }
        return claimed;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Transfer> claimStuckDegradedPendingReviews(Instant threshold, int batchSize) {
        List<Transfer> locked = transferRepository.findStuckDegradedPendingReviewTransfersForUpdate(
                threshold, PageRequest.of(0, batchSize)
        );
        if (locked.isEmpty()) {
            return List.of();
        }
        Instant claimTime = Instant.now();
        List<Transfer> claimed = new ArrayList<>(locked.size());
        for (Transfer transfer : locked) {
            transfer.setUpdatedAt(claimTime);
            claimed.add(transferRepository.save(transfer));
        }
        return claimed;
    }
}
