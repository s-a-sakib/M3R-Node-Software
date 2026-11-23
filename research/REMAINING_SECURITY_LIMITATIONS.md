# M3R Blockchain — Remaining Security & Consensus Limitations

## Purpose

In accordance with strict security audit standards and academic integrity, this document explicitly details the known remaining architectural and protocol limitations of the M3R node software following the consensus security hardening and vulnerability remediation.

---

## 1. Validator Public Key Storage & Identity Architecture

### Current Behavior
In the current M3R persistence schema, the `Validator` entity records the validator's base58check address (`String address`), status, stake, and reliability metrics. It does not persist the raw 33-byte secp256k1 public key in the database table.

### Security Implications
- When verifying block proposals and consensus certificate votes, the node requires the signer to provide their compressed secp256k1 public key alongside the signature.
- The node executes:
  ```java
  String derivedAddress = AddressUtil.deriveAddressFromPublicKey(pubKeyBytes);
  if (!voterAddress.equals(derivedAddress)) {
      return false; // REJECTED
  }
  ```
- Because ECDSA address derivation via Keccak-256 and RIPEMD-160/SHA-256 is a one-way preimage-resistant cryptographic hash function, an adversary cannot find an alternative public key that derives the victim validator's address.
- However, if a future post-quantum migration or signature algorithm change occurs, or if quantum algorithms break ECDSA preimages, explicit on-chain public key registration at validator onboarding time is preferable.
- **Academic Claim Boundary:** The system authenticates validator identities via address derivation matched to registered active validator records; it does not claim static public-key pinning in the SQL validator registry.

---

## 2. Network Synchrony Model & BFT Guarantees

### Current Behavior
M3R utilizes fixed 15-second block slots with deterministic round-robin slot leader selection weighted by Proof-of-Reliability and Proof-of-Stake (PoR+PoS). Dual-quorum consensus collection is executed synchronously via HTTP REST calls (`/blocks/vote`) within the active slot.

### Security Implications
- The protocol assumes weak network synchrony: validator clocks must be roughly synchronized (within acceptable slot tolerance), and message propagation delay must be bounded below the slot interval.
- Under severe network partition, if $\ge 1/3$ of the validator stake is isolated, block finalization safely stalls (fails closed), preventing split-brain double-finalization.
- M3R implements an authenticated PBFT-grade consensus protocol under weak synchrony ($\Delta < T_{\text{slot}} = 15\text{s}$), with formal mathematical proofs for Quorum Intersection, Fork-Free Safety, Weak-Synchrony Liveness, and Accountable Byzantine Slashing (see `research/PBFT_FORMAL_PROOF_AND_SPECIFICATION.md`).
- **Academic Claim Boundary:** Claims of Byzantine fault tolerance must explicitly state the weak synchrony model ($T_{\text{slot}} = 15\text{s}$, bounded message delay $\Delta$ after GST). Do NOT claim purely asynchronous BFT without synchrony assumptions, as leader progression relies on discrete slot advancement rather than an unbounded asynchronous pacemaker.

---

## 3. Solo-Development Mode Security Boundary

### Current Behavior
For local unit testing and development without a multi-node cluster, the node supports an explicit solo finalization toggle:
```properties
app.consensus.allow-solo-finalization=false # production default
```

### Security Implications
- If and only if `allow-solo-finalization=true` AND `peers` list is completely empty, the node permits solo block production.
- Solo certificates are explicitly tagged with `isSoloCertificate: true`.
- If an external peer or production node receives a block carrying `isSoloCertificate: true`, it immediately rejects it unless that peer also explicitly has `allow-solo-finalization=true` with no peers.
- Any network configuration that defines peers automatically disables solo mode, regardless of the flag setting.
- **Academic Claim Boundary:** Production deployments must always enforce `app.consensus.allow-solo-finalization=false`. Solo mode provides zero BFT security guarantees.

---

## 4. In-Memory Historical Snapshot Persistence

### Current Behavior
Validator set snapshots (`ValidatorSetSnapshot`) are captured during block creation and cached in `ValidatorService` within thread-safe concurrent memory caches (`snapshotCacheByHash` and `snapshotCacheByHeight`).

### Security Implications
- While the node is running, all historical blocks referencing prior validator set commitments can be verified against cached snapshots.
- If a node is completely stopped and restarted from cold storage, validator snapshots for blocks past the initial genesis set must be re-derived sequentially by replaying the block history.
- Missing snapshots fail closed (blocks referencing unfamiliar validator set hashes are rejected).
- Future production hardening should persist `ValidatorSetSnapshot` records to an append-only relational table or key-value store to allow instant cold restarts without historical replay.
