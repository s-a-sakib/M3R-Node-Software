package com.m3rwallet.service;

import com.m3rwallet.config.ConsensusProperties;
import com.m3rwallet.dto.TxResponse;
import com.m3rwallet.dto.TxSubmitRequest;
import com.m3rwallet.entity.Validator;
import com.m3rwallet.repository.ValidatorRepository;
import com.m3rwallet.util.PeerUrlUtil;
import com.m3rwallet.util.TxDecoder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
@RequiredArgsConstructor
@Slf4j
public class NodeConsensusService {
    public static final String CONSENSUS_TOKEN_HEADER = "X-M3R-Consensus-Token";
    private static final int SENDER_LOCK_STRIPES = 1024;
    @Value("${app.consensus.future-nonce-wait-ms:15000}")
    private long futureNonceWaitMs;

    @Value("${app.consensus.future-nonce-retry-sleep-ms:25}")
    private long futureNonceRetrySleepMs;

    private final WalletService walletService;
    private final RestTemplate restTemplate;
    private final ConsensusProperties consensusProperties;
    private final NodeIdentityService nodeIdentityService;
    private final Object[] senderLocks = createSenderLocks();
    private final ExecutorService peerExecutor = Executors.newFixedThreadPool(256);

    private static class BatchItem {
        final TxSubmitRequest request;
        final CompletableFuture<TxResponse> future = new CompletableFuture<>();
        BatchItem(TxSubmitRequest request) { this.request = request; }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.BlockingQueue<BatchItem>> peerValidateQueues = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.BlockingQueue<TxSubmitRequest>> peerExecuteQueues = new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired(required = false)
    private ValidatorService validatorService;

    @Autowired(required = false)
    private ValidatorRepository validatorRepository;

    @Autowired(required = false)
    private AccountReconciliationService accountReconciliationService;

    @Value("${app.blockchain.network:mainnet}")
    private String defaultNetwork;

    @Value("${app.node.self-url:}")
    private String selfUrl;

    public boolean isEnabled() {
        return consensusProperties.isEnabled() && !normalizedPeers().isEmpty();
    }

    public List<TxResponse> submitBatchWithConsensus(String network, List<TxSubmitRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Collections.emptyList();
        }

        int totalTx = requests.size();
        List<TxResponse> responses = new ArrayList<>(Collections.nCopies(totalTx, null));
        List<WalletService.VerifiedTxInfo> verifiedInfos = new ArrayList<>(totalTx);
        List<TxSubmitRequest> validRequests = new ArrayList<>(totalTx);
        List<Integer> validIndices = new ArrayList<>(totalTx);

        // 1. Local validation and decoding
        for (int i = 0; i < totalTx; i++) {
            TxSubmitRequest req = requests.get(i);
            try {
                WalletService.VerifiedTxInfo info = walletService.getVerifiedTransactionInfo(
                        req.getRawTxHex(), req.getPubKeyCompressedHex());
                walletService.validateTransaction(network, req.getRawTxHex(), req.getPubKeyCompressedHex());
                verifiedInfos.add(info);
                validRequests.add(req);
                validIndices.add(i);
            } catch (IllegalArgumentException e) {
                responses.set(i, TxResponse.builder().status("REJECTED").message(e.getMessage()).build());
            } catch (Exception e) {
                responses.set(i, TxResponse.builder().status("REJECTED").message("Validation error: " + e.getMessage()).build());
            }
        }

        if (validRequests.isEmpty()) {
            return responses;
        }

        // 2. Peer validation across Cloudflare tunnels in parallel
        List<String> peers = normalizedPeers();
        List<Validator> eligibleValidators = activeValidators(network);
        Set<String> eligibleAddresses = new HashSet<>();
        for (Validator validator : eligibleValidators) {
            if (validator.getAddress() != null && !validator.getAddress().isBlank()) {
                eligibleAddresses.add(validator.getAddress());
            }
        }
        int totalNodes = eligibleAddresses.size();
        int quorum = ConsensusQuorum.requiredVotes(totalNodes);
        double totalWeight = getTotalNetworkWeight(totalNodes, network);

        // Map from tx index in validRequests -> List of yes voter addresses
        Map<Integer, List<String>> peerYesVoters = new ConcurrentHashMap<>();
        for (int j = 0; j < validRequests.size(); j++) {
            List<String> voters = Collections.synchronizedList(new ArrayList<>());
            voters.add(nodeIdentityService.getAddressOrUnknown()); // local vote
            peerYesVoters.put(j, voters);
        }

        if (!peers.isEmpty()) {
            List<CompletableFuture<Void>> peerFutures = new ArrayList<>();
            for (String peer : peers) {
                peerFutures.add(CompletableFuture.runAsync(() -> {
                    try {
                        List<TxResponse> peerResps = postBatch(peer, network, "validate-batch", validRequests);
                        for (int j = 0; j < validRequests.size(); j++) {
                            if (j < peerResps.size()) {
                                TxResponse resp = peerResps.get(j);
                                if (resp != null && "ACCEPTED".equals(resp.getStatus())) {
                                    if (resp.getValidatorAddress() != null) {
                                        peerYesVoters.get(j).add(resp.getValidatorAddress());
                                    }
                                }
                            }
                        }
                    } catch (Exception e) {
                        log.warn("[BATCH-CONSENSUS][{}] Peer validate failed: {} : {}", network, peer, e.getMessage());
                    }
                }, peerExecutor));
            }
            CompletableFuture.allOf(peerFutures.toArray(new CompletableFuture[0])).join();
        }

        // 3. Consensus Quorum Check and Local Execution
        List<TxSubmitRequest> executedRequests = new ArrayList<>();
        for (int j = 0; j < validRequests.size(); j++) {
            int originalIdx = validIndices.get(j);
            TxSubmitRequest req = validRequests.get(j);
            WalletService.VerifiedTxInfo txInfo = verifiedInfos.get(j);

            Set<String> uniqueYesVoters = new HashSet<>();
            for (String addr : peerYesVoters.get(j)) {
                if (eligibleAddresses.contains(addr)) uniqueYesVoters.add(addr);
            }
            int yesVotes = uniqueYesVoters.size();
            double approvedWeight = getApprovedWeight(new ArrayList<>(uniqueYesVoters), network);
            double weightRatio = totalWeight > 0 ? approvedWeight / totalWeight : 0;

            if (!ConsensusQuorum.isReached(approvedWeight, totalWeight, yesVotes, totalNodes)) {
                responses.set(originalIdx, TxResponse.builder()
                        .status("REJECTED")
                        .yesVotes(yesVotes)
                        .totalPeers(totalNodes)
                        .approvedWeight(approvedWeight)
                        .totalWeight(totalWeight)
                        .weightRatio(weightRatio)
                        .consensusType("WEIGHTED_AND_COUNT")
                        .message("Consensus rejected: yesVotes=" + yesVotes + "/" + totalNodes)
                        .build());
                continue;
            }

            // Quorum reached -> Execute locally
            try {
                String executedHash = walletService.executeTransaction(
                        network, req.getRawTxHex(), req.getPubKeyCompressedHex(), req.getBroadcasterAddress());
                executedRequests.add(req);

                responses.set(originalIdx, TxResponse.builder()
                        .status("ACCEPTED")
                        .txHash(executedHash)
                        .yesVotes(yesVotes)
                        .totalPeers(totalNodes)
                        .approvedWeight(approvedWeight)
                        .totalWeight(totalWeight)
                        .weightRatio(weightRatio)
                        .consensusType("WEIGHTED_AND_COUNT")
                        .message("Consensus accepted: yesVotes=" + yesVotes + "/" + totalNodes
                                + ", quorum=" + quorum
                                + ", approvedWeight=" + String.format("%.4f", approvedWeight) + "/" + String.format("%.4f", totalWeight))
                        .build());
            } catch (Exception e) {
                log.error("[BATCH-CONSENSUS][{}] Local execute failed", network, e);
                responses.set(originalIdx, TxResponse.builder().status("REJECTED").message("Local execute failed: " + e.getMessage()).build());
            }
        }

        // 4. Replicate executed transactions to peers asynchronously
        if (!executedRequests.isEmpty() && !peers.isEmpty()) {
            final List<TxSubmitRequest> toReplicate = new ArrayList<>(executedRequests);
            peerExecutor.submit(() -> {
                for (String peer : peers) {
                    dispatchExecuteBatch(peer, network, toReplicate);
                }
            });
        }

        return responses;
    }

    public TxResponse submitWithConsensus(String network, TxSubmitRequest request) {
        WalletService.VerifiedTxInfo txInfo;
        try {
            txInfo = walletService.getVerifiedTransactionInfo(
                    request.getRawTxHex(),
                    request.getPubKeyCompressedHex());
        } catch (IllegalArgumentException e) {
            return TxResponse.builder()
                    .status("REJECTED")
                    .message(e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("[CONSENSUS][{}] Could not identify sender", network, e);
            return TxResponse.builder()
                    .status("REJECTED")
                    .message("Sender verification error")
                    .build();
        }

        String senderAddress = txInfo.senderAddress();
        long deadline = System.currentTimeMillis() + futureNonceWaitMs;
        while (true) {
            synchronized (lockForSender(network, senderAddress)) {
                long ledgerNonce = walletService.getCurrentNonce(network, senderAddress);
                BigInteger expectedNonce = BigInteger.valueOf(ledgerNonce).add(BigInteger.ONE);
                if (txInfo.nonce().equals(expectedNonce)) {
                    return submitWithConsensusLocked(network, request, txInfo);
                }
                if (txInfo.nonce().compareTo(expectedNonce) < 0) {
                    return TxResponse.builder()
                            .status("REJECTED")
                            .message("Invalid nonce (tx=" + txInfo.nonce() + ", expected=" + expectedNonce
                                    + ", ledger=" + ledgerNonce + ")")
                            .build();
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                long ledgerNonce = walletService.getCurrentNonce(network, senderAddress);
                BigInteger expectedNonce = BigInteger.valueOf(ledgerNonce).add(BigInteger.ONE);
                return TxResponse.builder()
                        .status("REJECTED")
                        .message("Invalid nonce (tx=" + txInfo.nonce() + ", expected=" + expectedNonce
                                + ", ledger=" + ledgerNonce + ")")
                        .build();
            }
            sleepBeforeNonceRetry();
        }
    }

    private TxResponse submitWithConsensusLocked(String network, TxSubmitRequest request,
                                                 WalletService.VerifiedTxInfo txInfo) {
        List<String> peers = normalizedPeers();
        request.setBroadcasterAddress(nodeIdentityService.getAddressOrUnknown());

        long t0 = System.currentTimeMillis();
        String txHash;
        try {
            txHash = walletService.validateTransaction(network, request.getRawTxHex(), request.getPubKeyCompressedHex());
        } catch (IllegalArgumentException e) {
            return TxResponse.builder().status("REJECTED").message(e.getMessage()).build();
        } catch (Exception e) {
            log.error("[CONSENSUS][{}] Local validation failed", network, e);
            return TxResponse.builder().status("REJECTED").message("Local validation error: " + e.getMessage()).build();
        }
        long t1 = System.currentTimeMillis();

        // VALIDATE PHASE (in parallel across peers)
        List<String> yesVoterAddresses = Collections.synchronizedList(new ArrayList<>(List.of(nodeIdentityService.getAddressOrUnknown())));
        List<String> rejections = Collections.synchronizedList(new ArrayList<>());
        List<String> unavailable = Collections.synchronizedList(new ArrayList<>());

        if (!peers.isEmpty()) {
            List<CompletableFuture<Void>> validateFutures = new ArrayList<>();
            for (String peer : peers) {
                CompletableFuture<TxResponse> peerFuture = requestValidateAsync(peer, network, request);
                validateFutures.add(peerFuture.thenAccept(response -> {
                    if (response != null && "ACCEPTED".equals(response.getStatus())) {
                        if (response.getValidatorAddress() != null) {
                            yesVoterAddresses.add(response.getValidatorAddress());
                        }
                    } else {
                        rejections.add(peer + ": " + (response != null ? response.getMessage() : "empty"));
                    }
                }).exceptionally(ex -> {
                    unavailable.add(peer + ": " + ex.getMessage());
                    log.warn("[CONSENSUS][{}] Peer validate failed: {}", network, peer, ex.getMessage());
                    return null;
                }));
            }
            CompletableFuture.allOf(validateFutures.toArray(new CompletableFuture[0])).join();
        }
        long t2 = System.currentTimeMillis();

        // === Consensus check ===
        List<Validator> eligibleValidators = activeValidators(network);
        Set<String> eligibleAddresses = new HashSet<>();
        for (Validator validator : eligibleValidators) {
            if (validator.getAddress() != null && !validator.getAddress().isBlank()) {
                eligibleAddresses.add(validator.getAddress());
            }
        }
        Set<String> uniqueYesVoters = new HashSet<>();
        for (String address : yesVoterAddresses) {
            if (eligibleAddresses.contains(address)) uniqueYesVoters.add(address);
        }
        int totalNodes = eligibleAddresses.size();
        int yesVotes = uniqueYesVoters.size();
        int quorum = ConsensusQuorum.requiredVotes(totalNodes);
        double totalWeight = getTotalNetworkWeight(totalNodes, network);
        double approvedWeight = getApprovedWeight(new ArrayList<>(uniqueYesVoters), network);
        double weightRatio = totalWeight > 0 ? approvedWeight / totalWeight : 0;
        boolean weightedConsensus = totalWeight > 0 && approvedWeight * 3.0 >= totalWeight * 2.0;
        boolean countConsensus = yesVotes >= quorum;
        long t3 = System.currentTimeMillis();

        if (!ConsensusQuorum.isReached(approvedWeight, totalWeight, yesVotes, totalNodes)) {
            return TxResponse.builder()
                    .status("REJECTED")
                    .txHash(txHash)
                    .yesVotes(yesVotes)
                    .totalPeers(totalNodes)
                    .approvedWeight(approvedWeight)
                    .totalWeight(totalWeight)
                    .weightRatio(weightRatio)
                    .consensusType("WEIGHTED_AND_COUNT")
                    .message("Consensus rejected: yesVotes=" + yesVotes + "/" + totalNodes
                            + ", quorum=" + quorum
                            + ", approvedWeight=" + String.format("%.4f", approvedWeight) + "/" + String.format("%.4f", totalWeight)
                            + ", weightRatio=" + String.format("%.4f", weightRatio)
                            + summarizeFailures(rejections, unavailable))
                    .build();
        }

        // === ALWAYS EXECUTE LOCALLY (this node is the submitter's source of truth) ===
        String executedHash;
        try {
            executedHash = walletService.executeTransaction(
                    network, request.getRawTxHex(), request.getPubKeyCompressedHex(), request.getBroadcasterAddress());
            log.info("[CONSENSUS][{}] Local execution SUCCESS: {}", network, executedHash);
        } catch (Exception e) {
            log.error("[CONSENSUS][{}] Local execute FAILED after quorum", network, e);
            return TxResponse.builder().status("REJECTED").message("Local execute failed: " + e.getMessage()).build();
        }
        long t4 = System.currentTimeMillis();

        log.info("[TIMING] LocalVal={}ms, PeerVal={}ms, Quorum={}ms, LocalExec={}ms, Total={}ms",
                (t1 - t0), (t2 - t1), (t3 - t2), (t4 - t3), (t4 - t0));

        // === EXECUTE REPLICATION TO PEERS (batched asynchronously via peerExecutor) ===
        for (String peer : peers) {
            enqueueExecuteReplication(peer, network, request);
        }

        // Asynchronously broadcast and reconcile in background
        final String finalExecutedHash = executedHash;
        peerExecutor.submit(() -> {
            try { broadcastFinalState(network, finalExecutedHash); } catch (Exception ignored) {}
            try {
                if (accountReconciliationService != null) {
                    accountReconciliationService.reconcileAccount(network, txInfo.senderAddress());
                    reconcileTransactionCounterparties(network, request.getRawTxHex(), txInfo.senderAddress());
                }
            } catch (Exception e) {
                log.debug("[CONSENSUS][{}] Post-execute reconciliation skipped: {}", network, e.getMessage());
            }
        });

        return TxResponse.builder()
                .status("ACCEPTED")
                .txHash(executedHash)
                .yesVotes(yesVotes)
                .totalPeers(totalNodes)
                .approvedWeight(approvedWeight)
                .totalWeight(totalWeight)
                .weightRatio(weightRatio)
                .consensusType("WEIGHTED_AND_COUNT")
                .message("Consensus accepted: yesVotes=" + yesVotes + "/" + totalNodes
                        + ", quorum=" + quorum
                        + ", approvedWeight=" + String.format("%.4f", approvedWeight) + "/" + String.format("%.4f", totalWeight)
                        + ", weightRatio=" + String.format("%.4f", weightRatio))
                .build();
    }

    private TxResponse post(String peer, String network, String action, TxSubmitRequest request) {
        String url = peer + "/" + network + "/node/tx/" + action;
        ResponseEntity<TxResponse> response = restTemplate.postForEntity(url, requestEntity(request), TxResponse.class);
        return response.getBody();
    }

    private HttpEntity<TxSubmitRequest> requestEntity(TxSubmitRequest request) {
        HttpHeaders headers = new HttpHeaders();
        if (consensusProperties.getSharedSecret() != null && !consensusProperties.getSharedSecret().isBlank()) {
            headers.set(CONSENSUS_TOKEN_HEADER, consensusProperties.getSharedSecret());
        }
        return new HttpEntity<>(request, headers);
    }

    private CompletableFuture<TxResponse> requestValidateAsync(String peer, String network, TxSubmitRequest request) {
        String key = peer + "::" + network;
        java.util.concurrent.BlockingQueue<BatchItem> queue = peerValidateQueues.computeIfAbsent(key, k -> {
            java.util.concurrent.BlockingQueue<BatchItem> q = new java.util.concurrent.LinkedBlockingQueue<>();
            startValidateWorker(peer, network, q);
            return q;
        });
        BatchItem item = new BatchItem(request);
        queue.offer(item);
        return item.future;
    }

    private void startValidateWorker(String peer, String network, java.util.concurrent.BlockingQueue<BatchItem> queue) {
        peerExecutor.submit(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    BatchItem first = queue.take();
                    List<BatchItem> batch = new ArrayList<>(100);
                    batch.add(first);
                    queue.drainTo(batch, 99);
                    if (batch.size() < 60) {
                        BatchItem next = queue.poll(2, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (next != null) {
                            batch.add(next);
                            queue.drainTo(batch, 100 - batch.size());
                        }
                    }
                    final List<BatchItem> toSend = batch;
                    peerExecutor.submit(() -> dispatchValidateBatch(peer, network, toSend));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    log.error("[BATCH-VAL] Worker error for peer {}", peer, e);
                }
            }
        });
    }

    private void dispatchValidateBatch(String peer, String network, List<BatchItem> batch) {
        if (batch.size() == 1) {
            try {
                TxResponse resp = post(peer, network, "validate", batch.get(0).request);
                batch.get(0).future.complete(resp);
            } catch (Exception e) {
                batch.get(0).future.completeExceptionally(e);
            }
            return;
        }

        List<TxSubmitRequest> reqs = new ArrayList<>(batch.size());
        for (BatchItem item : batch) {
            reqs.add(item.request);
        }

        try {
            List<TxResponse> responses = postBatch(peer, network, "validate-batch", reqs);
            for (int i = 0; i < batch.size(); i++) {
                if (i < responses.size() && responses.get(i) != null) {
                    batch.get(i).future.complete(responses.get(i));
                } else {
                    batch.get(i).future.complete(TxResponse.builder().status("REJECTED").message("Missing response").build());
                }
            }
        } catch (Exception e) {
            log.warn("[BATCH-VAL] Batch validate failed for peer {}, falling back to single: {}", peer, e.getMessage());
            for (BatchItem item : batch) {
                try {
                    TxResponse resp = post(peer, network, "validate", item.request);
                    item.future.complete(resp);
                } catch (Exception ex) {
                    item.future.completeExceptionally(ex);
                }
            }
        }
    }

    private void enqueueExecuteReplication(String peer, String network, TxSubmitRequest request) {
        String key = peer + "::" + network;
        java.util.concurrent.BlockingQueue<TxSubmitRequest> queue = peerExecuteQueues.computeIfAbsent(key, k -> {
            java.util.concurrent.BlockingQueue<TxSubmitRequest> q = new java.util.concurrent.LinkedBlockingQueue<>();
            startExecuteWorker(peer, network, q);
            return q;
        });
        queue.offer(request);
    }

    private void startExecuteWorker(String peer, String network, java.util.concurrent.BlockingQueue<TxSubmitRequest> queue) {
        peerExecutor.submit(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    TxSubmitRequest first = queue.take();
                    List<TxSubmitRequest> batch = new ArrayList<>(100);
                    batch.add(first);
                    queue.drainTo(batch, 99);
                    if (batch.size() < 60) {
                        TxSubmitRequest next = queue.poll(3, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (next != null) {
                            batch.add(next);
                            queue.drainTo(batch, 100 - batch.size());
                        }
                    }
                    final List<TxSubmitRequest> toSend = batch;
                    peerExecutor.submit(() -> dispatchExecuteBatch(peer, network, toSend));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    log.error("[BATCH-EXEC] Worker error for peer {}", peer, e);
                }
            }
        });
    }

    private void dispatchExecuteBatch(String peer, String network, List<TxSubmitRequest> batch) {
        if (batch == null || batch.isEmpty()) return;
        int maxRetries = 3;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                if (batch.size() == 1) {
                    post(peer, network, "execute", batch.get(0));
                } else {
                    postBatch(peer, network, "execute-batch", batch);
                }
                return; // Replicated successfully
            } catch (Exception e) {
                log.warn("[BATCH-EXEC] Attempt {}/{} failed for peer {}: {}", attempt, maxRetries, peer, e.getMessage());
                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(50L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } else {
                    log.warn("[BATCH-EXEC] Batch execute failed after {} attempts for peer {}, falling back to single: {}", maxRetries, peer, e.getMessage());
                    for (TxSubmitRequest req : batch) {
                        boolean singleSuccess = false;
                        for (int singleAttempt = 1; singleAttempt <= 2; singleAttempt++) {
                            try {
                                post(peer, network, "execute", req);
                                singleSuccess = true;
                                break;
                            } catch (Exception ex) {
                                if (singleAttempt < 2) {
                                    try { Thread.sleep(25L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                                }
                            }
                        }
                        if (!singleSuccess) {
                            log.error("[BATCH-EXEC] Critical: Failed to replicate transaction to peer {} after retries", peer);
                        }
                    }
                }
            }
        }
    }

    private List<TxResponse> postBatch(String peer, String network, String action, List<TxSubmitRequest> requests) {
        String url = peer + "/" + network + "/node/tx/" + action;
        HttpHeaders headers = new HttpHeaders();
        if (consensusProperties.getSharedSecret() != null && !consensusProperties.getSharedSecret().isBlank()) {
            headers.set(CONSENSUS_TOKEN_HEADER, consensusProperties.getSharedSecret());
        }
        HttpEntity<List<TxSubmitRequest>> entity = new HttpEntity<>(requests, headers);
        ResponseEntity<TxResponse[]> response = restTemplate.postForEntity(url, entity, TxResponse[].class);
        TxResponse[] body = response.getBody();
        return body != null ? Arrays.asList(body) : Collections.emptyList();
    }

    private List<String> normalizedPeers() {
        return PeerUrlUtil.remotePeers(consensusProperties.getPeers(), selfUrl);
    }

    private void reconcileTransactionCounterparties(String network, String rawTxHex, String senderAddress) {
        if (accountReconciliationService == null || rawTxHex == null || rawTxHex.isBlank()) {
            return;
        }
        try {
            TxDecoder.ParsedTx tx = TxDecoder.parseTx(rawTxHex);
            if (!tx.isValid() || tx.getParsedPayload() == null) {
                return;
            }
            String recipient = tx.getParsedPayload().getToAddr();
            if (recipient != null && !recipient.isBlank() && !recipient.equals(senderAddress)) {
                accountReconciliationService.reconcileAccount(network, recipient);
            }
            if (tx.getType() == 1) {
                reconcileIfPresent(network, tx.getParsedPayload().getBuyer(), senderAddress);
                reconcileIfPresent(network, tx.getParsedPayload().getSeller(), senderAddress);
                reconcileIfPresent(network, tx.getParsedPayload().getArbiter(), senderAddress);
            }
        } catch (Exception e) {
            log.debug("[CONSENSUS][{}] Counterparty reconciliation skipped: {}", network, e.getMessage());
        }
    }

    private void reconcileIfPresent(String network, String address, String senderAddress) {
        if (address == null || address.isBlank() || address.equals(senderAddress)) {
            return;
        }
        accountReconciliationService.reconcileAccount(network, address);
    }

    private int quorum(int totalNodes) {
        return (2 * totalNodes + 2) / 3;
    }

    private Object lockForSender(String network, String senderAddress) {
        int index = Math.floorMod(Objects.hash(network, senderAddress), senderLocks.length);
        return senderLocks[index];
    }

    private static Object[] createSenderLocks() {
        Object[] locks = new Object[SENDER_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private void sleepBeforeNonceRetry() {
        try {
            Thread.sleep(futureNonceRetrySleepMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Returns W_v only for an eligible active validator. Unknown voters have no weight.
     */
    private double getVoteWeight(String voterAddress, String network) {
        try {
            if (validatorService == null
                    || validatorRepository == null
                    || voterAddress == null
                    || voterAddress.isBlank()) {
                return 0.0d;
            }
            String effectiveNetwork = (network == null || network.isBlank()) ? defaultNetwork : network;
            return validatorRepository
                    .findByAddressAndNetwork(voterAddress, effectiveNetwork)
                    .filter(Validator::isActive)
                    .map(v -> validatorService.calculateWeight(v))
                    .orElse(0.0d);
        } catch (Exception e) {
            log.warn("Could not get weight for {}: {}", voterAddress, e.getMessage());
            return 0.0d;
        }
    }

    /**
     * Sum of W_v for all eligible active validators on this network.
     */
    private double getTotalNetworkWeight(int peerCount, String network) {
        try {
            if (validatorService == null || validatorRepository == null) {
                return 0.0d;
            }
            String effectiveNetwork = (network == null || network.isBlank()) ? defaultNetwork : network;
            List<Validator> active = validatorRepository
                    .findByNetworkAndStatus(effectiveNetwork, Validator.ValidatorStatus.ACTIVE);
            if (active == null || active.isEmpty()) {
                return 0.0d;
            }
            double total = active.stream()
                    .mapToDouble(v -> validatorService.calculateWeight(v))
                    .sum();
            return total;
        } catch (Exception e) {
            log.warn("Could not get total weight: {}", e.getMessage());
            return 0.0d;
        }
    }

    private double getApprovedWeight(List<String> yesVoterAddresses, String network) {
        try {
            if (yesVoterAddresses == null || yesVoterAddresses.isEmpty()) {
                return 0.0d;
            }
            return yesVoterAddresses.stream()
                    .mapToDouble(address -> getVoteWeight(address, network))
                    .sum();
        } catch (Exception e) {
            log.warn("Could not get approved weight: {}", e.getMessage());
            return 0.0d;
        }
    }

    private boolean hasActiveValidators(String network) {
        try {
            if (validatorRepository == null) {
                return false;
            }
            String effectiveNetwork = (network == null || network.isBlank()) ? defaultNetwork : network;
            List<Validator> active = validatorRepository
                    .findByNetworkAndStatus(effectiveNetwork, Validator.ValidatorStatus.ACTIVE);
            return active != null && !active.isEmpty();
        } catch (Exception e) {
            log.warn("Could not check active validators: {}", e.getMessage());
            return false;
        }
    }

    private List<Validator> activeValidators(String network) {
        if (validatorRepository == null) return List.of();
        String effectiveNetwork = (network == null || network.isBlank()) ? defaultNetwork : network;
        try {
            List<Validator> validators = validatorRepository
                    .findByNetworkAndStatus(effectiveNetwork, Validator.ValidatorStatus.ACTIVE);
            return validators == null ? List.of() : validators;
        } catch (Exception e) {
            log.warn("Could not load eligible validators: {}", e.getMessage());
            return List.of();
        }
    }

    private String summarizeFailures(List<String> rejections, List<String> unavailable) {
        List<String> parts = new ArrayList<>();
        if (!rejections.isEmpty()) {
            parts.add("rejections=" + rejections);
        }
        if (!unavailable.isEmpty()) {
            parts.add("unavailable=" + unavailable);
        }
        return parts.isEmpty() ? "" : ", " + String.join(", ", parts);
    }

    // Lightweight final state broadcast hook
    private void broadcastFinalState(String network, String txHash) {
        try {
            log.info("[STATE-BROADCAST][{}] Transaction finalized: {}", network, txHash);
        } catch (Exception ignored) {}
    }
}
