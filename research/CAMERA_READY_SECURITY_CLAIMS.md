# Camera-Ready Security & Consensus Claims

## Purpose

This document provides strict academic guidance for the research paper and conference publication describing M3R Coin. It demarcates claims that are mathematically and empirically demonstrated by the codebase and tests from claims that must NOT be made.

---

## 1. Supported Claims (Demonstrably Verified by Code and Tests)

The following claims are verified by automated tests and cryptographic implementation:

1. **Dual-Condition Conjunctive Quorum**:
   - The node enforces both stake-weighted reputation quorum ($\frac{W_{yes}}{W_{total}} \ge \frac{2}{3}$) AND raw validator-count quorum ($Votes_{yes} \ge \lceil\frac{2N}{3}\rceil$).
   - Consensus fails if either condition is not met.
   - Zero-weight or inactive validators are filtered out and cannot contribute to quorum or satisfy peer confirmations.

2. **Cryptographically Authenticated Consensus Certificates**:
   - Received blocks claiming `finalized=true` cannot finalize without a cryptographically verified `ConsensusCertificate`.
   - Each vote in the certificate contains a valid secp256k1 signature over a canonical digest committing to `network`, `blockHeight`, `blockHash`, and `voterAddress`.
   - Public keys are strictly validated and checked against the derived validator address.
   - Forged voter lists, missing signatures, tampered metadata, and duplicate votes are rejected.
   - All HTTP ingestion endpoints (`POST /api/node/block/receive`, `POST /api/blocks/receive`) enforce consensus certificates; arbitrary blocks cannot be finalized unauthenticated.

3. **Canonical Binary Header Serialization (`M3R_BLOCK_HEADER_V1`) & Digest Hashing**:
   - The block header is serialized using deterministic binary big-endian encoding incorporating a domain separation tag (`M3R_BLOCK_HEADER_V1`) and all 10 consensus-critical fields (height, slot, parent hash, Merkle root, state root, timestamp, proposer, weight, validatorSetHash, nonce, txCount).
   - Proposer signing and verification execute over the exact 32-byte cryptographic digest $\text{Keccak-256}(\text{CanonicalHeaderBytes})$, preventing ECDSA message truncation.
   - Single-bit or field tampering across any of the 10 fields invalidates the proposer signature.

4. **Strict Slot Leadership and Proposer Authentication**:
   - Proposers must be registered, active validators.
   - Proposers must be the deterministic leader elected by the PoR+PoS slot selection algorithm.
   - Proposer signatures cannot be skipped, blank, or set to debug strings (`UNSIGNED`, `PEER_BROADCAST`).

5. **Historical Validator-Set Verification via Deterministic Snapshots**:
   - Every block commits to a deterministic `validatorSetHash` computed over sorted active validators (address, stake, reliability).
   - When verifying past blocks where the current validator set has evolved, the node retrieves historical snapshots indexed by `validatorSetHash`. Missing snapshots fail closed.

6. **In-Memory Staging of Unfinalized Proposals**:
   - Block proposals received prior to consensus certificate generation are staged strictly in-memory (`STAGED_UNFINALIZED`).
   - Unfinalized proposals never touch canonical storage, never evict mempool transactions, never trigger database fork conflicts, and never distribute fees.

7. **Independent Peer Confirmation**:
   - In multi-validator configurations ($N > 1$), a proposer cannot finalize a block solely with its own affirmative vote. At least one independent authenticated peer confirmation is required.

8. **Strict Operating-Mode Gating for Solo Development**:
   - Solo finalization is gated behind `app.consensus.allow-solo-finalization` (default `false`).
   - A drop in network connectivity or an empty peer list fails closed unless explicitly permitted. External solo certificates are rejected.

9. **Anti-Double-Spending Protection**:
   - Simultaneous conflicting transactions with identical nonces are strictly serialized; only the first commits, while subsequent attempts are rejected.

---

## 2. Unsupported Claims (Must NOT Be Made in Publication)

To maintain scientific rigor, the following claims must be avoided:

1. **Do NOT Claim Purely Asynchronous Byzantine Fault Tolerance Without Synchrony Assumptions**:
   - M3R's PBFT safety and liveness proofs hold under weak synchrony (with bounded slot duration $T_{\text{slot}} = 15\text{s}$ and bounded delay $\Delta < T_{\text{slot}}$ after GST; see `research/PBFT_FORMAL_PROOF_AND_SPECIFICATION.md`). Claims must specify weak synchrony and should not claim unconstrained asynchronous liveness without timeouts.

2. **Do NOT Claim Static Public Key Pinning in SQL Schema**:
   - The `Validator` entity persists validator addresses, stakes, and reliability, but not raw secp256k1 public keys. Public keys are submitted in proposals and certificates and verified via cryptographic address derivation.

3. **Do NOT Claim Distributed Finality in Solo Mode**:
   - Solo mode is an explicit developer fallback without peer verification or Byzantine resistance.

4. **Do NOT Claim Optimal Alpha ($\alpha = 0.15$) Without Empirical Proof**:
   - The prototype parameter $\alpha = 0.15$ is a configurable weighting factor, not a mathematically proven optimum.

5. **Do NOT Claim Physical Multi-Machine Distributed Benchmarks**:
   - The test suite includes comprehensive in-process protocol simulations, but these must not be conflated with wide-area network (WAN) or multi-datacenter physical deployments.

6. **Do NOT Claim Relational Persistence of Historical Epoch Snapshots Across Cold Restarts**:
   - Validator set snapshots are cached in memory during runtime and replayed from genesis; long-term cold restart persistence in a relational snapshot table remains future engineering work.
