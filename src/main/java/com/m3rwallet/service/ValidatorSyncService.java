package com.m3rwallet.service;

import com.m3rwallet.config.ConsensusProperties;
import com.m3rwallet.entity.Validator;
import com.m3rwallet.repository.ValidatorRepository;
import com.m3rwallet.util.AddressUtil;
import com.m3rwallet.util.CryptoUtil;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.binary.Hex;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class ValidatorSyncService {

    @Autowired
    private ConsensusProperties consensusProperties;

    @Autowired
    private RestTemplate restTemplate;

    @Autowired
    private ValidatorRepository validatorRepository;

    @Autowired
    private com.m3rwallet.repository.AccountRepository accountRepository;

    @Autowired
    private NodeIdentityService nodeIdentityService;

    @Value("${app.blockchain.network:mainnet}")
    private String network;

    @Value("${app.validator.minimum-stake:1000}")
    private long minimumStake;

    @PostConstruct
    public void startupValidatorSync() {
        try {
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(5000L);
                    syncValidatorSet();
                } catch (Exception e) {
                    log.warn("[VALIDATOR SYNC] Startup reconcile failed: {}", e.getMessage());
                }
            }, "validator-sync-startup");
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            log.warn("[VALIDATOR SYNC] Could not schedule startup reconcile: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${app.validator.sync-interval-ms:30000}", initialDelayString = "${app.validator.sync-initial-delay-ms:10000}")
    public void scheduledValidatorSync() {
        syncValidatorSet();
    }

    public void broadcastValidatorRegistration(Validator v) {
        try {
            long now = System.currentTimeMillis();
            if (v == null) return;
            List<String> peers = consensusProperties.getPeers();
            if (peers == null || peers.isEmpty() || v == null) {
                return;
            }

            // Build the canonical signing payload: address|network|stakeAmount|timestamp
            String timestamp = String.valueOf(now);
            String signingPayload = v.getAddress() + "|" + v.getNetwork() + "|" + v.getStakedAmount().toString() + "|" + timestamp;
            byte[] dataToSign = CryptoUtil.keccak256(signingPayload.getBytes(StandardCharsets.UTF_8));
            byte[] signature = nodeIdentityService.signData(dataToSign);
            String signatureHex = Hex.encodeHexString(signature);
            String publicKeyHex = nodeIdentityService.getNodePublicKey();

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("address", v.getAddress());
            payload.put("network", v.getNetwork());
            payload.put("stakeAmount", v.getStakedAmount().toString());
            payload.put("reliabilityScoreScaled", v.getReliabilityScoreScaled());
            payload.put("publicKey", publicKeyHex);
            payload.put("signature", signatureHex);
            payload.put("timestamp", timestamp);
            payload.put("source", "peer-sync");

            for (String peer : peers) {
                try {
                    String url = stripTrailingSlash(peer) + "/" + network + "/validator/receive";
                    restTemplate.postForEntity(url, payload, Map.class);
                    log.info("[VALIDATOR SYNC] Broadcast to {}: {}", peer, v.getAddress());
                } catch (Exception e) {
                    log.warn("[VALIDATOR SYNC] Failed to sync to {}: {}", peer, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[VALIDATOR SYNC] Broadcast failed: {}", e.getMessage());
        }
    }

    public void syncValidatorSet() {
        try {
            broadcastLocalValidators();
            pullValidatorsFromPeers();
        } catch (Exception e) {
            log.warn("[VALIDATOR SYNC] Reconcile failed: {}", e.getMessage());
        }
    }

    private void broadcastLocalValidators() {
        try {
            List<Validator> active = validatorRepository.findByNetworkAndStatus(network, Validator.ValidatorStatus.ACTIVE);
            if (active == null || active.isEmpty()) {
                return;
            }
            for (Validator validator : active) {
                try {
                    broadcastValidatorRegistration(validator);
                } catch (Exception e) {
                    log.warn("[VALIDATOR SYNC] Could not broadcast local validator {}: {}",
                            validator.getAddress(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[VALIDATOR SYNC] Local broadcast pass failed: {}", e.getMessage());
        }
    }

    private void pullValidatorsFromPeers() {
        try {
            List<String> peers = consensusProperties.getPeers();
            if (peers == null || peers.isEmpty()) {
                return;
            }
            for (String peer : peers) {
                try {
                    String url = stripTrailingSlash(peer) + "/api/validator/list?network=" + network;
                    Map<?, ?> response = restTemplate.getForObject(url, Map.class);
                    Object rawValidators = response == null ? null : response.get("validators");
                    if (!(rawValidators instanceof List<?> validators)) {
                        continue;
                    }
                    int imported = 0;
                    for (Object raw : validators) {
                        if (raw instanceof Map<?, ?> validatorMap && savePeerValidator(validatorMap)) {
                            imported++;
                        }
                    }
                    if (imported > 0) {
                        log.info("[VALIDATOR SYNC] Imported {} validators from {}", imported, peer);
                    }
                } catch (Exception e) {
                    log.warn("[VALIDATOR SYNC] Failed to pull validators from {}: {}", peer, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[VALIDATOR SYNC] Peer pull pass failed: {}", e.getMessage());
        }
    }

    boolean savePeerValidator(Map<?, ?> validatorMap) {
        try {
            String address = stringValue(validatorMap.get("address"));
            String rawNetwork = stringValue(validatorMap.get("network"));
            final String validatorNetwork = (rawNetwork == null || rawNetwork.isBlank()) ? network : rawNetwork;
            if (address == null || address.isBlank()) {
                return false;
            }
            if (!network.equals(validatorNetwork)) {
                return false;
            }
            var existing = validatorRepository.findByAddressAndNetwork(address, validatorNetwork);
            if (existing.isPresent()) {
                log.debug("[VALIDATOR SYNC] Validator {} exists locally. Preserving authoritative local state.", address);
                return true;
            }

            // Cryptographic proof verification for new validator registrations from peers
            String publicKeyHex = stringValue(validatorMap.get("publicKey"));
            String signatureHex = stringValue(validatorMap.get("signature"));
            String timestamp = stringValue(validatorMap.get("timestamp"));
            String stakeAmount = stringValue(validatorMap.get("stakeAmount"));

            if (!verifyCryptographicProof(address, validatorNetwork, stakeAmount, timestamp, publicKeyHex, signatureHex)) {
                log.warn("[SECURITY][VALIDATOR SYNC] Rejected peer validator {} — cryptographic proof verification failed", address);
                return false;
            }

            // Solution B: Verify on-chain account balance and minimum stake
            BigDecimal stake = parseStake(stakeAmount);
            if (stake.compareTo(BigDecimal.valueOf(minimumStake)) < 0) {
                log.warn("[SECURITY][VALIDATOR SYNC] Rejected peer validator {} — stake {} below minimum {}",
                        address, stake, minimumStake);
                return false;
            }

            String hex20Addr = AddressUtil.resolveToHex20(address);
            java.util.Optional<com.m3rwallet.entity.Account> accountOpt = java.util.Optional.empty();
            if (accountRepository != null) {
                if (hex20Addr != null) {
                    accountOpt = accountRepository.findByNetworkAndAddress(validatorNetwork, hex20Addr);
                }
                if (accountOpt.isEmpty()) {
                    accountOpt = accountRepository.findByNetworkAndAddress(validatorNetwork, address);
                }
            }

            if (accountOpt.isEmpty()) {
                log.warn("[SECURITY][VALIDATOR SYNC] Rejected peer validator {} — account does not exist on-chain", address);
                return false;
            }

            BigDecimal availableBalance = new BigDecimal(accountOpt.get().getBalance());
            if (availableBalance.compareTo(stake) < 0) {
                log.warn("[SECURITY][VALIDATOR SYNC] Rejected peer validator {} — requested stake {} exceeds available on-chain balance {}",
                        address, stake, availableBalance);
                return false;
            }

            // Lock stake: deduct from account and credit into Staking Escrow Account
            com.m3rwallet.entity.Account acc = accountOpt.get();
            acc.setBalance(availableBalance.subtract(stake).toString());
            accountRepository.save(acc);

            String escrowAddr = WalletService.STAKING_ESCROW_ADDRESS;
            java.util.Optional<com.m3rwallet.entity.Account> escrowOpt = accountRepository.findByNetworkAndAddress(validatorNetwork, escrowAddr);
            com.m3rwallet.entity.Account escrowAcc = escrowOpt.orElseGet(() -> {
                com.m3rwallet.entity.Account na = new com.m3rwallet.entity.Account();
                na.setNetwork(validatorNetwork);
                na.setAddress(escrowAddr);
                na.setBalance("0");
                na.setNonce(0L);
                return na;
            });
            java.math.BigDecimal newEscrowBal = new java.math.BigDecimal(escrowAcc.getBalance()).add(stake);
            escrowAcc.setBalance(newEscrowBal.toString());
            accountRepository.save(escrowAcc);

            // Proof and on-chain balance verified: register the validator locally
            Validator v = Validator.builder()
                    .address(address)
                    .network(validatorNetwork)
                    .stakedAmount(stake)
                    .reliabilityScoreScaled(0L)
                    .totalProposals(0L)
                    .successfulProposals(0L)
                    .corruptedProposals(0L)
                    .status(Validator.ValidatorStatus.ACTIVE)
                    .registeredAt(System.currentTimeMillis())
                    .build();
            validatorRepository.save(v);
            log.info("[VALIDATOR SYNC] Accepted verified peer validator {} on {} with verified balance {} (stake={})",
                    address, validatorNetwork, availableBalance, stake);
            return true;
        } catch (Exception e) {
            log.warn("[VALIDATOR SYNC] Could not save peer validator: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Verifies the cryptographic proof for a peer validator registration.
     * Checks: signature is valid, public key derives to the claimed address.
     */
    private boolean verifyCryptographicProof(String address, String network, String stakeAmount,
                                              String timestamp, String publicKeyHex, String signatureHex) {
        try {
            if (publicKeyHex == null || publicKeyHex.isBlank() ||
                signatureHex == null || signatureHex.isBlank() ||
                timestamp == null || timestamp.isBlank() ||
                stakeAmount == null || stakeAmount.isBlank()) {
                log.warn("[CRYPTO] Missing cryptographic proof fields for {}", address);
                return false;
            }

            // 1. Decode public key and validate it
            byte[] pubKeyBytes = Hex.decodeHex(publicKeyHex.trim());
            if (!CryptoUtil.isValidSecp256k1PublicKey(pubKeyBytes)) {
                log.warn("[CRYPTO] Invalid secp256k1 public key for {}", address);
                return false;
            }

            // 2. Verify that the public key derives to the claimed address
            String derivedAddress = AddressUtil.deriveAddressFromPublicKey(pubKeyBytes);
            if (derivedAddress == null || !derivedAddress.equals(address)) {
                log.warn("[CRYPTO] Address mismatch for {}: publicKey derives to {}", address, derivedAddress);
                return false;
            }

            // 3. Reconstruct the signing payload and verify the signature
            String signingPayload = address + "|" + network + "|" + stakeAmount + "|" + timestamp;
            byte[] dataToVerify = CryptoUtil.keccak256(signingPayload.getBytes(StandardCharsets.UTF_8));
            byte[] signatureBytes = Hex.decodeHex(signatureHex.trim());

            if (!CryptoUtil.verifyRawSecp256k1Signature(dataToVerify, signatureBytes, pubKeyBytes)) {
                log.warn("[CRYPTO] Signature verification failed for {}", address);
                return false;
            }

            // 4. Check timestamp freshness (reject if older than 5 minutes)
            long ts = Long.parseLong(timestamp);
            long age = Math.abs(System.currentTimeMillis() - ts);
            if (age > 300_000L) {
                log.warn("[CRYPTO] Stale timestamp for {} (age={}ms)", address, age);
                return false;
            }

            log.info("[CRYPTO] Cryptographic proof verified for validator {}", address);
            return true;
        } catch (Exception e) {
            log.warn("[CRYPTO] Proof verification error for {}: {}", address, e.getMessage());
            return false;
        }
    }

    private BigDecimal parseStake(Object value) {
        try {
            if (value == null) {
                return BigDecimal.valueOf(10000L);
            }
            return new BigDecimal(String.valueOf(value));
        } catch (Exception e) {
            return BigDecimal.valueOf(10000L);
        }
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private String stripTrailingSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
