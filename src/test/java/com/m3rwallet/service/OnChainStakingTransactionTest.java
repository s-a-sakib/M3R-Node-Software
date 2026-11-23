package com.m3rwallet.service;

import com.m3rwallet.entity.Account;
import com.m3rwallet.entity.SlashEvent;
import com.m3rwallet.entity.Validator;
import com.m3rwallet.repository.AccountRepository;
import com.m3rwallet.repository.BlockRepository;
import com.m3rwallet.repository.SlashEventRepository;
import com.m3rwallet.repository.TransactionRepository;
import com.m3rwallet.repository.ValidatorRepository;
import com.m3rwallet.repository.ValidatorWeightRepository;
import com.m3rwallet.util.AddressUtil;
import com.m3rwallet.util.CryptoUtil;
import com.m3rwallet.util.TxDecoder;
import org.apache.commons.codec.binary.Hex;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECParameterSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Comprehensive test suite verifying Solution 3: On-Chain Staking Transactions.
 * Tests signed STAKE (type 4) and UNSTAKE (type 5) execution, balance locking into
 * Staking Escrow, validator entity state transitions, slashing burns from escrow,
 * and rejection of unauthorized or invalid stake transactions.
 */
public class OnChainStakingTransactionTest {

    private WalletService walletService;
    private AccountService mockAccountService;
    private TransactionService mockTxService;
    private EscrowService mockEscrowService;
    private TxLedgerService mockTxLedgerService;
    private NodeIdentityService mockNodeIdentityService;
    private TransactionRepository mockTxRepo;
    private ValidatorRepository mockValidatorRepo;
    private ValidatorWeightRepository mockValidatorWeightRepo;

    private byte[] testPrivKey;
    private byte[] testPubKeyCompressed;
    private byte[] testFromAddr20;
    private String testFromAddrHex;
    private String testValidatorBase58;

    private final String network = "mainnet";
    private final long minimumStake = 1000L;

    @BeforeEach
    void setup() {
        mockAccountService = Mockito.mock(AccountService.class);
        mockTxService = Mockito.mock(TransactionService.class);
        mockEscrowService = Mockito.mock(EscrowService.class);
        mockTxLedgerService = Mockito.mock(TxLedgerService.class);
        mockNodeIdentityService = Mockito.mock(NodeIdentityService.class);
        mockTxRepo = Mockito.mock(TransactionRepository.class);
        mockValidatorRepo = Mockito.mock(ValidatorRepository.class);
        mockValidatorWeightRepo = Mockito.mock(ValidatorWeightRepository.class);

        when(mockNodeIdentityService.getAddressOrUnknown()).thenReturn("node_broadcaster_addr");

        walletService = new WalletService(
                mockAccountService,
                mockTxService,
                mockEscrowService,
                mockTxLedgerService,
                mockNodeIdentityService
        );

        ReflectionTestUtils.setField(walletService, "transactionRepository", mockTxRepo);
        walletService.setValidatorRepository(mockValidatorRepo);
        walletService.setValidatorWeightRepository(mockValidatorWeightRepo);
        walletService.setMinimumStake(minimumStake);

        // Generate test secp256k1 keypair
        ECParameterSpec spec = ECNamedCurveTable.getParameterSpec("secp256k1");
        testPrivKey = new byte[32];
        new SecureRandom().nextBytes(testPrivKey);
        BigInteger d = new BigInteger(1, testPrivKey);
        org.bouncycastle.math.ec.ECPoint q = spec.getG().multiply(d).normalize();
        testPubKeyCompressed = q.getEncoded(true);

        // Derive 20-byte address from keccak256
        byte[] pubHash = CryptoUtil.keccak256(testPubKeyCompressed);
        testFromAddr20 = Arrays.copyOfRange(pubHash, 12, 32);
        testFromAddrHex = Hex.encodeHexString(testFromAddr20);
        testValidatorBase58 = AddressUtil.encodeHex20ToBase58(testFromAddrHex);
    }

    private String buildTx(int type, byte[] payloadBytes, long fee, long nonce, int chainId) {
        try {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(new byte[]{0x00, 0x01}); // version 1
            body.write(java.nio.ByteBuffer.allocate(4).putInt(chainId).array());
            body.write(type);
            body.write(java.nio.ByteBuffer.allocate(8).putLong(nonce).array());
            body.write(java.nio.ByteBuffer.allocate(8).putLong(fee).array());
            body.write(java.nio.ByteBuffer.allocate(8).putLong(System.currentTimeMillis() / 1000L).array());
            body.write(testFromAddr20);

            // payload
            body.write(java.nio.ByteBuffer.allocate(4).putInt(payloadBytes.length).array());
            body.write(payloadBytes);

            // memo empty
            body.write(java.nio.ByteBuffer.allocate(4).putInt(0).array());
            // sigScheme = 1 (secp256k1)
            body.write(0x01);

            byte[] encodeForSigning = body.toByteArray();
            byte[] msgHash = CryptoUtil.keccak256(encodeForSigning);

            ECParameterSpec spec = ECNamedCurveTable.getParameterSpec("secp256k1");
            ECDomainParameters domain = new ECDomainParameters(spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
            ECDSASigner signer = new ECDSASigner();
            signer.init(true, new ECPrivateKeyParameters(new BigInteger(1, testPrivKey), domain));
            BigInteger[] sig = signer.generateSignature(msgHash);

            ASN1EncodableVector v = new ASN1EncodableVector();
            v.add(new ASN1Integer(sig[0]));
            v.add(new ASN1Integer(sig[1]));
            byte[] derSig = new DERSequence(v).getEncoded();

            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            raw.write(encodeForSigning);
            raw.write(java.nio.ByteBuffer.allocate(4).putInt(derSig.length).array());
            raw.write(derSig);

            return Hex.encodeHexString(raw.toByteArray());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private String buildStakeTx(long amount, long fee, long nonce) {
        try {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            payload.write(java.nio.ByteBuffer.allocate(8).putLong(amount).array());
            return buildTx(TxDecoder.TYPE_STAKE, payload.toByteArray(), fee, nonce, 1);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private String buildUnstakeTx(long amount, long fee, long nonce) {
        try {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            payload.write(java.nio.ByteBuffer.allocate(8).putLong(amount).array());
            return buildTx(TxDecoder.TYPE_UNSTAKE, payload.toByteArray(), fee, nonce, 1);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    @DisplayName("STAKE tx parsing: 8-byte and 28-byte payloads decode correctly")
    void testStakeTxParsing() throws Exception {
        // 8-byte payload
        String rawTxHex = buildStakeTx(10000L, 100L, 1L);
        TxDecoder.ParsedTx parsed = TxDecoder.parseTx(rawTxHex);
        assertTrue(parsed.isValid());
        assertEquals(TxDecoder.TYPE_STAKE, parsed.getType());
        assertEquals(BigInteger.valueOf(10000L), parsed.getParsedPayload().getAmount());
        assertEquals(testFromAddrHex, parsed.getParsedPayload().getToAddr());

        // 28-byte payload (toAddr20 + amount)
        byte[] targetAddr = new byte[20];
        Arrays.fill(targetAddr, (byte) 0xAA);
        ByteArrayOutputStream payload28 = new ByteArrayOutputStream();
        payload28.writeBytes(targetAddr);
        payload28.writeBytes(java.nio.ByteBuffer.allocate(8).putLong(15000L).array());
        String rawTx28 = buildTx(TxDecoder.TYPE_STAKE, payload28.toByteArray(), 100L, 1L, 1);
        TxDecoder.ParsedTx parsed28 = TxDecoder.parseTx(rawTx28);
        assertTrue(parsed28.isValid());
        assertEquals(BigInteger.valueOf(15000L), parsed28.getParsedPayload().getAmount());
        assertEquals(Hex.encodeHexString(targetAddr), parsed28.getParsedPayload().getToAddr());
    }

    @Test
    @DisplayName("UNSTAKE tx parsing: 0-byte (all) and 8-byte payloads decode correctly")
    void testUnstakeTxParsing() {
        // 8-byte payload
        String rawTx = buildUnstakeTx(5000L, 100L, 1L);
        TxDecoder.ParsedTx parsed = TxDecoder.parseTx(rawTx);
        assertTrue(parsed.isValid());
        assertEquals(TxDecoder.TYPE_UNSTAKE, parsed.getType());
        assertEquals(BigInteger.valueOf(5000L), parsed.getParsedPayload().getAmount());

        // 0-byte payload (unstake all)
        String rawTx0 = buildTx(TxDecoder.TYPE_UNSTAKE, new byte[0], 100L, 1L, 1);
        TxDecoder.ParsedTx parsed0 = TxDecoder.parseTx(rawTx0);
        assertTrue(parsed0.isValid());
        assertEquals(TxDecoder.TYPE_UNSTAKE, parsed0.getType());
        assertEquals(BigInteger.ZERO, parsed0.getParsedPayload().getAmount());
    }

    @Test
    @DisplayName("STAKE execution: locks funds into Staking Escrow and creates active Validator")
    void testValidStakeTransactionLocksFundsAndRegistersValidator() {
        Account senderAccount = new Account();
        senderAccount.setAddress(testFromAddrHex);
        senderAccount.setBalance("50000");
        senderAccount.setNonce(0L);

        Account escrowAccount = new Account();
        escrowAccount.setAddress(WalletService.STAKING_ESCROW_ADDRESS);
        escrowAccount.setBalance("0");
        escrowAccount.setNonce(0L);

        when(mockAccountService.getAccount(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockAccountService.getAccountForUpdate(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockAccountService.getAccountForUpdate(eq(network), eq(WalletService.STAKING_ESCROW_ADDRESS))).thenReturn(escrowAccount);
        when(mockValidatorRepo.findByAddressAndNetwork(anyString(), eq(network))).thenReturn(Optional.empty());

        long stakeAmount = 10000L;
        long fee = 100L;
        String rawTx = buildStakeTx(stakeAmount, fee, 1L);
        String pubKeyHex = Hex.encodeHexString(testPubKeyCompressed);

        String txHash = walletService.executeTransaction(network, rawTx, pubKeyHex);

        assertNotNull(txHash);

        // Verify sender balance was deducted: 50,000 - (10,000 + 100) = 39,900
        assertEquals("39900", senderAccount.getBalance());
        assertEquals(1L, senderAccount.getNonce());

        // Verify escrow account was credited 10,000
        verify(mockAccountService).updateAccountInPlace(
                eq(escrowAccount), eq(network), eq(WalletService.STAKING_ESCROW_ADDRESS),
                eq(BigInteger.valueOf(stakeAmount)), eq(0L));

        // Verify Validator entity was saved as ACTIVE with 10,000 staked
        ArgumentCaptor<Validator> valCaptor = ArgumentCaptor.forClass(Validator.class);
        verify(mockValidatorRepo).save(valCaptor.capture());
        Validator savedVal = valCaptor.getValue();
        assertEquals(Validator.ValidatorStatus.ACTIVE, savedVal.getStatus());
        assertEquals(BigDecimal.valueOf(stakeAmount), savedVal.getStakedAmount());

        // Verify ledger entries: STAKE for sender, STAKE_DEPOSIT for escrow
        verify(mockTxLedgerService).recordEntry(
                eq(network), eq(txHash), eq(testFromAddrHex), eq("STAKE"),
                eq(String.valueOf(stakeAmount)), eq(String.valueOf(fee)),
                eq(testFromAddrHex), eq(WalletService.STAKING_ESCROW_ADDRESS), isNull(), anyLong());
        verify(mockTxLedgerService).recordEntry(
                eq(network), eq(txHash), eq(WalletService.STAKING_ESCROW_ADDRESS), eq("STAKE_DEPOSIT"),
                eq(String.valueOf(stakeAmount)), eq("0"),
                eq(testFromAddrHex), eq(WalletService.STAKING_ESCROW_ADDRESS), isNull(), anyLong());
    }

    @Test
    @DisplayName("STAKE rejected if sender balance is insufficient for stake + fee")
    void testInsufficientFundsForStakeRejected() {
        Account senderAccount = new Account();
        senderAccount.setAddress(testFromAddrHex);
        senderAccount.setBalance("5000"); // only 5,000 balance
        senderAccount.setNonce(0L);

        when(mockAccountService.getAccount(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockAccountService.getAccountForUpdate(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);

        String rawTx = buildStakeTx(10000L, 100L, 1L);
        String pubKeyHex = Hex.encodeHexString(testPubKeyCompressed);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                walletService.executeTransaction(network, rawTx, pubKeyHex));
        assertTrue(ex.getMessage().contains("Insufficient funds"));
    }

    @Test
    @DisplayName("STAKE rejected if below minimum stake for new validator")
    void testStakeBelowMinimumRequirementRejected() {
        Account senderAccount = new Account();
        senderAccount.setAddress(testFromAddrHex);
        senderAccount.setBalance("50000");
        senderAccount.setNonce(0L);

        when(mockAccountService.getAccount(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockValidatorRepo.findByAddressAndNetwork(anyString(), eq(network))).thenReturn(Optional.empty());

        // Try to stake 500 when minimum is 1000
        String rawTx = buildStakeTx(500L, 100L, 1L);
        String pubKeyHex = Hex.encodeHexString(testPubKeyCompressed);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                walletService.validateTransaction(network, rawTx, pubKeyHex));
        assertTrue(ex.getMessage().contains("Stake below minimum requirement"));
    }

    @Test
    @DisplayName("STAKE top-up increases existing validator stake and escrow balance")
    void testStakeTopUpForExistingValidator() {
        Account senderAccount = new Account();
        senderAccount.setAddress(testFromAddrHex);
        senderAccount.setBalance("50000");
        senderAccount.setNonce(1L);

        Account escrowAccount = new Account();
        escrowAccount.setAddress(WalletService.STAKING_ESCROW_ADDRESS);
        escrowAccount.setBalance("10000");
        escrowAccount.setNonce(0L);

        Validator existingVal = Validator.builder()
                .address(testValidatorBase58)
                .network(network)
                .stakedAmount(BigDecimal.valueOf(10000L))
                .status(Validator.ValidatorStatus.ACTIVE)
                .build();

        when(mockAccountService.getAccount(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockAccountService.getAccountForUpdate(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockAccountService.getAccountForUpdate(eq(network), eq(WalletService.STAKING_ESCROW_ADDRESS))).thenReturn(escrowAccount);
        when(mockValidatorRepo.findByAddressAndNetwork(eq(testValidatorBase58), eq(network))).thenReturn(Optional.of(existingVal));

        // Top up 5,000 stake
        String rawTx = buildStakeTx(5000L, 100L, 2L);
        String pubKeyHex = Hex.encodeHexString(testPubKeyCompressed);

        walletService.executeTransaction(network, rawTx, pubKeyHex);

        assertEquals(BigDecimal.valueOf(15000L), existingVal.getStakedAmount());
        verify(mockAccountService).updateAccountInPlace(
                eq(escrowAccount), eq(network), eq(WalletService.STAKING_ESCROW_ADDRESS),
                eq(BigInteger.valueOf(15000L)), eq(0L));
    }

    @Test
    @DisplayName("UNSTAKE execution: returns locked funds, sets status to UNBONDING if stake depleted")
    void testValidUnstakeReturnsFundsAndUpdatesStatus() {
        Account senderAccount = new Account();
        senderAccount.setAddress(testFromAddrHex);
        senderAccount.setBalance("1000"); // Liquid balance before
        senderAccount.setNonce(1L);

        Account escrowAccount = new Account();
        escrowAccount.setAddress(WalletService.STAKING_ESCROW_ADDRESS);
        escrowAccount.setBalance("10000");
        escrowAccount.setNonce(0L);

        Validator existingVal = Validator.builder()
                .address(testValidatorBase58)
                .network(network)
                .stakedAmount(BigDecimal.valueOf(10000L))
                .status(Validator.ValidatorStatus.ACTIVE)
                .build();

        when(mockAccountService.getAccount(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockAccountService.getAccountForUpdate(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockAccountService.getAccountForUpdate(eq(network), eq(WalletService.STAKING_ESCROW_ADDRESS))).thenReturn(escrowAccount);
        when(mockValidatorRepo.findByAddressAndNetwork(eq(testValidatorBase58), eq(network))).thenReturn(Optional.of(existingVal));

        // Unstake all (10,000), fee 100
        String rawTx = buildUnstakeTx(10000L, 100L, 2L);
        String pubKeyHex = Hex.encodeHexString(testPubKeyCompressed);

        String txHash = walletService.executeTransaction(network, rawTx, pubKeyHex);
        assertNotNull(txHash);

        // Sender liquid balance: 1,000 - 100 (fee) + 10,000 (unstake) = 10,900
        assertEquals("10900", senderAccount.getBalance());
        assertEquals(2L, senderAccount.getNonce());

        // Staking escrow debited: 10,000 - 10,000 = 0
        verify(mockAccountService).updateAccountInPlace(
                eq(escrowAccount), eq(network), eq(WalletService.STAKING_ESCROW_ADDRESS),
                eq(BigInteger.ZERO), eq(0L));

        // Validator remaining stake 0 -> status changed to UNBONDING
        assertEquals(BigDecimal.ZERO, existingVal.getStakedAmount());
        assertEquals(Validator.ValidatorStatus.UNBONDING, existingVal.getStatus());
        assertNotNull(existingVal.getUnbondingStartAt());

        // Ledger entries: UNSTAKE and UNSTAKE_RETURN
        verify(mockTxLedgerService).recordEntry(
                eq(network), eq(txHash), eq(testFromAddrHex), eq("UNSTAKE"),
                eq("10000"), eq("100"),
                eq(testFromAddrHex), eq(WalletService.STAKING_ESCROW_ADDRESS), isNull(), anyLong());
        verify(mockTxLedgerService).recordEntry(
                eq(network), eq(txHash), eq(WalletService.STAKING_ESCROW_ADDRESS), eq("UNSTAKE_RETURN"),
                eq("10000"), eq("0"),
                eq(WalletService.STAKING_ESCROW_ADDRESS), eq(testFromAddrHex), isNull(), anyLong());
    }

    @Test
    @DisplayName("UNSTAKE rejected if sender is not a registered validator")
    void testUnstakeByNonValidatorRejected() {
        Account senderAccount = new Account();
        senderAccount.setAddress(testFromAddrHex);
        senderAccount.setBalance("10000");
        senderAccount.setNonce(0L);

        when(mockAccountService.getAccount(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockValidatorRepo.findByAddressAndNetwork(anyString(), eq(network))).thenReturn(Optional.empty());

        String rawTx = buildUnstakeTx(5000L, 100L, 1L);
        String pubKeyHex = Hex.encodeHexString(testPubKeyCompressed);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                walletService.validateTransaction(network, rawTx, pubKeyHex));
        assertTrue(ex.getMessage().contains("No validator registered"));
    }

    @Test
    @DisplayName("UNSTAKE rejected if requested amount exceeds current staked amount")
    void testUnstakeExceedingStakeRejected() {
        Account senderAccount = new Account();
        senderAccount.setAddress(testFromAddrHex);
        senderAccount.setBalance("10000");
        senderAccount.setNonce(0L);

        Validator existingVal = Validator.builder()
                .address(testValidatorBase58)
                .network(network)
                .stakedAmount(BigDecimal.valueOf(5000L))
                .status(Validator.ValidatorStatus.ACTIVE)
                .build();

        when(mockAccountService.getAccount(eq(network), eq(testFromAddrHex))).thenReturn(senderAccount);
        when(mockValidatorRepo.findByAddressAndNetwork(eq(testValidatorBase58), eq(network))).thenReturn(Optional.of(existingVal));

        // Try to unstake 10,000 when current stake is only 5,000
        String rawTx = buildUnstakeTx(10000L, 100L, 1L);
        String pubKeyHex = Hex.encodeHexString(testPubKeyCompressed);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                walletService.validateTransaction(network, rawTx, pubKeyHex));
        assertTrue(ex.getMessage().contains("exceeds current stake"));
    }

    @Test
    @DisplayName("Slashing burns slashed coins directly from Staking Escrow account")
    void testSlashBurnsFromStakingEscrow() {
        ValidatorRepository valRepo = Mockito.mock(ValidatorRepository.class);
        ValidatorWeightRepository valWeightRepo = Mockito.mock(ValidatorWeightRepository.class);
        SlashEventRepository slashRepo = Mockito.mock(SlashEventRepository.class);
        BlockRepository blockRepo = Mockito.mock(BlockRepository.class);
        AccountRepository accountRepo = Mockito.mock(AccountRepository.class);

        SlashDetectionService slashService = new SlashDetectionService(
                valRepo, valWeightRepo, slashRepo, blockRepo, 1000L, network
        );
        slashService.setAccountRepository(accountRepo);

        Validator val = Validator.builder()
                .address(testValidatorBase58)
                .network(network)
                .stakedAmount(BigDecimal.valueOf(10000L))
                .reliabilityScoreScaled(900000L)
                .status(Validator.ValidatorStatus.ACTIVE)
                .build();

        when(valRepo.findByAddressAndNetwork(eq(testValidatorBase58), eq(network))).thenReturn(Optional.of(val));

        Account escrowAccount = new Account();
        escrowAccount.setAddress(WalletService.STAKING_ESCROW_ADDRESS);
        escrowAccount.setBalance("10000");
        escrowAccount.setNonce(0L);
        when(accountRepo.findByNetworkAndAddress(eq(network), eq(WalletService.STAKING_ESCROW_ADDRESS)))
                .thenReturn(Optional.of(escrowAccount));

        // SEVERE slash = 10% of stake = 1,000 coins burned
        slashService.slash(
                testValidatorBase58,
                network,
                SlashEvent.SlashReason.DOUBLE_SIGN,
                SlashEvent.SlashSeverity.SEVERE,
                15L,
                "Double proposal in slot 15"
        );

        // Validator stake reduced by 10% (1,000) -> 9,000
        assertEquals(BigDecimal.valueOf(9000L), val.getStakedAmount());

        // Escrow account burned 1,000 -> 9,000 remaining
        assertEquals("9000", escrowAccount.getBalance());
        verify(accountRepo).save(escrowAccount);
    }
}
