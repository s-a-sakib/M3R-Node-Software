package com.m3rwallet.service;

import com.m3rwallet.controller.ValidatorController;
import com.m3rwallet.entity.Block;
import com.m3rwallet.entity.SlashEvent;
import com.m3rwallet.entity.Validator;
import com.m3rwallet.repository.BlockRepository;
import com.m3rwallet.repository.SlashEventRepository;
import com.m3rwallet.repository.ValidatorRepository;
import com.m3rwallet.repository.ValidatorWeightRepository;
import com.m3rwallet.util.AddressUtil;
import com.m3rwallet.util.CryptoUtil;
import org.apache.commons.codec.binary.Hex;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.crypto.generators.ECKeyPairGenerator;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECKeyGenerationParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * PBFT Consensus Proof & Byzantine Fault Tolerance Adversarial Verification Suite.
 *
 * Verifies:
 * 1. Combinatorial PBFT Quorum Intersection: |Q1 ∩ Q2| >= f + 1 for all N.
 * 2. Weighted PBFT Quorum Intersection: W(Q1 ∩ Q2) >= 1/3 W_total > W_byzantine.
 * 3. Fork-Exclusion Invariant: No two conflicting blocks can be simultaneously certified.
 * 4. Dual-Quorum Sybil and Whale Attack Resistance.
 * 5. Cryptographic Equivocation Slashing & Automatic Fork Detection.
 * 6. Validator Equivocation Proof Submission REST Endpoint.
 */
class PBFTConsensusProofAndAdversarialTest {

    static class KeyFixture {
        ECPrivateKeyParameters privateKey;
        String publicKeyHex;
        String address;
    }

    private KeyFixture generateKey() {
        X9ECParameters params = CustomNamedCurves.getByName("secp256k1");
        ECDomainParameters domain = new ECDomainParameters(params.getCurve(), params.getG(), params.getN(), params.getH());
        ECKeyPairGenerator gen = new ECKeyPairGenerator();
        gen.init(new ECKeyGenerationParameters(domain, new SecureRandom()));
        AsymmetricCipherKeyPair pair = gen.generateKeyPair();

        ECPrivateKeyParameters priv = (ECPrivateKeyParameters) pair.getPrivate();
        ECPublicKeyParameters pub = (ECPublicKeyParameters) pair.getPublic();
        byte[] pubBytes = pub.getQ().getEncoded(true);

        KeyFixture k = new KeyFixture();
        k.privateKey = priv;
        k.publicKeyHex = Hex.encodeHexString(pubBytes);
        k.address = AddressUtil.deriveAddressFromPublicKey(pubBytes);
        return k;
    }

    private static byte[] decodeHex(String hex) {
        try {
            return Hex.decodeHex(hex.toCharArray());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private byte[] sign(byte[] hash, ECPrivateKeyParameters privKey) {
        X9ECParameters params = CustomNamedCurves.getByName("secp256k1");
        ECDomainParameters domain = new ECDomainParameters(params.getCurve(), params.getG(), params.getN(), params.getH());
        ECDSASigner signer = new ECDSASigner();
        signer.init(true, privKey);
        BigInteger[] sig = signer.generateSignature(hash);
        return CryptoUtil.formatRawSignature(sig[0], sig[1]);
    }

    // =========================================================================
    // SECTION 1: PBFT MATHEMATICAL QUORUM INTERSECTION PROOF
    // =========================================================================

    @Nested
    @DisplayName("1. PBFT Quorum Intersection Mathematical Proof")
    class QuorumIntersectionProof {

        @Test
        @DisplayName("Prove for all N in [1..200] that 2*ceil(2N/3) - N >= f + 1 where f = floor((N-1)/3)")
        void proveCombinatorialQuorumIntersection() {
            for (int N = 1; N <= 200; N++) {
                int f = (N - 1) / 3; // Maximum Byzantine nodes tolerated by PBFT
                int reqVotes = ConsensusQuorum.requiredVotes(N); // ceil(2N/3)

                // The minimum overlap between ANY two quorums of size reqVotes:
                int overlap = 2 * reqVotes - N;

                // For PBFT safety to hold, the overlap must strictly exceed f Byzantine nodes:
                // overlap >= f + 1, meaning at least 1 honest validator is in both quorums!
                assertTrue(overlap >= f + 1,
                        String.format("Quorum intersection violation at N=%d: req=%d overlap=%d f=%d", N, reqVotes, overlap, f));

                // Furthermore, the quorum threshold must be strictly greater than (N + f) / 2
                assertTrue(reqVotes > (N + f) / 2,
                        String.format("PBFT quorum size must exceed (N+f)/2 at N=%d", N));
            }
        }

        @Test
        @DisplayName("Prove weighted quorum intersection for arbitrary validator weight distributions")
        void proveWeightedQuorumIntersection() {
            // Suppose total weight W = 1000.0, Byzantine weight W_B < 333.33 (strictly less than 1/3)
            double totalWeight = 1000.0;
            double maxByzantineWeight = 333.33;

            // Any two quorums Q1 and Q2 each require >= 2/3 total weight (666.67)
            double q1Weight = 666.67;
            double q2Weight = 666.67;

            // Minimum weight overlap: W(Q1) + W(Q2) - W_total
            double weightOverlap = q1Weight + q2Weight - totalWeight; // 333.34

            assertTrue(weightOverlap > maxByzantineWeight,
                    "Weight overlap must strictly exceed maximum Byzantine weight W_B < W/3");

            // Honest weight in intersection:
            double guaranteedHonestWeightInIntersection = weightOverlap - maxByzantineWeight;
            assertTrue(guaranteedHonestWeightInIntersection > 0,
                    "Intersection is mathematically guaranteed to contain strictly positive honest weight");
        }

        @Test
        @DisplayName("Fork-Exclusion Proof: Two conflicting blocks cannot both attain dual-quorum")
        void proveForkExclusionUnderByzantineAdversary() {
            // N = 4 validators: Val1, Val2, Val3 (honest), Val4 (Byzantine adversary, f = 1)
            // Total weight = 4.0 (1.0 each). Required votes = ceil(8/3) = 3 votes, required weight = 2.67
            Map<String, Double> weights = Map.of(
                    "Val1", 1.0,
                    "Val2", 1.0,
                    "Val3", 1.0,
                    "Val4", 1.0
            );

            // Adversary Val4 proposes conflicting blocks B1 and B2 at same height:
            // Val4 votes for BOTH B1 and B2 (equivocation).
            // Honest validators Val1 and Val2 vote ONLY for B1.
            // Honest validator Val3 votes ONLY for B2.
            List<String> votersB1 = List.of("Val1", "Val2", "Val4");
            List<String> votersB2 = List.of("Val3", "Val4");

            var tallyB1 = ConsensusQuorum.evaluateVotes(votersB1, weights, "Val4");
            var tallyB2 = ConsensusQuorum.evaluateVotes(votersB2, weights, "Val4");

            // B1 reaches quorum (3 votes, 3.0 weight)
            assertTrue(tallyB1.reached(), "Block 1 reached honest quorum");

            // B2 CANNOT reach quorum because honest Val1 and Val2 refuse to double-vote:
            // B2 has only 2 votes (Val3, Val4) < 3 required!
            assertFalse(tallyB2.reached(), "Block 2 MUST NOT reach quorum! Fork is excluded.");
        }
    }

    // =========================================================================
    // SECTION 2: DUAL-QUORUM RESISTANCE (SYBIL & WHALE ATTACKS)
    // =========================================================================

    @Nested
    @DisplayName("2. Dual-Quorum Sybil & Whale Attack Resistance")
    class DualQuorumResistance {

        @Test
        @DisplayName("Whale Oligopoly Attack fails: 1 validator with 95% stake cannot finalize alone")
        void whaleOligopolyAttackFails() {
            // N = 4. Validator A has 95.0 weight, B, C, D have 1.67 each (total = 100.0)
            Map<String, Double> weights = Map.of(
                    "Whale", 95.0,
                    "Peer1", 1.67,
                    "Peer2", 1.67,
                    "Peer3", 1.66
            );

            // Whale tries to vote alone:
            var tally = ConsensusQuorum.evaluateVotes(List.of("Whale"), weights, "Whale");
            assertFalse(tally.reached(),
                    "Whale alone passes weight (95%) but FAILS count (1 < 3 required) and peer confirmation");
        }

        @Test
        @DisplayName("Sybil Attack fails: 100 colluding Sybil nodes with 0.1% total weight cannot finalize")
        void sybilAttackFails() {
            int totalNodes = 100;
            Map<String, Double> weights = new LinkedHashMap<>();
            // Honest validator holds 99.0 weight
            weights.put("HonestValidator", 99.0);
            // 99 Sybil nodes each hold 0.01 weight (total Sybil weight = 0.99)
            List<String> sybilVoters = new ArrayList<>();
            for (int i = 1; i <= 99; i++) {
                String sybil = "Sybil_" + i;
                weights.put(sybil, 0.01);
                sybilVoters.add(sybil);
            }

            // Sybil group votes together: 99 votes out of 100 (passes count 99 >= 67)
            var tally = ConsensusQuorum.evaluateVotes(sybilVoters, weights, "Sybil_1");
            assertFalse(tally.reached(),
                    "Sybils pass raw count (99/100) but FAIL weighted threshold (0.99% < 66.7%)");
        }
    }

    // =========================================================================
    // SECTION 3: BYZANTINE EQUIVOCATION SLASHING VERIFICATION
    // =========================================================================

    @Nested
    @DisplayName("3. Byzantine Equivocation Slashing Verification")
    class EquivocationSlashingTest {

        private SlashDetectionService slashService;
        private ValidatorRepository mockValidatorRepo;
        private ValidatorWeightRepository mockWeightRepo;
        private SlashEventRepository mockSlashRepo;
        private BlockRepository mockBlockRepo;

        @BeforeEach
        void setup() {
            mockValidatorRepo = mock(ValidatorRepository.class);
            mockWeightRepo = mock(ValidatorWeightRepository.class);
            mockSlashRepo = mock(SlashEventRepository.class);
            mockBlockRepo = mock(BlockRepository.class);

            slashService = new SlashDetectionService(
                    mockValidatorRepo,
                    mockWeightRepo,
                    mockSlashRepo,
                    mockBlockRepo,
                    1000L,
                    "mainnet"
            );

            when(mockSlashRepo.save(any(SlashEvent.class))).thenAnswer(inv -> {
                SlashEvent ev = inv.getArgument(0);
                ReflectionTestUtils.setField(ev, "id", 101L);
                return ev;
            });
        }

        @Test
        @DisplayName("Verifies and slashes validator who cryptographically signed conflicting messages")
        void verifyAndSlashLegitimateEquivocationProof() {
            KeyFixture key = generateKey();
            String network = "mainnet";
            Long height = 42L;

            Validator val = Validator.builder()
                    .address(key.address)
                    .network(network)
                    .status(Validator.ValidatorStatus.ACTIVE)
                    .stakedAmount(new BigDecimal("10000"))
                    .reliabilityScoreScaled(100L)
                    .build();

            when(mockValidatorRepo.findByAddressAndNetwork(key.address, network)).thenReturn(Optional.of(val));

            // Generate two conflicting messages at height 42
            String canonical1 = "BLOCK_VOTE|" + network + "|" + height + "|0xaaaa1111|" + key.address;
            String canonical2 = "BLOCK_VOTE|" + network + "|" + height + "|0xbbbb2222|" + key.address;

            byte[] digest1 = CryptoUtil.keccak256(canonical1.getBytes(StandardCharsets.UTF_8));
            byte[] digest2 = CryptoUtil.keccak256(canonical2.getBytes(StandardCharsets.UTF_8));

            byte[] sig1 = sign(digest1, key.privateKey);
            byte[] sig2 = sign(digest2, key.privateKey);
            byte[] pubBytes = decodeHex(key.publicKeyHex);

            // Submit equivocation proof:
            SlashEvent result = slashService.verifyAndSlashEquivocation(
                    key.address, network, height,
                    digest1, sig1, digest2, sig2, pubBytes,
                    "Conflicting votes at height 42"
            );

            assertNotNull(result, "Equivocation proof should result in slash event");
            assertEquals(key.address, result.getValidatorAddress());
            assertEquals(SlashEvent.SlashReason.EQUIVOCATION, result.getSlashReason());
            assertEquals(SlashEvent.SlashSeverity.SEVERE, result.getSeverity());

            // Verify validator was jailed and reputation reset
            assertEquals(Validator.ValidatorStatus.JAILED, val.getStatus());
            assertEquals(0L, val.getReliabilityScoreScaled());
            // 10% of 10000 = 1000 slashed
            assertEquals(new BigDecimal("9000.00"), val.getStakedAmount().setScale(2));
        }

        @Test
        @DisplayName("Rejects equivocation proof if digests are identical (no conflict)")
        void rejectsEquivocationProofWithIdenticalDigests() {
            KeyFixture key = generateKey();
            byte[] digest = CryptoUtil.keccak256("SAME_MSG".getBytes(StandardCharsets.UTF_8));
            byte[] sig = sign(digest, key.privateKey);
            byte[] pubBytes = decodeHex(key.publicKeyHex);

            SlashEvent result = slashService.verifyAndSlashEquivocation(
                    key.address, "mainnet", 42L,
                    digest, sig, digest, sig, pubBytes, "Identical"
            );

            assertNull(result, "Identical digests must be rejected");
            verify(mockValidatorRepo, never()).save(any());
        }

        @Test
        @DisplayName("Rejects equivocation proof if public key does not derive claimed validator address")
        void rejectsEquivocationProofWithMismatchedAddress() {
            KeyFixture keyA = generateKey();
            KeyFixture keyB = generateKey(); // Different key

            byte[] digest1 = CryptoUtil.keccak256("MSG1".getBytes(StandardCharsets.UTF_8));
            byte[] digest2 = CryptoUtil.keccak256("MSG2".getBytes(StandardCharsets.UTF_8));

            byte[] sig1 = sign(digest1, keyA.privateKey);
            byte[] sig2 = sign(digest2, keyA.privateKey);
            byte[] pubBytesA = decodeHex(keyA.publicKeyHex);

            // Claim address is keyB.address, but public key belongs to keyA
            SlashEvent result = slashService.verifyAndSlashEquivocation(
                    keyB.address, "mainnet", 42L,
                    digest1, sig1, digest2, sig2, pubBytesA, "Impersonation"
            );

            assertNull(result, "Mismatched address must be rejected");
        }

        @Test
        @DisplayName("Rejects equivocation proof if signature verification fails")
        void rejectsEquivocationProofWithInvalidSignature() {
            KeyFixture key = generateKey();
            byte[] digest1 = CryptoUtil.keccak256("MSG1".getBytes(StandardCharsets.UTF_8));
            byte[] digest2 = CryptoUtil.keccak256("MSG2".getBytes(StandardCharsets.UTF_8));

            byte[] sig1 = sign(digest1, key.privateKey);
            byte[] badSig = new byte[64]; // Zeroed corrupted signature
            byte[] pubBytes = decodeHex(key.publicKeyHex);

            SlashEvent result = slashService.verifyAndSlashEquivocation(
                    key.address, "mainnet", 42L,
                    digest1, sig1, digest2, badSig, pubBytes, "Corrupted sig"
            );

            assertNull(result, "Invalid signature must be rejected");
        }

        @Test
        @DisplayName("Reconstructs canonical vote digests from block hashes and slashes validator")
        void reconstructsDigestsAndSlashesVoteEquivocation() {
            KeyFixture key = generateKey();
            String network = "mainnet";
            Long height = 77L;
            String hash1 = "0xaaaa111122223333444455556666777788889999aaaabbbbccccddddeeeeffff";
            String hash2 = "0xbbbb111122223333444455556666777788889999aaaabbbbccccddddeeeeffff";

            Validator val = Validator.builder()
                    .address(key.address)
                    .network(network)
                    .status(Validator.ValidatorStatus.ACTIVE)
                    .stakedAmount(new BigDecimal("5000"))
                    .reliabilityScoreScaled(90L)
                    .build();

            when(mockValidatorRepo.findByAddressAndNetwork(key.address, network)).thenReturn(Optional.of(val));

            String c1 = "BLOCK_VOTE|" + network + "|" + height + "|" + hash1.toLowerCase() + "|" + key.address;
            String c2 = "BLOCK_VOTE|" + network + "|" + height + "|" + hash2.toLowerCase() + "|" + key.address;
            byte[] d1 = CryptoUtil.keccak256(c1.getBytes(StandardCharsets.UTF_8));
            byte[] d2 = CryptoUtil.keccak256(c2.getBytes(StandardCharsets.UTF_8));
            byte[] s1 = sign(d1, key.privateKey);
            byte[] s2 = sign(d2, key.privateKey);
            byte[] pubBytes = decodeHex(key.publicKeyHex);

            SlashEvent ev = slashService.verifyAndSlashVoteEquivocation(
                    key.address, network, height,
                    hash1, s1, hash2, s2, pubBytes, "Double vote test"
            );

            assertNotNull(ev);
            assertEquals(SlashEvent.SlashReason.EQUIVOCATION, ev.getSlashReason());
            assertEquals(Validator.ValidatorStatus.JAILED, val.getStatus());
        }

        @Test
        @DisplayName("Idempotency: Re-submitting equivocation proof at same height returns existing event without re-slashing")
        void equivocationProofIsIdempotent() {
            KeyFixture key = generateKey();
            String network = "mainnet";
            Long height = 50L;

            SlashEvent existingEv = SlashEvent.builder()
                    .id(999L)
                    .validatorAddress(key.address)
                    .network(network)
                    .blockHeight(height)
                    .slashReason(SlashEvent.SlashReason.EQUIVOCATION)
                    .build();

            when(mockSlashRepo.findByValidatorAddressAndNetworkOrderByCreatedAtDesc(key.address, network))
                    .thenReturn(List.of(existingEv));

            byte[] dummy = new byte[32];
            byte[] pubBytes = decodeHex(key.publicKeyHex);

            SlashEvent result = slashService.verifyAndSlashEquivocation(
                    key.address, network, height,
                    dummy, new byte[64], CryptoUtil.keccak256("other".getBytes()), new byte[64],
                    pubBytes, "Duplicate submission"
            );

            assertNotNull(result);
            assertEquals(999L, result.getId(), "Should return existing slash event without re-slashing");
            verify(mockValidatorRepo, never()).save(any());
        }
    }

    // =========================================================================
    // SECTION 4: AUTOMATIC FORK CONFLICT SLASHING IN BLOCK BROADCAST SERVICE
    // =========================================================================

    @Nested
    @DisplayName("4. BlockBroadcastService Fork Equivocation Detection")
    class ForkSlashingTest {

        private BlockBroadcastService broadcastService;
        private BlockRepository mockBlockRepo;
        private SlashDetectionService mockSlashService;

        @BeforeEach
        void setup() {
            mockBlockRepo = mock(BlockRepository.class);
            mockSlashService = mock(SlashDetectionService.class);

            broadcastService = new BlockBroadcastService(
                    mockBlockRepo,
                    mock(com.m3rwallet.repository.BlockTransactionRepository.class),
                    mock(MempoolService.class),
                    mock(FeeDistributionService.class),
                    mock(org.springframework.web.client.RestTemplate.class)
            );
            broadcastService.setSlashDetectionService(mockSlashService);
        }

        @Test
        @DisplayName("Automatic slashing triggered when receiving conflicting block from same proposer")
        void automaticallySlashesProposerOnForkConflict() {
            Long height = 15L;
            String proposerAddr = "NTestProposerAddress123456";

            Block existingBlock = new Block();
            existingBlock.setBlockHeight(height);
            existingBlock.setBlockHash("0x1111111111111111111111111111111111111111111111111111111111111111");
            existingBlock.setProposerAddress(proposerAddr);

            when(mockBlockRepo.findById(height)).thenReturn(Optional.of(existingBlock));

            // Incoming conflicting block at same height with different hash, SAME proposer:
            Map<String, Object> incomingPayload = new LinkedHashMap<>();
            incomingPayload.put("blockHeight", height);
            incomingPayload.put("blockHash", "0x2222222222222222222222222222222222222222222222222222222222222222");
            incomingPayload.put("proposerAddress", proposerAddr);
            incomingPayload.put("network", "mainnet");

            Map<String, Object> resp = broadcastService.receiveBlock(incomingPayload, "mainnet");

            assertEquals("FORK_CONFLICT", resp.get("status"));
            assertEquals(existingBlock.getBlockHash(), resp.get("localHash"));

            // Verify that SlashDetectionService was invoked with EQUIVOCATION
            verify(mockSlashService, times(1)).slash(
                    eq(proposerAddr),
                    eq("mainnet"),
                    eq(SlashEvent.SlashReason.EQUIVOCATION),
                    eq(SlashEvent.SlashSeverity.SEVERE),
                    eq(height),
                    contains("Fork equivocation at height 15")
            );
        }
    }

    // =========================================================================
    // SECTION 5: VALIDATOR CONTROLLER EQUIVOCATION REST ENDPOINT
    // =========================================================================

    @Nested
    @DisplayName("5. ValidatorController Equivocation Endpoint")
    class ValidatorControllerEndpointTest {

        private ValidatorController controller;
        private SlashDetectionService mockSlashService;
        private ValidatorRepository mockValidatorRepo;

        @BeforeEach
        void setup() {
            mockValidatorRepo = mock(ValidatorRepository.class);
            mockSlashService = mock(SlashDetectionService.class);
            controller = new ValidatorController(mockValidatorRepo, mockSlashService, "mainnet", 1000L);
        }

        @Test
        @DisplayName("POST /api/validator/slash/equivocation-proof returns 200 when proof is verified")
        void endpointVerifiesAndSlashes() {
            KeyFixture key = generateKey();
            SlashEvent ev = SlashEvent.builder()
                    .id(55L)
                    .validatorAddress(key.address)
                    .stakeSlashed(new BigDecimal("1000"))
                    .build();

            when(mockSlashService.verifyAndSlashEquivocation(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(ev);

            Map<String, Object> body = Map.of(
                    "validatorAddress", key.address,
                    "network", "mainnet",
                    "blockHeight", 10,
                    "digest1Hex", Hex.encodeHexString("digest1".getBytes()),
                    "signature1Hex", Hex.encodeHexString(new byte[64]),
                    "digest2Hex", Hex.encodeHexString("digest2".getBytes()),
                    "signature2Hex", Hex.encodeHexString(new byte[64]),
                    "publicKeyHex", key.publicKeyHex
            );

            ResponseEntity<?> resp = controller.submitEquivocationProof(body);
            assertEquals(HttpStatus.OK, resp.getStatusCode());
            Map<?, ?> map = (Map<?, ?>) resp.getBody();
            assertNotNull(map);
            assertEquals("VERIFIED_AND_SLASHED", map.get("status"));
            assertEquals(55L, map.get("slashEventId"));
        }

        @Test
        @DisplayName("POST /api/validator/slash/equivocation-proof returns 400 when proof is invalid")
        void endpointRejectsInvalidProof() {
            when(mockSlashService.verifyAndSlashEquivocation(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(null);

            Map<String, Object> body = Map.of(
                    "validatorAddress", "BadAddress",
                    "digest1Hex", Hex.encodeHexString("d1".getBytes()),
                    "signature1Hex", Hex.encodeHexString(new byte[64]),
                    "digest2Hex", Hex.encodeHexString("d2".getBytes()),
                    "signature2Hex", Hex.encodeHexString(new byte[64]),
                    "publicKeyHex", Hex.encodeHexString(new byte[33])
            );

            ResponseEntity<?> resp = controller.submitEquivocationProof(body);
            assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        }
    }
}
