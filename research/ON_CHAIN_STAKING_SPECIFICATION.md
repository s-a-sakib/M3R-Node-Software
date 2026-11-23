# M3R On-Chain Staking & Validator State Machine Specification (OSS-v1)

## 1. Executive Summary & Problem Definition

### 1.1 Vulnerability: Arbitrary Self-Reported Stake Amount
In early implementations of the M3R Proof-of-Reliability + Proof-of-Stake (PoR+PoS) consensus protocol, validator registration and peer-to-peer sync relied on HTTP JSON announcements over endpoints such as `/{network}/validator/receive` and `/api/validator/register`. In those configurations:
1. A peer node could transmit an unverified JSON payload specifying an arbitrary `stakeAmount` (e.g. `1,000,000,000` M3R).
2. Even with cryptographic signatures over the HTTP announcement and local balance verification, a node could register using temporary liquid funds and immediately transfer those funds elsewhere, leaving an inflated validator stake in consensus calculations without backing capital.
3. This enabled Sybil attacks, stake inflation, and malicious takeover of block proposal leader selection ($W_v$) and consensus voting weight.

### 1.2 The Production Solution: On-Chain Staking Transactions
To resolve this vulnerability comprehensively, M3R implements **On-Chain Staking Transactions (OSS-v1)**. In this architecture:
- Stake is **never** established or altered via HTTP JSON self-reporting.
- Stake deposits and withdrawals are executed exclusively via digitally signed on-chain transactions (`TYPE_STAKE = 4` and `TYPE_UNSTAKE = 5`).
- The blockchain state machine atomically locks staking capital into a designated **Staking Escrow Contract / Pool Account** (`0000000000000000000000000000000000000001`).
- Slashed funds resulting from double-signing or invalid block proposals are permanently **burned** directly from the escrow account, maintaining strict conservation of total supply.
- Peer discovery processes ignore any peer-supplied stake amounts, enforcing that validator voting eligibility is strictly derived from verified on-chain ledger state.

---

## 2. Transaction Wire Protocol & Serialization

Staking transactions conform to the standard M3R binary serialization format decoded by `TxDecoder`.

### 2.1 Common Transaction Frame Header
All transactions begin with a 51-byte canonical frame:

| Field | Type | Size | Description |
| :--- | :--- | :--- | :--- |
| `version` | `uint16` | 2 bytes | Transaction format version (currently `1`) |
| `chainId` | `uint32` | 4 bytes | Network identifier (`1` for mainnet, `2` for testnet) |
| `type` | `uint8` | 1 byte | Transaction type (`4` for STAKE, `5` for UNSTAKE) |
| `nonce` | `uint64` | 8 bytes | Account sequence number ($nonce_{new} = nonce_{prev} + 1$) |
| `fee` | `uint64` | 8 bytes | Transaction fee in smallest units (base units) |
| `timestamp` | `uint64` | 8 bytes | Creation timestamp in seconds since Unix epoch |
| `fromAddr20` | `byte[20]` | 20 bytes | 20-byte sender address derived from secp256k1 public key |
| `payloadLength` | `uint32` | 4 bytes | Length in bytes of the following type-specific payload |

Following the payload:
| Field | Type | Size | Description |
| :--- | :--- | :--- | :--- |
| `memoLength` | `uint32` | 4 bytes | Length of optional memo field (0 to 1024) |
| `memo` | `bytes` | variable | Optional memo data |
| `sigScheme` | `uint8` | 1 byte | Cryptographic signature scheme (`0x01` = ECDSA secp256k1) |
| `sigLength` | `uint32` | 4 bytes | Length of ASN.1 DER-encoded signature |
| `signature` | `bytes` | variable | DER-encoded ECDSA signature over `keccak256(encodeForSigning)` |

> **Payload Commitment:** The byte sequence starting from `version` through `sigScheme` constitutes `encodeForSigning`.

---

### 2.2 `TYPE_STAKE` (Type Code `0x04`) Payload Specification

The `STAKE` payload deposits liquid funds into the Staking Escrow account and registers or increments active validator stake.

```
+-------------------------------------------------------------------+
| Mode A: Self-Staking Payload (8 bytes)                            |
+-------------------------------------------------------------------+
| amount: uint64 (8 bytes)                                          |
+-------------------------------------------------------------------+

+-------------------------------------------------------------------+
| Mode B: Designated Validator Staking Payload (28 bytes)           |
+-------------------------------------------------------------------+
| targetValidatorAddress20: byte[20] (20 bytes)                      |
| amount: uint64 (8 bytes)                                          |
+-------------------------------------------------------------------+
```

- **Mode A (8 bytes)**: The sender stakes for their own derived address (`target = fromAddr20`).
- **Mode B (28 bytes)**: The sender stakes on behalf of a specific validator address (`target = targetValidatorAddress20`).

### 2.3 `TYPE_UNSTAKE` (Type Code `0x05`) Payload Specification

The `UNSTAKE` payload initiates withdrawal of staked funds from escrow back to the validator's liquid account.

```
+-------------------------------------------------------------------+
| Mode A: Full Unstake Payload (0 bytes)                            |
+-------------------------------------------------------------------+
| (empty payload — unstakes 100% of currently locked stake)         |
+-------------------------------------------------------------------+

+-------------------------------------------------------------------+
| Mode B: Partial Unstake Payload (8 bytes)                         |
+-------------------------------------------------------------------+
| amount: uint64 (8 bytes)                                          |
+-------------------------------------------------------------------+
```

---

## 3. State Machine Execution & Invariants

### 3.1 The Staking Escrow Account
A dedicated system address acts as the locked capital escrow:
$$\text{Addr}_{\text{escrow}} = \texttt{"0000000000000000000000000000000000000001"}$$

This account exists in the `accounts` table with standard transactional locking semantics.

### 3.2 State Transition: `STAKE` ($T_{\text{stake}}$)
Let:
- $B(A)$ be the liquid balance of sender account $A$.
- $E$ be the Staking Escrow account.
- $V(A)$ be the validator record corresponding to address $A$.
- $S_v$ be the current staked amount of validator $v$.
- $M_{stake}$ be the network minimum stake parameter (`app.validator.minimum-stake`, default 1,000 M3R).

#### Pre-conditions:
1. Valid cryptographic signature: $\text{VerifySig}(\text{fromAddr}, \text{hash}, \text{sig}) = \text{true}$.
2. Nonce sequence validity: $nonce_{tx} = nonce_A + 1$.
3. Positive deposit: $amount > 0$.
4. Balance sufficiency: $B(A) \ge amount + fee$.
5. Minimum threshold:
   $$\text{If } V(A) \notin V_{\text{active}} \implies amount \ge M_{stake}$$

#### State Updates:
1. **Debit Sender**:
   $$B'(A) = B(A) - (amount + fee)$$
   $$nonce'_A = nonce_{tx}$$
2. **Credit Staking Escrow**:
   $$B'(E) = B(E) + amount$$
3. **Upsert Validator Entity**:
   $$\text{If } V(A) \text{ exists}: S'_v = S_v + amount, \quad status = \text{ACTIVE}$$
   $$\text{If } V(A) \text{ new}: S'_v = amount, \quad status = \text{ACTIVE}, \quad \text{registeredAt} = now$$
4. **Ledger Entries Recorded**:
   - `STAKE`: Participant $A$, Amount: $amount$, Fee: $fee$, Destination: $E$.
   - `STAKE_DEPOSIT`: Participant $E$, Amount: $amount$, Fee: $0$.

---

### 3.3 State Transition: `UNSTAKE` ($T_{\text{unstake}}$)

#### Pre-conditions:
1. Valid cryptographic signature and sequence nonce.
2. Fee sufficiency: $B(A) \ge fee$.
3. Active validator exists: $V(A) \in V, \quad S_v > 0$.
4. Withdrawal bounds: $amount_{req} \le S_v$.

#### State Updates:
1. **Determine Unstake Amount**:
   $$amount = (amount_{req} == 0 \lor amount_{req} \ge S_v) \ ? \ S_v : amount_{req}$$
2. **Debit Staking Escrow**:
   $$B'(E) = B(E) - amount$$
3. **Credit Sender Liquid Account**:
   $$B'(A) = B(A) - fee + amount$$
   $$nonce'_A = nonce_{tx}$$
4. **Update Validator Record**:
   $$S'_v = S_v - amount$$
   $$\text{If } S'_v < M_{stake} \implies status = \text{UNBONDING}, \quad \text{unbondingStartAt} = now$$
5. **Ledger Entries Recorded**:
   - `UNSTAKE`: Participant $A$, Amount: $amount$, Fee: $fee$.
   - `UNSTAKE_RETURN`: Participant $E$, Amount: $amount$, Fee: $0$.

---

### 3.4 Slashing & Capital Burning

When the consensus engine detects Byzantine behavior via `SlashDetectionService.slash()`:
- **Minor Infraction**: Reputation decay only ($R_v \leftarrow 0.95 \cdot R_v$).
- **Medium Infraction**: $2\%$ stake slash, jailing for 50 slots.
- **Severe Infraction (e.g. Double-Sign)**: $10\%$ stake slash, jailing for 200 slots.

#### Burn Execution:
$$\text{slashAmount} = S_v \times \text{penaltyRate}$$
$$S'_v = S_v - \text{slashAmount}$$
$$B'(E) = B(E) - \text{slashAmount}$$

> **Supply Conservation Invariant:**
> Slashed tokens are **never** redistributed or credited to any account. They are deducted from the Staking Escrow balance, permanently removing them from circulating and total supply:
> $$\sum_{A \in \text{Accounts}} B(A) + B(E) = \text{TotalSupply}_{\text{initial}} - \sum \text{SlashedTokens}$$

---

## 4. Elimination of Untrusted Peer HTTP Stake Reporting

With OSS-v1, peer-to-peer sync mechanisms in `ValidatorSyncService` and `WalletController` enforce the following security rules:

1. **Ignored Peer Stake**:
   When a peer transmits a validator payload over `/validator/receive` or `/api/validator/list`, the `stakeAmount` reported in the peer's JSON payload is **never accepted or trusted**.
2. **Authoritative Local State Preservation**:
   If the validator already exists locally, local authoritative stake ($S_v$) is preserved unconditionally.
3. **Mandatory On-Chain Balance Locking**:
   If a new validator registration is received over peer sync, the node queries its local on-chain accounts ledger. If the account does not exist or has insufficient balance, the registration is rejected (`HTTP 403 Forbidden`). When accepted, the balance is locked into `STAKING_ESCROW_ADDRESS`.
4. **Direct On-Chain Endpoints**:
   New consensus-backed endpoints allow direct submission of signed staking transactions:
   - `POST /{network}/validator/stake`: Submits signed `TYPE_STAKE` tx via quorum consensus.
   - `POST /{network}/validator/unstake`: Submits signed `TYPE_UNSTAKE` tx via quorum consensus.

---

## 5. Security Threat Matrix

| Threat / Attack Vector | Vulnerability Pre-OSS-v1 | Mitigation in OSS-v1 |
| :--- | :--- | :--- |
| **Arbitrary Stake Claim** | Malicious peer claims $10^9$ stake in JSON payload. | Stake in JSON is ignored; stake is established exclusively through confirmed on-chain transactions debited to escrow. |
| **Ephemeral Balance Sybil** | Attacker registers with 10k coins, then transfers them away. | Staking transaction physically debits liquid balance and moves coins to locked escrow address. Liquid funds cannot be double-spent. |
| **Front-Running / Replay** | Attacker re-submits another validator's stake transaction. | Sender address is cryptographically derived from public key; sequence nonce prevents replay. |
| **Unbonded Exit During Quorum** | Malicious validator signs conflicting blocks, then immediately exits. | Unstaking sets validator status to `UNBONDING`, revoking active proposer/voting eligibility instantly. |
| **Escrow De-synchronization** | Validator record updated without escrow balance change. | Atomic database transaction modifies validator record, sender account, and escrow account simultaneously. |

---

## 6. Verification and Empirical Audit Results

The on-chain staking protocol was verified using a dedicated adversarial test suite (`OnChainStakingTransactionTest.java`) and the full system test suite.

### 6.1 Test Suite Breakdown (`OnChainStakingTransactionTest`)

| Test Case | Description | Result |
| :--- | :--- | :---: |
| `testStakeTxParsing` | Decodes 8-byte and 28-byte STAKE binary payloads. | **PASSED** |
| `testUnstakeTxParsing` | Decodes full (0-byte) and partial (8-byte) UNSTAKE payloads. | **PASSED** |
| `testValidStakeTransactionLocksFundsAndRegistersValidator` | Verifies atomic debit, escrow credit, validator creation, and ledger logging. | **PASSED** |
| `testInsufficientFundsForStakeRejected` | Rejects stake attempts when liquid balance < amount + fee. | **PASSED** |
| `testStakeBelowMinimumRequirementRejected` | Rejects new validator stake attempts below network minimum. | **PASSED** |
| `testStakeTopUpForExistingValidator` | Correctly increments stake for already active validators. | **PASSED** |
| `testValidUnstakeReturnsFundsAndUpdatesStatus` | Debits escrow, refunds liquid balance, transitions validator to `UNBONDING`. | **PASSED** |
| `testUnstakeByNonValidatorRejected` | Rejects unstake requests from addresses with no active stake. | **PASSED** |
| `testUnstakeExceedingStakeRejected` | Rejects unstake requests exceeding current staked capital. | **PASSED** |
| `testSlashBurnsFromStakingEscrow` | Confirms permanent coin burning from escrow upon validator slashing. | **PASSED** |

### 6.2 Full Project Regression Results
- **Total Test Classes**: 20
- **Total Executed Tests**: 171
- **Failures / Errors**: 0 / 0
- **Build Status**: Clean Maven compilation and JAR packaging (`m3r-wallet-server-1.0.0.jar`).
