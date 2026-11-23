package com.m3rwallet.service;

import com.m3rwallet.entity.Account;
import com.m3rwallet.entity.Escrow;
import com.m3rwallet.entity.Transaction;
import com.m3rwallet.entity.Validator;
import com.m3rwallet.util.AddressUtil;
import com.m3rwallet.util.CryptoUtil;
import com.m3rwallet.util.TxDecoder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.apache.commons.codec.binary.Hex;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class WalletService {
    public static final String STAKING_ESCROW_ADDRESS = "0000000000000000000000000000000000000001";

    public record VerifiedTxInfo(String senderAddress, BigInteger nonce) {}

    private static final int TX_HASH_LOCK_STRIPES = 4096;
    private final Object[] txHashLocks = createTxHashLocks();

    private final AccountService accountService;
    private final TransactionService transactionService;
    private final EscrowService escrowService;
    private final TxLedgerService txLedgerService;
    private final NodeIdentityService nodeIdentityService;

    @Autowired(required = false)
    private MempoolService mempoolService;

    @Autowired(required = false)
    private FeeDistributionService feeDistributionService;

    @Autowired(required = false)
    private com.m3rwallet.repository.TransactionRepository transactionRepository;

    @Autowired(required = false)
    private com.m3rwallet.repository.ValidatorRepository validatorRepository;

    @Autowired(required = false)
    private com.m3rwallet.repository.ValidatorWeightRepository validatorWeightRepository;

    @Value("${app.validator.minimum-stake:1000}")
    private long minimumStake = 1000L;

    public void setValidatorRepository(com.m3rwallet.repository.ValidatorRepository validatorRepository) {
        this.validatorRepository = validatorRepository;
    }

    public void setValidatorWeightRepository(com.m3rwallet.repository.ValidatorWeightRepository validatorWeightRepository) {
        this.validatorWeightRepository = validatorWeightRepository;
    }

    public void setMinimumStake(long minimumStake) {
        this.minimumStake = minimumStake;
    }

    @Value("${app.broadcast-fee:100}")
    private long broadcastFee;

    @Value("${app.percent-fee-bps:100}")
    private int percentFeeBps;

    @Value("${app.faucet.max-amount:100000}")
    private long maxFaucetAmount;

    @Value("${app.genesis-address}")
    private String genesisAddress;

    private String getThisNodeAddress() {
        return nodeIdentityService.getAddressOrUnknown();
    }

    @Transactional
    public void initializeNetworks() {
        String genesisHex = AddressUtil.decodeBase58ToHex20(genesisAddress);
        if (genesisHex != null) {
            BigInteger genesisBalance = new BigInteger("100000000"); // 1,000,000 BDT
            for (String network : new String[]{"mainnet", "testnet", "legacy"}) {
                accountService.initializeGenesis(network, genesisHex, genesisBalance);
            }
        } else {
            log.error("[GENESIS] Failed to resolve genesis address");
        }
    }

    public Account getAccountInfo(String network, String addr) {
        String normalizedAddr = AddressUtil.resolveToHex20(addr);
        String rawAddr = addr == null ? null : addr.trim();
        if ((normalizedAddr == null || normalizedAddr.isEmpty()) && (rawAddr == null || rawAddr.isEmpty())) {
            return null;
        }

        Account account = normalizedAddr == null ? null : accountService.getAccount(network, normalizedAddr);
        if (account == null && rawAddr != null && !rawAddr.equalsIgnoreCase(normalizedAddr)) {
            account = accountService.getAccount(network, rawAddr);
        }
        String loggedAddress = account != null ? account.getAddress() : (normalizedAddr != null ? normalizedAddr : rawAddr);
        log.info("[ACCOUNT][{}] {} => balance={} nonce={}", network, loggedAddress,
                account != null ? account.getBalance() : "0",
                account != null ? account.getNonce() : "0");
        return account;
    }

    public long getBroadcastFee() {
        return broadcastFee;
    }

    public int getPercentFeeBps() {
        return percentFeeBps;
    }

    @Transactional
    public void executeFaucet(String network, String addr, BigInteger requestedAmount) {
        String normalizedAddr = AddressUtil.resolveToHex20(addr);
        if (normalizedAddr == null || normalizedAddr.isBlank()) {
            throw new IllegalArgumentException("Invalid address");
        }

        BigInteger maxAmount = BigInteger.valueOf(maxFaucetAmount);
        BigInteger amount = requestedAmount.compareTo(maxAmount) > 0 ? maxAmount : requestedAmount;

        Account state = accountService.getAccountForUpdate(network, normalizedAddr);
        if (state == null) {
            state = new Account();
            state.setBalance("0");
            state.setNonce(0L);
        }
        BigInteger currentBal = new BigInteger(state.getBalance());
        BigInteger newBal = currentBal.add(amount);
        accountService.updateAccountInPlace(state, network, normalizedAddr, newBal, state.getNonce());
        log.info("[FAUCET][{}] {} += {} => {}", network, normalizedAddr, amount, newBal);
    }

    @Transactional
    public String submitTransaction(String network, String rawTxHex, String pubKeyCompressedHex) {
        return executeTransaction(network, rawTxHex, pubKeyCompressedHex);
    }

    @Transactional(readOnly = true)
    public String validateTransaction(String network, String rawTxHex, String pubKeyCompressedHex) {
        TxDecoder.ParsedTx tx = parseAndVerifyTransaction(rawTxHex, pubKeyCompressedHex);
        String txHash = computeTxHash(rawTxHex);
        validateTransactionState(network, tx, txHash);
        return txHash;
    }

    public VerifiedTxInfo getVerifiedTransactionInfo(String rawTxHex, String pubKeyCompressedHex) {
        TxDecoder.ParsedTx tx = parseAndVerifyTransaction(rawTxHex, pubKeyCompressedHex);
        return new VerifiedTxInfo(tx.getFromAddr20(), tx.getNonce());
    }

    public long getCurrentNonce(String network, String senderAddress) {
        Account account = accountService.getAccount(network, senderAddress);
        return account == null || account.getNonce() == null ? 0L : account.getNonce();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String executeTransaction(String network, String rawTxHex, String pubKeyCompressedHex) {
        return executeTransaction(network, rawTxHex, pubKeyCompressedHex, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String executeTransaction(String network, String rawTxHex, String pubKeyCompressedHex, String broadcasterAddress) {
        TxDecoder.ParsedTx tx = parseAndVerifyTransaction(rawTxHex, pubKeyCompressedHex);
        String txHash = computeTxHash(rawTxHex);
        synchronized (lockForTxHash(network, txHash)) {
            return executeTransactionLocked(network, rawTxHex, pubKeyCompressedHex, broadcasterAddress, tx, txHash);
        }
    }

    private String executeTransactionLocked(String network, String rawTxHex, String pubKeyCompressedHex,
                                            String broadcasterAddress, TxDecoder.ParsedTx tx, String txHash) {
        // ---- Replay protection (global by hash) ----
        try {
            if (transactionRepository != null && transactionRepository.existsByHash(txHash)) {
                log.info("[EXECUTE] Transaction {} already processed", txHash);
                return txHash; // idempotent: already processed
            }
        } catch (Exception e) {
            log.warn("Replay protection check failed (non-fatal): {}", e.getMessage());
        }

        // ---- Duplicate check ----
        Transaction existingTx = transactionService.getTx(network, txHash);
        if (existingTx != null) {
            return txHash; // Already known — idempotent
        }

        // ---- Load sender account ----
        Account fromState = accountService.getAccountForUpdate(network, tx.getFromAddr20());
        if (fromState == null) {
            fromState = new Account();
            fromState.setBalance("0");
            fromState.setNonce(0L);
        }

        BigInteger nonceFromUser = tx.getNonce();
        BigInteger expectedNonce = BigInteger.valueOf(fromState.getNonce()).add(BigInteger.ONE);
        if (!nonceFromUser.equals(expectedNonce)) {
            throw new IllegalArgumentException(
                    "Invalid nonce (tx=" + nonceFromUser + ", expected=" + expectedNonce
                            + ", ledger=" + fromState.getNonce() + ")");
        }

        BigInteger currentBal = new BigInteger(fromState.getBalance());
        long now = System.currentTimeMillis();

        String senderAddress = tx.getFromAddr20();
        String recipientAddress = tx.getParsedPayload() != null ? tx.getParsedPayload().getToAddr() : null;
        if (recipientAddress == null && tx.getParsedPayload() != null) {
            recipientAddress = tx.getParsedPayload().getSeller();
        }
        if (tx.getType() == TxDecoder.TYPE_STAKE || tx.getType() == TxDecoder.TYPE_UNSTAKE) {
            recipientAddress = STAKING_ESCROW_ADDRESS;
        }
        BigInteger amount = tx.getParsedPayload() != null && tx.getParsedPayload().getAmount() != null
                ? tx.getParsedPayload().getAmount()
                : BigInteger.ZERO;

        // === BLOCKCHAIN: Split the actual signed transaction fee ===
        long broadcastFee = 0L;
        long consensusFee = 0L;
        long totalFee = tx.getFee().longValueExact();
        try {
            if (feeDistributionService != null) {
                var fees = feeDistributionService.splitTotalFee(totalFee);
                broadcastFee = fees.broadcastFee();
                consensusFee = fees.consensusFee();
                totalFee     = fees.totalFee();
                log.debug("Fees: total={} broadcast={} consensus={}",
                        totalFee, broadcastFee, consensusFee);
            }
        } catch (Exception e) {
            log.warn("Fee calc error (non-fatal): {}", e.getMessage());
        }
        // === END BLOCKCHAIN ===

        String executedTxHash = executeParsedTransaction(network, tx, txHash, fromState, currentBal, nonceFromUser, now);

        // === BLOCKCHAIN: Add to mempool; fee rewards are paid after block finalization ===
        try {
            if (mempoolService != null) {
                String broadcaster = (broadcasterAddress == null || broadcasterAddress.isBlank())
                        ? getThisNodeAddress()
                        : broadcasterAddress;

                MempoolService.PendingTx pendingTx =
                        new MempoolService.PendingTx(
                                txHash,               // String txHash
                                senderAddress,        // String senderAddress
                                recipientAddress,     // String recipientAddress
                                amount.toString(),    // String value (BigInteger -> String)
                                totalFee,             // long fee
                                broadcastFee,         // long broadcastFee
                                consensusFee,         // long consensusFee
                                nonceFromUser.longValueExact(), // long nonce
                                broadcaster,          // String broadcasterAddress
                                network,              // String network
                                System.currentTimeMillis(), // long receivedAt
                                rawTxHex              // String rawTxHex
                        );

                boolean added = mempoolService.addTransaction(pendingTx);
                log.debug("Tx {} {} mempool",
                        txHash, added ? "added to" : "already in");
            }
        } catch (Exception e) {
            // MUST NOT affect tx result
            log.warn("Mempool/fee error (non-fatal): {}", e.getMessage());
        }
        // === END BLOCKCHAIN ===

        return executedTxHash;
    }

    private TxDecoder.ParsedTx parseAndVerifyTransaction(String rawTxHex, String pubKeyCompressedHex) {
        TxDecoder.ParsedTx tx = TxDecoder.parseTx(rawTxHex);

        if (!tx.isValid()) {
            throw new IllegalArgumentException("Decode failed: " + tx.getError());
        }

        try {
            byte[] pubKeyBuffer = Hex.decodeHex(pubKeyCompressedHex);
            byte[] pubKeyHash = CryptoUtil.keccak256(pubKeyBuffer);
            byte[] derivedFromAddrBytes = Arrays.copyOfRange(pubKeyHash, 12, 32);
            String derivedFromAddr = Hex.encodeHexString(derivedFromAddrBytes);

            if (!derivedFromAddr.equals(tx.getFromAddr20())) {
                throw new IllegalArgumentException("Invalid public key (derived address mismatch).");
            }

            byte[] msgHashBytes = CryptoUtil.keccak256(tx.getEncodeForSigning());
            boolean validSig = CryptoUtil.verifySignature(msgHashBytes, tx.getSignature(), pubKeyBuffer);

            if (!validSig) {
                throw new IllegalArgumentException("Digital signature verification failed.");
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("Cryptographic verification failed: " + e.getMessage());
        }

        return tx;
    }

    private String computeTxHash(String rawTxHex) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(Hex.decodeHex(rawTxHex));
            return Hex.encodeHexString(hashBytes);
        } catch (Exception e) {
            throw new RuntimeException("Hashing failed.");
        }
    }

    private void validateTransactionState(String network, TxDecoder.ParsedTx tx, String txHash) {
        Transaction existingTx = transactionService.getTx(network, txHash);
        if (existingTx != null) {
            return;
        }

        Account fromState = accountService.getAccount(network, tx.getFromAddr20());
        if (fromState == null) {
            fromState = new Account();
            fromState.setBalance("0");
            fromState.setNonce(0L);
        }

        BigInteger nonceFromUser = tx.getNonce();
        BigInteger expectedNonce = BigInteger.valueOf(fromState.getNonce()).add(BigInteger.ONE);
        if (!nonceFromUser.equals(expectedNonce)) {
            throw new IllegalArgumentException(
                    "Invalid nonce (tx=" + nonceFromUser + ", expected=" + expectedNonce
                            + ", ledger=" + fromState.getNonce() + ")");
        }

        BigInteger currentBal = new BigInteger(fromState.getBalance());

        validateParsedTransactionState(network, tx, currentBal);
    }

    private void validateParsedTransactionState(String network, TxDecoder.ParsedTx tx, BigInteger currentBal) {
        if (tx.getType() == TxDecoder.TYPE_TRANSFER || tx.getType() == TxDecoder.TYPE_ESCROW_CREATE || tx.getType() == TxDecoder.TYPE_STAKE) {
            BigInteger totalCost = tx.getParsedPayload().getAmount().add(tx.getFee());
            if (currentBal.compareTo(totalCost) < 0) {
                throw new IllegalArgumentException("Insufficient funds");
            }
        }

        if (tx.getType() == TxDecoder.TYPE_ESCROW_CREATE) {
            Escrow existingEscrow = escrowService.getEscrow(network, tx.getParsedPayload().getEscrowId());
            if (existingEscrow != null) {
                throw new IllegalArgumentException("Escrow ID exists");
            }
            return;
        }

        if (tx.getType() == TxDecoder.TYPE_ESCROW_RELEASE || tx.getType() == TxDecoder.TYPE_ESCROW_REFUND) {
            String escrowId = tx.getParsedPayload().getEscrowId();
            Escrow escrow = escrowService.getEscrow(network, escrowId);
            if (escrow == null) {
                throw new IllegalArgumentException("Escrow not found");
            }

            if (currentBal.compareTo(tx.getFee()) < 0) {
                throw new IllegalArgumentException("Insufficient fee");
            }

            if (tx.getType() == TxDecoder.TYPE_ESCROW_RELEASE) {
                if (!tx.getFromAddr20().equals(escrow.getBuyer())
                        && !tx.getFromAddr20().equals(escrow.getArbiter())) {
                    throw new IllegalArgumentException("Unauthorized");
                }
                if (!tx.getParsedPayload().getToAddr().equals(escrow.getSeller())
                        || !tx.getParsedPayload().getAmount().toString().equals(escrow.getAmount())) {
                    throw new IllegalArgumentException("Release data mismatch");
                }
            } else {
                if (!tx.getFromAddr20().equals(escrow.getSeller())
                        && !tx.getFromAddr20().equals(escrow.getArbiter())) {
                    throw new IllegalArgumentException("Unauthorized");
                }
                if (!tx.getParsedPayload().getToAddr().equals(escrow.getBuyer())
                        || !tx.getParsedPayload().getAmount().toString().equals(escrow.getAmount())) {
                    throw new IllegalArgumentException("Refund data mismatch");
                }
            }
            return;
        }

        if (tx.getType() == TxDecoder.TYPE_STAKE) {
            BigInteger stakeAmount = tx.getParsedPayload().getAmount();
            if (stakeAmount.compareTo(BigInteger.ZERO) <= 0) {
                throw new IllegalArgumentException("Stake amount must be positive");
            }
            String validatorBase58 = AddressUtil.encodeHex20ToBase58(tx.getFromAddr20());
            String effectiveValAddr = (validatorBase58 != null && !validatorBase58.isBlank())
                    ? validatorBase58 : tx.getFromAddr20();
            boolean exists = false;
            if (validatorRepository != null) {
                exists = validatorRepository.findByAddressAndNetwork(effectiveValAddr, network).isPresent()
                        || (validatorBase58 != null && validatorRepository.findByAddressAndNetwork(tx.getFromAddr20(), network).isPresent());
            }
            if (!exists && stakeAmount.compareTo(BigInteger.valueOf(minimumStake)) < 0) {
                throw new IllegalArgumentException("Stake below minimum requirement: " + stakeAmount + " (min " + minimumStake + ")");
            }
            return;
        }

        if (tx.getType() == TxDecoder.TYPE_UNSTAKE) {
            if (currentBal.compareTo(tx.getFee()) < 0) {
                throw new IllegalArgumentException("Insufficient fee");
            }
            String validatorBase58 = AddressUtil.encodeHex20ToBase58(tx.getFromAddr20());
            String effectiveValAddr = (validatorBase58 != null && !validatorBase58.isBlank())
                    ? validatorBase58 : tx.getFromAddr20();
            if (validatorRepository != null) {
                Optional<Validator> valOpt = validatorRepository.findByAddressAndNetwork(effectiveValAddr, network);
                if (valOpt.isEmpty() && validatorBase58 != null) {
                    valOpt = validatorRepository.findByAddressAndNetwork(tx.getFromAddr20(), network);
                }
                if (valOpt.isEmpty()) {
                    throw new IllegalArgumentException("No validator registered for: " + effectiveValAddr);
                }
                Validator v = valOpt.get();
                BigDecimal curStake = v.getStakedAmount() != null ? v.getStakedAmount() : BigDecimal.ZERO;
                if (curStake.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalArgumentException("Validator has zero stake to unstake");
                }
                BigInteger reqUnstake = tx.getParsedPayload() != null && tx.getParsedPayload().getAmount() != null
                        ? tx.getParsedPayload().getAmount() : BigInteger.ZERO;
                if (reqUnstake.compareTo(BigInteger.ZERO) > 0 && curStake.compareTo(new BigDecimal(reqUnstake)) < 0) {
                    throw new IllegalArgumentException("Requested unstake " + reqUnstake + " exceeds current stake " + curStake);
                }
            }
            return;
        }

        if (tx.getType() != TxDecoder.TYPE_TRANSFER) {
            throw new IllegalArgumentException("Unknown TxType: " + tx.getType());
        }
    }

    private String executeParsedTransaction(String network, TxDecoder.ParsedTx tx, String txHash,
                                            Account fromState, BigInteger currentBal,
                                            BigInteger nonceFromUser, long now) {

        // ====================================================================
        // TRANSFER (type = 0)
        // ====================================================================
        if (tx.getType() == 0) {
            BigInteger amount = tx.getParsedPayload().getAmount();
            BigInteger fee = tx.getFee();
            BigInteger totalCost = amount.add(fee);

            if (currentBal.compareTo(totalCost) < 0) {
                throw new IllegalArgumentException("Insufficient funds");
            }

                // Update sender
                fromState.setBalance(currentBal.subtract(totalCost).toString());
                fromState.setNonce(nonceFromUser.longValue());
                accountService.updateAccountInPlace(fromState, network, tx.getFromAddr20(),
                    new BigInteger(fromState.getBalance()), fromState.getNonce());

            // Update recipient
            String toAddr = tx.getParsedPayload().getToAddr();
            Account toState = accountService.getAccountForUpdate(network, toAddr);
            if (toState == null) {
                toState = new Account();
                toState.setBalance("0");
                toState.setNonce(0L);
            }
            BigInteger toCurBal = new BigInteger(toState.getBalance());
            accountService.updateAccountInPlace(toState, network, toAddr, toCurBal.add(amount), toState.getNonce());

            // Ledger: sender sees SEND, recipient sees RECEIVE
            String amtStr = amount.toString();
            String feeStr = fee.toString();
            txLedgerService.recordEntry(network, txHash,
                    tx.getFromAddr20(), "SEND",
                    amtStr, feeStr, tx.getFromAddr20(), toAddr, null, now);
            txLedgerService.recordEntry(network, txHash,
                    toAddr, "RECEIVE",
                    amtStr, "0", tx.getFromAddr20(), toAddr, null, now);

        // ====================================================================
        // ESCROW_CREATE (type = 1)
        // ====================================================================
        } else if (tx.getType() == 1) {
            BigInteger amount = tx.getParsedPayload().getAmount();
            BigInteger fee = tx.getFee();
            BigInteger totalCost = amount.add(fee);

            if (currentBal.compareTo(totalCost) < 0) {
                throw new IllegalArgumentException("Insufficient funds");
            }

            Escrow existingEscrow = escrowService.getEscrowForUpdate(
                    network, tx.getParsedPayload().getEscrowId());
            if (existingEscrow != null) {
                throw new IllegalArgumentException("Escrow ID exists");
            }

                // Deduct from buyer
                fromState.setBalance(currentBal.subtract(totalCost).toString());
                fromState.setNonce(nonceFromUser.longValue());
                accountService.updateAccountInPlace(fromState, network, tx.getFromAddr20(),
                    new BigInteger(fromState.getBalance()), fromState.getNonce());

            String buyer  = tx.getParsedPayload().getBuyer();
            String seller = tx.getParsedPayload().getSeller();
            String arbiter = tx.getParsedPayload().getArbiter();
            String escrowId = tx.getParsedPayload().getEscrowId();
            String amtStr = amount.toString();
            String feeStr = fee.toString();

            escrowService.setEscrow(
                    network, escrowId,
                    buyer, seller, arbiter,
                    amtStr,
                    java.util.Map.of(
                            "amount",  amtStr,
                            "buyer",   buyer,
                            "seller",  seller,
                            "arbiter", arbiter
                    )
            );

            // Ledger: buyer initiated the escrow
            txLedgerService.recordEntry(network, txHash,
                    buyer, "ESCROW_CREATE",
                    amtStr, feeStr, buyer, seller, escrowId, now);

            // Ledger: seller is informed that funds are now held in escrow for them
            txLedgerService.recordEntry(network, txHash,
                    seller, "ESCROW_RECEIVE",
                    amtStr, "0", buyer, seller, escrowId, now);

            // Ledger: arbiter is notified (zero-address guard is inside recordEntry)
            txLedgerService.recordEntry(network, txHash,
                    arbiter, "ESCROW_ARBITER",
                    amtStr, "0", buyer, seller, escrowId, now);

        // ====================================================================
        // ESCROW_RELEASE (type = 2)  — buyer or arbiter releases to seller
        // ====================================================================
        } else if (tx.getType() == 2) {
            String escrowId = tx.getParsedPayload().getEscrowId();
            Escrow escrow = escrowService.getEscrowForUpdate(network, escrowId);
            if (escrow == null) {
                throw new IllegalArgumentException("Escrow not found");
            }
            if (!tx.getFromAddr20().equals(escrow.getBuyer())
                    && !tx.getFromAddr20().equals(escrow.getArbiter())) {
                throw new IllegalArgumentException("Unauthorized");
            }
            if (!tx.getParsedPayload().getToAddr().equals(escrow.getSeller())
                    || !tx.getParsedPayload().getAmount().toString().equals(escrow.getAmount())) {
                throw new IllegalArgumentException("Release data mismatch");
            }

            BigInteger fee = tx.getFee();
            if (currentBal.compareTo(fee) < 0) {
                throw new IllegalArgumentException("Insufficient fee");
            }

                // Deduct fee from releasor
                fromState.setBalance(currentBal.subtract(fee).toString());
                fromState.setNonce(nonceFromUser.longValue());
                accountService.updateAccountInPlace(fromState, network, tx.getFromAddr20(),
                    new BigInteger(fromState.getBalance()), fromState.getNonce());

            // Credit seller
            String sellerAddr = tx.getParsedPayload().getToAddr();
                Account toState = accountService.getAccountForUpdate(network, sellerAddr);
            if (toState == null) {
                toState = new Account();
                toState.setBalance("0");
                toState.setNonce(0L);
            }
            BigInteger toCurBal = new BigInteger(toState.getBalance());
                accountService.updateAccountInPlace(toState, network, sellerAddr,
                    toCurBal.add(new BigInteger(escrow.getAmount())), toState.getNonce());

            escrowService.deleteEscrow(network, escrowId);

            String amtStr = escrow.getAmount();
            String feeStr = fee.toString();

            // Ledger: the releasor (buyer or arbiter) sees ESCROW_RELEASE
            txLedgerService.recordEntry(network, txHash,
                    tx.getFromAddr20(), "ESCROW_RELEASE",
                    amtStr, feeStr, tx.getFromAddr20(), sellerAddr, escrowId, now);

            // Ledger: seller sees the incoming payment
            txLedgerService.recordEntry(network, txHash,
                    sellerAddr, "ESCROW_RELEASE_RECEIVED",
                    amtStr, "0", tx.getFromAddr20(), sellerAddr, escrowId, now);

        // ====================================================================
        // ESCROW_REFUND (type = 3)  — seller or arbiter refunds to buyer
        // ====================================================================
        } else if (tx.getType() == 3) {
            String escrowId = tx.getParsedPayload().getEscrowId();
            Escrow escrow = escrowService.getEscrowForUpdate(network, escrowId);
            if (escrow == null) {
                throw new IllegalArgumentException("Escrow not found");
            }
            if (!tx.getFromAddr20().equals(escrow.getSeller())
                    && !tx.getFromAddr20().equals(escrow.getArbiter())) {
                throw new IllegalArgumentException("Unauthorized");
            }
            if (!tx.getParsedPayload().getToAddr().equals(escrow.getBuyer())
                    || !tx.getParsedPayload().getAmount().toString().equals(escrow.getAmount())) {
                throw new IllegalArgumentException("Refund data mismatch");
            }

            BigInteger fee = tx.getFee();
            if (currentBal.compareTo(fee) < 0) {
                throw new IllegalArgumentException("Insufficient fee");
            }

                // Deduct fee from refunder
                fromState.setBalance(currentBal.subtract(fee).toString());
                fromState.setNonce(nonceFromUser.longValue());
                accountService.updateAccountInPlace(fromState, network, tx.getFromAddr20(),
                    new BigInteger(fromState.getBalance()), fromState.getNonce());

            // Credit buyer
            String buyerAddr = tx.getParsedPayload().getToAddr();
                Account toState = accountService.getAccountForUpdate(network, buyerAddr);
            if (toState == null) {
                toState = new Account();
                toState.setBalance("0");
                toState.setNonce(0L);
            }
            BigInteger toCurBal = new BigInteger(toState.getBalance());
                accountService.updateAccountInPlace(toState, network, buyerAddr,
                    toCurBal.add(new BigInteger(escrow.getAmount())), toState.getNonce());

            escrowService.deleteEscrow(network, escrowId);

            String amtStr = escrow.getAmount();
            String feeStr = fee.toString();

            // Ledger: the refunder (seller or arbiter) sees ESCROW_REFUND
            txLedgerService.recordEntry(network, txHash,
                    tx.getFromAddr20(), "ESCROW_REFUND",
                    amtStr, feeStr, tx.getFromAddr20(), buyerAddr, escrowId, now);

            // Ledger: buyer sees the incoming refund
            txLedgerService.recordEntry(network, txHash,
                    buyerAddr, "ESCROW_REFUND_RECEIVED",
                    amtStr, "0", tx.getFromAddr20(), buyerAddr, escrowId, now);

        // ====================================================================
        // STAKE (type = 4) — On-Chain Staking Transaction
        // ====================================================================
        } else if (tx.getType() == TxDecoder.TYPE_STAKE) {
            BigInteger amount = tx.getParsedPayload().getAmount();
            BigInteger fee = tx.getFee();
            BigInteger totalCost = amount.add(fee);

            if (currentBal.compareTo(totalCost) < 0) {
                throw new IllegalArgumentException("Insufficient funds");
            }

            // 1. Deduct stake + fee from sender's liquid account
            fromState.setBalance(currentBal.subtract(totalCost).toString());
            fromState.setNonce(nonceFromUser.longValue());
            accountService.updateAccountInPlace(fromState, network, tx.getFromAddr20(),
                    new BigInteger(fromState.getBalance()), fromState.getNonce());

            // 2. Lock stake in Staking Escrow Account
            String stakingEscrowAddr = STAKING_ESCROW_ADDRESS;
            Account escrowAccount = accountService.getAccountForUpdate(network, stakingEscrowAddr);
            if (escrowAccount == null) {
                escrowAccount = new Account();
                escrowAccount.setBalance("0");
                escrowAccount.setNonce(0L);
            }
            BigInteger escrowCurBal = new BigInteger(escrowAccount.getBalance());
            accountService.updateAccountInPlace(escrowAccount, network, stakingEscrowAddr,
                    escrowCurBal.add(amount), escrowAccount.getNonce());

            // 3. Register or update validator in validators table
            String validatorBase58 = AddressUtil.encodeHex20ToBase58(tx.getFromAddr20());
            String effectiveValAddr = (validatorBase58 != null && !validatorBase58.isBlank())
                    ? validatorBase58 : tx.getFromAddr20();

            Optional<Validator> valOpt = Optional.empty();
            if (validatorRepository != null) {
                valOpt = validatorRepository.findByAddressAndNetwork(effectiveValAddr, network);
                if (valOpt.isEmpty() && validatorBase58 != null) {
                    valOpt = validatorRepository.findByAddressAndNetwork(tx.getFromAddr20(), network);
                }
            }

            Validator v;
            if (valOpt.isPresent()) {
                v = valOpt.get();
                BigDecimal oldStake = v.getStakedAmount() != null ? v.getStakedAmount() : BigDecimal.ZERO;
                BigDecimal newStake = oldStake.add(new BigDecimal(amount));
                v.setStakedAmount(newStake);
                v.setStatus(Validator.ValidatorStatus.ACTIVE);
                v.setUnbondingStartAt(null);
                v.setJailedUntil(null);
            } else {
                v = Validator.builder()
                        .address(effectiveValAddr)
                        .network(network)
                        .stakedAmount(new BigDecimal(amount))
                        .reliabilityScoreScaled(0L)
                        .totalProposals(0L)
                        .successfulProposals(0L)
                        .corruptedProposals(0L)
                        .status(Validator.ValidatorStatus.ACTIVE)
                        .registeredAt(now)
                        .build();
            }
            if (validatorRepository != null) {
                validatorRepository.save(v);
            }

            String amtStr = amount.toString();
            String feeStr = fee.toString();

            // 4. Ledger: sender sees STAKE, escrow sees STAKE_DEPOSIT
            txLedgerService.recordEntry(network, txHash,
                    tx.getFromAddr20(), "STAKE",
                    amtStr, feeStr, tx.getFromAddr20(), stakingEscrowAddr, null, now);
            txLedgerService.recordEntry(network, txHash,
                    stakingEscrowAddr, "STAKE_DEPOSIT",
                    amtStr, "0", tx.getFromAddr20(), stakingEscrowAddr, null, now);

            log.info("[STAKE][{}] Address {} staked {} coins. Validator status: ACTIVE, stakedAmount={}",
                    network, effectiveValAddr, amount, v.getStakedAmount());

        // ====================================================================
        // UNSTAKE (type = 5) — On-Chain Staking Withdrawal
        // ====================================================================
        } else if (tx.getType() == TxDecoder.TYPE_UNSTAKE) {
            BigInteger fee = tx.getFee();
            if (currentBal.compareTo(fee) < 0) {
                throw new IllegalArgumentException("Insufficient fee");
            }

            String validatorBase58 = AddressUtil.encodeHex20ToBase58(tx.getFromAddr20());
            String effectiveValAddr = (validatorBase58 != null && !validatorBase58.isBlank())
                    ? validatorBase58 : tx.getFromAddr20();

            Optional<Validator> valOpt = Optional.empty();
            if (validatorRepository != null) {
                valOpt = validatorRepository.findByAddressAndNetwork(effectiveValAddr, network);
                if (valOpt.isEmpty() && validatorBase58 != null) {
                    valOpt = validatorRepository.findByAddressAndNetwork(tx.getFromAddr20(), network);
                }
            }
            if (valOpt.isEmpty()) {
                throw new IllegalArgumentException("No validator registered for: " + effectiveValAddr);
            }
            Validator v = valOpt.get();
            BigDecimal curStake = v.getStakedAmount() != null ? v.getStakedAmount() : BigDecimal.ZERO;
            BigInteger requestedAmount = tx.getParsedPayload() != null && tx.getParsedPayload().getAmount() != null
                    ? tx.getParsedPayload().getAmount() : BigInteger.ZERO;

            BigInteger unstakeAmount;
            if (requestedAmount.compareTo(BigInteger.ZERO) == 0 || requestedAmount.compareTo(curStake.toBigInteger()) >= 0) {
                unstakeAmount = curStake.toBigInteger();
            } else {
                unstakeAmount = requestedAmount;
            }

            BigDecimal remainingStake = curStake.subtract(new BigDecimal(unstakeAmount));
            v.setStakedAmount(remainingStake);
            if (remainingStake.compareTo(BigDecimal.valueOf(minimumStake)) < 0) {
                v.setStatus(Validator.ValidatorStatus.UNBONDING);
                v.setUnbondingStartAt(now);
            }
            if (validatorRepository != null) {
                validatorRepository.save(v);
            }

            // Deduct unstakeAmount from Staking Escrow Account
            String stakingEscrowAddr = STAKING_ESCROW_ADDRESS;
            Account escrowAccount = accountService.getAccountForUpdate(network, stakingEscrowAddr);
            if (escrowAccount != null) {
                BigInteger escrowCurBal = new BigInteger(escrowAccount.getBalance());
                BigInteger newEscrowBal = escrowCurBal.compareTo(unstakeAmount) >= 0
                        ? escrowCurBal.subtract(unstakeAmount) : BigInteger.ZERO;
                accountService.updateAccountInPlace(escrowAccount, network, stakingEscrowAddr,
                        newEscrowBal, escrowAccount.getNonce());
            }

            // Return unstaked amount to sender's liquid balance (minus tx fee)
            BigInteger newBal = currentBal.subtract(fee).add(unstakeAmount);
            fromState.setBalance(newBal.toString());
            fromState.setNonce(nonceFromUser.longValue());
            accountService.updateAccountInPlace(fromState, network, tx.getFromAddr20(),
                    newBal, fromState.getNonce());

            String amtStr = unstakeAmount.toString();
            String feeStr = fee.toString();

            // Ledger: sender sees UNSTAKE, escrow sees UNSTAKE_RETURN
            txLedgerService.recordEntry(network, txHash,
                    tx.getFromAddr20(), "UNSTAKE",
                    amtStr, feeStr, tx.getFromAddr20(), stakingEscrowAddr, null, now);
            txLedgerService.recordEntry(network, txHash,
                    stakingEscrowAddr, "UNSTAKE_RETURN",
                    amtStr, "0", stakingEscrowAddr, tx.getFromAddr20(), null, now);

            log.info("[UNSTAKE][{}] Address {} unstaked {}. Remaining stake: {}, status: {}",
                    network, effectiveValAddr, unstakeAmount, v.getStakedAmount(), v.getStatus());

        } else {
            throw new IllegalArgumentException("Unknown TxType: " + tx.getType());
        }

        // ---- Persist transaction status ----
        transactionService.setTx(network, txHash, "CONFIRMED");
        log.info("[SUBMIT][{}] Accepted: {}", network, txHash);
        return txHash;
    }

    public String getTxStatus(String network, String txHash) {
        Transaction tx = transactionService.getTx(network, txHash);
        return tx != null ? tx.getStatus() : "UNKNOWN";
    }

    private Object lockForTxHash(String network, String txHash) {
        int index = Math.floorMod(Objects.hash(network, txHash), txHashLocks.length);
        return txHashLocks[index];
    }

    private static Object[] createTxHashLocks() {
        Object[] locks = new Object[TX_HASH_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }
}
