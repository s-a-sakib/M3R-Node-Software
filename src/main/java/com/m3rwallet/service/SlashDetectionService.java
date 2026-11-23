package com.m3rwallet.service;

import com.m3rwallet.entity.Block;
import com.m3rwallet.entity.SlashEvent;
import com.m3rwallet.entity.SlashEvent.SlashReason;
import com.m3rwallet.entity.SlashEvent.SlashSeverity;
import com.m3rwallet.entity.Validator;
import com.m3rwallet.entity.Validator.ValidatorStatus;
import com.m3rwallet.entity.ValidatorWeight;
import com.m3rwallet.repository.BlockRepository;
import com.m3rwallet.repository.SlashEventRepository;
import com.m3rwallet.repository.ValidatorRepository;
import com.m3rwallet.repository.ValidatorWeightRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.scheduling.annotation.Scheduled;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import com.m3rwallet.util.AddressUtil;
import com.m3rwallet.util.CryptoUtil;

@Service
@Slf4j
public class SlashDetectionService {
    private final ValidatorRepository validatorRepository;
    private final ValidatorWeightRepository validatorWeightRepository;
    private final SlashEventRepository slashEventRepository;
    private final BlockRepository blockRepository;
    private final long minimumStake;
    private final String defaultNetwork;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.m3rwallet.repository.AccountRepository accountRepository;

    public void setAccountRepository(com.m3rwallet.repository.AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    public SlashDetectionService(ValidatorRepository validatorRepository,
                                 ValidatorWeightRepository validatorWeightRepository,
                                 SlashEventRepository slashEventRepository,
                                 BlockRepository blockRepository,
                                 @Value("${app.validator.minimum-stake:1000}") long minimumStake,
                                 @Value("${app.blockchain.network:mainnet}") String defaultNetwork) {
        this.validatorRepository = validatorRepository;
        this.validatorWeightRepository = validatorWeightRepository;
        this.slashEventRepository = slashEventRepository;
        this.blockRepository = blockRepository;
        this.minimumStake = minimumStake;
        this.defaultNetwork = defaultNetwork;
    }

    public boolean detectDoubleSign(String proposerAddress, long slotNumber, String newBlockHash, String network) {
        if (network == null) network = defaultNetwork;
        try {
            Optional<Block> opt = blockRepository.findBySlotNumberAndProposerAddressAndNetwork(slotNumber, proposerAddress, network);
            if (opt.isPresent()) {
                Block found = opt.get();
                if (found.getBlockHash() != null && !found.getBlockHash().equals(newBlockHash)) {
                    log.warn("DOUBLE SIGN DETECTED: validator {} proposed 2 blocks in slot {}", proposerAddress, slotNumber);
                    return true;
                }
            }
        } catch (Exception e) {
            log.warn("detectDoubleSign failed: {}", e.getMessage());
        }
        return false;
    }

    /**
     * Verifies cryptographic proof of equivocation (two distinct signatures over conflicting messages
     * at the same height or slot by the same validator) and slashes the offender immediately.
     */
    @Transactional
    public SlashEvent verifyAndSlashEquivocation(
            String validatorAddress,
            String network,
            Long blockHeight,
            byte[] digest1,
            byte[] signature1,
            byte[] digest2,
            byte[] signature2,
            byte[] pubKeyBytes,
            String evidenceDescription
    ) {
        if (network == null) network = defaultNetwork;
        if (validatorAddress == null || validatorAddress.isBlank()) {
            log.warn("[EQUIVOCATION PROOF] Rejected: blank validator address");
            return null;
        }
        if (pubKeyBytes == null || !CryptoUtil.isValidSecp256k1PublicKey(pubKeyBytes)) {
            log.warn("[EQUIVOCATION PROOF] Rejected: invalid secp256k1 public key");
            return null;
        }

        String derived = AddressUtil.deriveAddressFromPublicKey(pubKeyBytes);
        if (derived == null || !derived.equalsIgnoreCase(validatorAddress)) {
            log.warn("[EQUIVOCATION PROOF] Rejected: public key derives address {} != claimed {}", derived, validatorAddress);
            return null;
        }

        // Idempotency: check if already slashed for equivocation at this blockHeight
        if (blockHeight != null) {
            List<SlashEvent> pastSlashes = slashEventRepository.findByValidatorAddressAndNetworkOrderByCreatedAtDesc(validatorAddress, network);
            if (pastSlashes != null) {
                for (SlashEvent ev : pastSlashes) {
                    if (ev.getSlashReason() == SlashReason.EQUIVOCATION && Objects.equals(ev.getBlockHeight(), blockHeight)) {
                        log.info("[EQUIVOCATION PROOF] Idempotent ignore: validator {} already slashed for equivocation at height {}",
                                validatorAddress, blockHeight);
                        return ev;
                    }
                }
            }
        }

        if (digest1 == null || digest2 == null || Arrays.equals(digest1, digest2)) {
            log.warn("[EQUIVOCATION PROOF] Rejected: identical or null digests (not conflicting messages)");
            return null;
        }

        if (!CryptoUtil.verifyVoteSignature(digest1, signature1, pubKeyBytes)) {
            log.warn("[EQUIVOCATION PROOF] Rejected: signature 1 verification failed for validator {}", validatorAddress);
            return null;
        }

        if (!CryptoUtil.verifyVoteSignature(digest2, signature2, pubKeyBytes)) {
            log.warn("[EQUIVOCATION PROOF] Rejected: signature 2 verification failed for validator {}", validatorAddress);
            return null;
        }

        log.warn("[BYZANTINE EQUIVOCATION PROVEN] Cryptographic equivocation proof verified for validator {} at height {}! Slashing validator.",
                validatorAddress, blockHeight);
        String evidence = (evidenceDescription != null && !evidenceDescription.isBlank())
                ? evidenceDescription
                : "Cryptographic double-signing proven at height " + blockHeight;
        return slash(validatorAddress, network, SlashReason.EQUIVOCATION, SlashSeverity.SEVERE, blockHeight, evidence);
    }

    /**
     * Reconstructs canonical vote digests for the same network, height, and validator address
     * over two conflicting block hashes. Strictly verifies that both hashes are distinct and
     * both signatures are cryptographically valid. Idempotent per (validatorAddress, blockHeight).
     */
    @Transactional
    public SlashEvent verifyAndSlashVoteEquivocation(
            String validatorAddress,
            String network,
            Long blockHeight,
            String blockHash1,
            byte[] signature1,
            String blockHash2,
            byte[] signature2,
            byte[] pubKeyBytes,
            String evidenceDescription
    ) {
        if (network == null) network = defaultNetwork;
        if (blockHeight == null || blockHeight <= 0) {
            log.warn("[EQUIVOCATION PROOF] Rejected: invalid block height");
            return null;
        }
        if (blockHash1 == null || blockHash2 == null || blockHash1.isBlank() || blockHash2.isBlank()
                || blockHash1.trim().equalsIgnoreCase(blockHash2.trim())) {
            log.warn("[EQUIVOCATION PROOF] Rejected: identical or blank block hashes");
            return null;
        }

        // Reconstruct canonical vote digests for exact same network, height, and validator address
        String canonical1 = "BLOCK_VOTE|" + network + "|" + blockHeight + "|" + blockHash1.trim().toLowerCase() + "|" + validatorAddress;
        String canonical2 = "BLOCK_VOTE|" + network + "|" + blockHeight + "|" + blockHash2.trim().toLowerCase() + "|" + validatorAddress;

        byte[] digest1 = CryptoUtil.keccak256(canonical1.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] digest2 = CryptoUtil.keccak256(canonical2.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        return verifyAndSlashEquivocation(
                validatorAddress, network, blockHeight,
                digest1, signature1, digest2, signature2, pubKeyBytes,
                evidenceDescription != null ? evidenceDescription : "Vote equivocation between " + blockHash1 + " and " + blockHash2 + " at height " + blockHeight
        );
    }

    public List<String> detectInvalidProposal(Block block) {
        List<String> violations = new ArrayList<>();
        if (block == null) return violations;
        if (block.getMerkleRoot() == null || block.getMerkleRoot().isBlank()) violations.add("NULL_MERKLE_ROOT");
        if (block.getBlockHash() == null || block.getBlockHash().isBlank()) violations.add("NULL_BLOCK_HASH");
        if (block.getProposerAddress() == null || block.getProposerAddress().isBlank()) violations.add("NULL_PROPOSER");
        if (block.getTxCount() == null || block.getTxCount() < 0) violations.add("NEGATIVE_TX_COUNT");
        if (block.getTimestamp() == null || block.getTimestamp() <= 0) violations.add("INVALID_TIMESTAMP");
        if (block.getSlotNumber() == null || block.getSlotNumber() <= 0) violations.add("INVALID_SLOT");
        return violations;
    }

    @Transactional
    public SlashEvent slash(String validatorAddress,
                            String network,
                            SlashReason reason,
                            SlashSeverity severity,
                            Long blockHeight,
                            String evidence) {
        if (network == null) network = defaultNetwork;
        Optional<Validator> vopt = validatorRepository.findByAddressAndNetwork(validatorAddress, network);
        if (vopt.isEmpty()) {
            log.warn("slash: validator not found {} @ {}", validatorAddress, network);
            return null;
        }
        Validator v = vopt.get();
        long repBefore = (v.getReliabilityScoreScaled() == null) ? 0L : v.getReliabilityScoreScaled();
        BigDecimal slashAmount = BigDecimal.ZERO;

        if (severity == SlashSeverity.MINOR) {
            long newScaled = (long) (repBefore * 0.95d);
            v.setReliabilityScoreScaled(newScaled);
        } else if (severity == SlashSeverity.MEDIUM) {
            v.setReliabilityScoreScaled(0L);
            BigDecimal staked = (v.getStakedAmount() == null) ? BigDecimal.ZERO : v.getStakedAmount();
            slashAmount = staked.multiply(BigDecimal.valueOf(2)).divide(BigDecimal.valueOf(100));
            v.setStakedAmount(staked.subtract(slashAmount));
            v.setJailedUntil(System.currentTimeMillis() + (50L * 15000L));
            v.setStatus(ValidatorStatus.JAILED);
        } else if (severity == SlashSeverity.SEVERE) {
            v.setReliabilityScoreScaled(0L);
            BigDecimal staked = (v.getStakedAmount() == null) ? BigDecimal.ZERO : v.getStakedAmount();
            slashAmount = staked.multiply(BigDecimal.valueOf(10)).divide(BigDecimal.valueOf(100));
            v.setStakedAmount(staked.subtract(slashAmount));
            v.setJailedUntil(System.currentTimeMillis() + (200L * 15000L));
            v.setStatus(ValidatorStatus.JAILED);
        }

        if (v.getStakedAmount() == null) v.setStakedAmount(BigDecimal.ZERO);
        if (v.getStakedAmount().compareTo(BigDecimal.valueOf(minimumStake)) < 0) {
            v.setStatus(ValidatorStatus.SLASHED);
            log.warn("Validator {} permanently slashed (below min stake)", validatorAddress);
        }

        validatorRepository.save(v);

        // Burn slashed coins from Staking Escrow Account
        if (accountRepository != null && slashAmount.compareTo(BigDecimal.ZERO) > 0) {
            try {
                String escrowAddr = WalletService.STAKING_ESCROW_ADDRESS;
                Optional<com.m3rwallet.entity.Account> escrowOpt = accountRepository.findByNetworkAndAddress(network, escrowAddr);
                if (escrowOpt.isPresent()) {
                    com.m3rwallet.entity.Account escrow = escrowOpt.get();
                    java.math.BigInteger curBal = new java.math.BigInteger(escrow.getBalance());
                    java.math.BigInteger burnAmt = slashAmount.toBigInteger();
                    java.math.BigInteger newBal = curBal.compareTo(burnAmt) >= 0 ? curBal.subtract(burnAmt) : java.math.BigInteger.ZERO;
                    escrow.setBalance(newBal.toString());
                    accountRepository.save(escrow);
                    log.info("[SLASH BURN] Burned {} locked stake from staking escrow {} (remaining={})",
                            slashAmount, escrowAddr, newBal);
                }
            } catch (Exception e) {
                log.warn("[SLASH BURN] Failed to burn slashed stake from escrow: {}", e.getMessage());
            }
        }

        // mark weights stale
        try {
            List<ValidatorWeight> weights = validatorWeightRepository.findByValidatorAddressAndNetwork(validatorAddress, network);
            if (weights != null && !weights.isEmpty()) {
                for (ValidatorWeight w : weights) w.setIsStale(true);
                validatorWeightRepository.saveAll(weights);
            }
        } catch (Exception e) {
            log.warn("Failed to mark validator weights stale: {}", e.getMessage());
        }

        SlashEvent ev = SlashEvent.builder()
                .validatorAddress(validatorAddress)
                .network(network)
                .slashReason(reason)
                .severity(severity)
                .stakeSlashed(slashAmount)
                .reputationBefore(repBefore)
                .blockHeight(blockHeight)
                .evidence(evidence)
                .build();
        SlashEvent saved = slashEventRepository.save(ev);

        log.info("Slashed validator {} | reason: {} | severity: {} | stake burned: {} | rep before: {}",
                validatorAddress, reason, severity, slashAmount, repBefore);
        return saved;
    }

    @Transactional
    public boolean releaseFromJail(String validatorAddress, String network) {
        if (network == null) network = defaultNetwork;
        Optional<Validator> vopt = validatorRepository.findByAddressAndNetwork(validatorAddress, network);
        if (vopt.isEmpty()) return false;
        Validator v = vopt.get();
        if (v.getStatus() != ValidatorStatus.JAILED) return false;
        Long jailedUntil = v.getJailedUntil();
        long now = System.currentTimeMillis();
        if (jailedUntil != null && jailedUntil > now) return false;
        v.setStatus(ValidatorStatus.ACTIVE);
        v.setJailedUntil(null);
        validatorRepository.save(v);
        log.info("Validator {} released from jail", validatorAddress);
        return true;
    }

    @Scheduled(fixedRate = 30000)
    public void checkAndReleaseJailedValidators() {
        try {
            List<Validator> jailed = validatorRepository.findByStatus(ValidatorStatus.JAILED);
            int released = 0;
            if (jailed != null) {
                for (Validator v : jailed) {
                    boolean r = false;
                    try { r = releaseFromJail(v.getAddress(), v.getNetwork()); } catch (Exception e) { log.warn("releaseFromJail failed: {}", e.getMessage()); }
                    if (r) released++;
                }
            }
            if (released > 0) log.info("Released {} jailed validators", released);
        } catch (Exception e) {
            log.warn("checkAndReleaseJailedValidators failed: {}", e.getMessage());
        }
    }

    public List<SlashEvent> getSlashHistory(String validatorAddress, String network) {
        if (network == null) network = defaultNetwork;
        return slashEventRepository.findByValidatorAddressAndNetworkOrderByCreatedAtDesc(validatorAddress, network);
    }

    public boolean canParticipate(String validatorAddress, String network) {
        if (network == null) network = defaultNetwork;
        Optional<Validator> vopt = validatorRepository.findByAddressAndNetwork(validatorAddress, network);
        if (vopt.isEmpty()) return false;
        Validator v = vopt.get();
        if (v.getStatus() != ValidatorStatus.ACTIVE) return false;
        if (v.getStakedAmount() == null) return false;
        if (v.getStakedAmount().compareTo(BigDecimal.valueOf(minimumStake)) < 0) return false;
        Long jailedUntil = v.getJailedUntil();
        long now = System.currentTimeMillis();
        return jailedUntil == null || jailedUntil < now;
    }
}
