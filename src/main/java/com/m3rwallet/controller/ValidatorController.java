package com.m3rwallet.controller;

import com.m3rwallet.entity.Validator;
import com.m3rwallet.entity.Validator.ValidatorStatus;
import com.m3rwallet.repository.ValidatorRepository;
import com.m3rwallet.service.SlashDetectionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/validator")
@Slf4j
public class ValidatorController {

    private final ValidatorRepository validatorRepository;
    private final SlashDetectionService slashDetectionService;
    private final String defaultNetwork;
    private final long minimumStake;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.m3rwallet.repository.AccountRepository accountRepository;

    public void setAccountRepository(com.m3rwallet.repository.AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    public ValidatorController(ValidatorRepository validatorRepository,
                               SlashDetectionService slashDetectionService,
                               @Value("${app.blockchain.network:mainnet}") String defaultNetwork,
                               @Value("${app.validator.minimum-stake:1000}") long minimumStake) {
        this.validatorRepository = validatorRepository;
        this.slashDetectionService = slashDetectionService;
        this.defaultNetwork = defaultNetwork;
        this.minimumStake = minimumStake;
    }

    @PostMapping("/register")
    @Transactional
    public ResponseEntity<?> register(@RequestBody Map<String, Object> body) {
        String address = (String) body.get("address");
        Number stakeNum = (Number) body.getOrDefault("stakedAmount", 0);
        String network = (String) body.getOrDefault("network", defaultNetwork);
        long staked = stakeNum == null ? 0L : stakeNum.longValue();
        if (address == null || address.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "address required"));
        }
        if (staked < minimumStake) {
            return ResponseEntity.badRequest().body(Map.of("message", "stakedAmount below minimum"));
        }

        if (accountRepository != null) {
            String hex20Addr = com.m3rwallet.util.AddressUtil.resolveToHex20(address);
            Optional<com.m3rwallet.entity.Account> accountOpt = Optional.empty();
            if (hex20Addr != null) {
                accountOpt = accountRepository.findByNetworkAndAddress(network, hex20Addr);
            }
            if (accountOpt.isEmpty()) {
                accountOpt = accountRepository.findByNetworkAndAddress(network, address);
            }
            if (accountOpt.isEmpty()) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Validator account does not exist on-chain"));
            }
            BigDecimal available = new BigDecimal(accountOpt.get().getBalance());
            BigDecimal stakeBd = BigDecimal.valueOf(staked);
            if (available.compareTo(stakeBd) < 0) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Insufficient on-chain balance to stake. Available: " + available + " Required: " + staked));
            }
            // Lock funds: deduct from account and credit to Staking Escrow
            com.m3rwallet.entity.Account acc = accountOpt.get();
            acc.setBalance(available.subtract(stakeBd).toString());
            accountRepository.save(acc);

            String escrowAddr = com.m3rwallet.service.WalletService.STAKING_ESCROW_ADDRESS;
            Optional<com.m3rwallet.entity.Account> escrowOpt = accountRepository.findByNetworkAndAddress(network, escrowAddr);
            com.m3rwallet.entity.Account escrowAcc = escrowOpt.orElseGet(() -> {
                com.m3rwallet.entity.Account na = new com.m3rwallet.entity.Account();
                na.setNetwork(network);
                na.setAddress(escrowAddr);
                na.setBalance("0");
                na.setNonce(0L);
                return na;
            });
            BigDecimal newEscrowBal = new BigDecimal(escrowAcc.getBalance()).add(stakeBd);
            escrowAcc.setBalance(newEscrowBal.toString());
            accountRepository.save(escrowAcc);
        }
        Optional<Validator> opt = validatorRepository.findByAddressAndNetwork(address, network);
        if (opt.isPresent()) {
            Validator v = opt.get();
            if (v.getStatus() == ValidatorStatus.ACTIVE) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "Already registered and active"));
            }
            v.setStatus(ValidatorStatus.ACTIVE);
            v.setStakedAmount(BigDecimal.valueOf(staked));
            v.setJailedUntil(null);
            validatorRepository.save(v);
            return ResponseEntity.ok(Map.of("message", "Re-activated"));
        }
        Validator v = new Validator();
        v.setAddress(address);
        v.setNetwork(network);
        v.setStakedAmount(BigDecimal.valueOf(staked));
        v.setStatus(ValidatorStatus.ACTIVE);
        v.setRegisteredAt(Instant.now().toEpochMilli());
        v.setReliabilityScoreScaled(0L);
        v.setTotalProposals(0L);
        v.setSuccessfulProposals(0L);
        v.setCorruptedProposals(0L);
        validatorRepository.save(v);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("message", "registered"));
    }

    @GetMapping("/{address}")
    public ResponseEntity<?> getValidator(@PathVariable String address,
                                          @RequestParam(required = false) String network) {
        String net = network == null ? defaultNetwork : network;
        Optional<Validator> opt = validatorRepository.findByAddressAndNetwork(address, net);
        if (opt.isEmpty()) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "not found"));
        Validator v = opt.get();
        boolean can = slashDetectionService.canParticipate(v.getAddress(), net);
        Map<String, Object> resp = new HashMap<>();
        resp.put("validator", v);
        resp.put("canParticipate", can);
        return ResponseEntity.ok(resp);
    }

    @GetMapping("/list")
    public ResponseEntity<?> listValidators(@RequestParam(required = false) String network) {
        String net = network == null ? defaultNetwork : network;
        List<Validator> list = validatorRepository.findByNetwork(net);
        Map<String, Object> resp = Map.of(
                "network", net,
                "count", list.size(),
                "validators", list
        );
        return ResponseEntity.ok(resp);
    }

    @GetMapping("/{address}/slashes")
    public ResponseEntity<?> getSlashes(@PathVariable String address,
                                       @RequestParam(required = false) String network) {
        String net = network == null ? defaultNetwork : network;
        return ResponseEntity.ok(slashDetectionService.getSlashHistory(address, net));
    }

    @PostMapping("/{address}/release")
    @Transactional
    public ResponseEntity<?> release(@PathVariable String address,
                                     @RequestParam(required = false) String network) {
        String net = network == null ? defaultNetwork : network;
        boolean released = slashDetectionService.releaseFromJail(address, net);
        return ResponseEntity.ok(Map.of("released", released));
    }

    @PostMapping("/slash/equivocation-proof")
    @Transactional
    public ResponseEntity<?> submitEquivocationProof(@RequestBody Map<String, Object> body) {
        try {
            String validatorAddress = (String) body.get("validatorAddress");
            String network = (String) body.getOrDefault("network", defaultNetwork);
            Number heightNum = (Number) body.get("blockHeight");
            Long blockHeight = heightNum != null ? heightNum.longValue() : null;
            String hexDigest1 = (String) body.get("digest1Hex");
            String hexSig1 = (String) body.get("signature1Hex");
            String hexDigest2 = (String) body.get("digest2Hex");
            String hexSig2 = (String) body.get("signature2Hex");
            String hexPubKey = (String) body.get("publicKeyHex");
            String blockHash1 = (String) body.get("blockHash1");
            String blockHash2 = (String) body.get("blockHash2");
            String evidence = (String) body.getOrDefault("evidence", "External equivocation proof");

            if (validatorAddress == null || hexSig1 == null || hexSig2 == null || hexPubKey == null) {
                return ResponseEntity.badRequest().body(Map.of("message", "Missing required proof parameters"));
            }

            byte[] s1 = org.apache.commons.codec.binary.Hex.decodeHex(hexSig1.trim());
            byte[] s2 = org.apache.commons.codec.binary.Hex.decodeHex(hexSig2.trim());
            byte[] pk = org.apache.commons.codec.binary.Hex.decodeHex(hexPubKey.trim());

            com.m3rwallet.entity.SlashEvent event;
            if (blockHash1 != null && blockHash2 != null) {
                event = slashDetectionService.verifyAndSlashVoteEquivocation(
                        validatorAddress, network, blockHeight, blockHash1, s1, blockHash2, s2, pk, evidence);
            } else if (hexDigest1 != null && hexDigest2 != null) {
                byte[] d1 = org.apache.commons.codec.binary.Hex.decodeHex(hexDigest1.trim());
                byte[] d2 = org.apache.commons.codec.binary.Hex.decodeHex(hexDigest2.trim());
                event = slashDetectionService.verifyAndSlashEquivocation(
                        validatorAddress, network, blockHeight, d1, s1, d2, s2, pk, evidence);
            } else {
                return ResponseEntity.badRequest().body(Map.of("message", "Must provide either (blockHash1, blockHash2) or (digest1Hex, digest2Hex)"));
            }

            if (event != null) {
                return ResponseEntity.ok(Map.of(
                        "status", "VERIFIED_AND_SLASHED",
                        "validatorAddress", validatorAddress,
                        "slashEventId", event.getId(),
                        "stakeBurned", event.getStakeSlashed() != null ? event.getStakeSlashed() : 0
                ));
            } else {
                return ResponseEntity.badRequest().body(Map.of(
                        "status", "REJECTED",
                        "message", "Cryptographic proof invalid or validator not found"
                ));
            }
        } catch (Exception e) {
            log.error("[EQUIVOCATION PROOF] Processing error: {}", e.getMessage());
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "message", e.getMessage()));
        }
    }
}
