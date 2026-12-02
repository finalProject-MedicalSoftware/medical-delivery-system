# NEVO Hardware Decisions and Integration Readiness

> Status: **PROPOSED decision register — REQUIRES CONFIRMATION** (RE-01G.3, 2026-11-16). This document records unresolved choices and evidence gates; it is not approval to start physical operation. See [device authentication](nevo-device-auth-contract.md) and [controller safety](nevo-controller-safety-contract.md). All acceptance items are **NOT TESTED**.

## A. Decision register

Every row is open; proposed options are not implemented commitments. Owners are roles, not named individuals. **P0** blocks physical command safety/security, **P1** blocks operational integration, **P2** supports later operation.

| ID | Area | Decision Needed | Proposed Option | Owner | Status | Blocker |
|---|---|---|---|---|---|---|
| D01 P1 | Device Code | Physical format, provenance, board replacement and reuse | One code per active robot device, separate from `robotId` | Robot + backend | REQUIRES CONFIRMATION | Hardware identifier not agreed |
| D02 P0 | Credential | Feasible unique credential and storage | Per-device token over WSS, conditional on protected storage | Robot + security + backend | REQUIRES CONFIRMATION | No hardware capability evidence |
| D03 P0 | WSS | TLS endpoint, certificate trust and termination | WSS for device; protected gateway–backend channel | Robot + gateway + operations | REQUIRES CONFIRMATION | Deployment/TLS capability unknown |
| D04 P1 | Provisioning | Authorized delivery and verification process | Audited one-device provisioning, no readback | Robot + backend + operations | REQUIRES CONFIRMATION | No provisioner or credential store |
| D05 P0 | Revocation | Immediate expiry when lost/stolen/compromised | Revoke credential and fence sessions independent of normal disable | Backend + gateway + robot | REQUIRES CONFIRMATION | Existing disable requires inactive robot |
| D06 P0 | Handshake | Proof, backend binding, timeout, errors | Backend returns authoritative `robotId` after proof validation | Backend + gateway + robot | REQUIRES CONFIRMATION | No device proof protocol |
| D07 P2 | HMI identity | Separate credential, session and rights | Separate HMI session/device paired explicitly to robot | HMI + robot + backend | REQUIRES CONFIRMATION | HMI capabilities and permissions unknown |
| D08 P0 | TELEOP format | Scalar/vector, axes, units and command mapping | Versioned target+sequence+expiry envelope | Robot + ROS + gateway | REQUIRES CONFIRMATION | NEVO scalar differs from reference ROS vector |
| D09 P0 | Velocity limits | Safe linear/angular, acceleration and interval | Hardware-approved limits only | Robot + safety owner | REQUIRES CONFIRMATION | No validated limits |
| D10 P0 | Stop | Targeted Stop ID, priority and retries | Idempotent Stop above movement | Robot + gateway + safety owner | REQUIRES CONFIRMATION | Current zero frame unconfirmed |
| D11 P0 | Controller ACK | ACK origin and correlation | Controller-origin ACK with `stopId`/epoch | Robot + ROS + gateway | REQUIRES CONFIRMATION | No verified controller ACK |
| D12 P0 | Deadman timeout | Local threshold and safe state | Controller/local watchdog `T_velocity` | Robot + safety owner | REQUIRES CONFIRMATION | Local behavior not verified |
| D13 P1 | Telemetry | Actual velocity, mode, fault, E-stop, timestamps | Authenticated controller telemetry with source/receive time | Robot + ROS + backend | REQUIRES CONFIRMATION | Fields and freshness unknown |
| D14 P1 | READY semantics | Conditions and stale handling | READY only on fresh controller evidence | Robot + backend + gateway | REQUIRES CONFIRMATION | ONLINE is socket evidence only |
| D15 P0 | E-stop | Independent hardware operation and evidence | Physical E-stop with supervised acceptance | Robot + safety owner | REQUIRES CONFIRMATION | Hardware design/verification unavailable |
| D16 P0 | Reconnect | Safe startup and old-session fencing | New proof/epoch; zero/lease reset locally | Robot + gateway | REQUIRES CONFIRMATION | No controller-side epoch proof |
| D17 P0 | Mode arbitration | TELEOP versus autonomy ownership | Single lease and controller mode-transition ACK | Robot + ROS + gateway | REQUIRES CONFIRMATION | No verified arbiter |

**Count:** 17 decisions remain non-final: 12 P0, 4 P1, 1 P2. The source currently supports only administrative registry and partial gateway routing; no row above is marked approved.

## B. Questions for the robot team, in order

1. Which component ultimately controls motor output? What exact local safe state follows stale velocity, ROS bridge loss, controller link loss or restart? Where is the independent watchdog?
2. What is the physical E-stop implementation? Does Stop produce a controller-origin ACK, actual velocity-zero evidence and independently observable physical stop? What are their distinct timestamps?
3. What TELEOP payload does the NEVO bridge/controller actually consume: scalar `linear/angular` or ROS vector components? Confirm axes, units, coordinate frame, limits, acceleration and update interval.
4. Can the device validate WSS certificates and protect a unique secret/private key? How will credentials be provisioned, rotated, revoked and erased on board replacement?
5. What is the authoritative Device Code, its format and provenance? Does replacement change it while retaining the same robot identity?
6. Which controller telemetry fields exist for velocity, mode, navigation, fault, E-stop, battery and timestamps? How often are they emitted, and how is clock skew bounded?
7. Where are TELEOP and autonomous navigation arbitrated? What ACK proves a safe mode transition and handover?
8. Does the HMI have a separate physical identity and protected credential storage? Who authorizes pairing, replacement and command rights?

Answers require source/interface descriptions and an owner-approved test procedure, not an assumption from a WebSocket `READY` frame.

## C. Dependency matrix

| Work | Software can prepare | Joint decision needed | Robot implementation | Hardware verification |
|---|---|---|---|---|
| Registry/credential model | Backend schema/API and audit design | Device Code, verification and revocation policy | Secure storage/provisioning client | Replacement/revocation behavior |
| Gateway authentication | Session states, binding, timeout, fencing design | Proof protocol, TLS termination, service auth | WSS/proof support | Real-device handshake and stolen credential cases |
| TELEOP/control | BFF/gateway validation, sequence and lease design | Units, limits, mode schema | Bridge and controller arbiter/watchdog | Motor response and loss-of-link tests |
| Stop/telemetry | Correlation, status API and freshness design | ACK meaning and sensor authority | Controller ACK, actual velocity and fault telemetry | Stop, zero velocity and E-stop observation |
| HMI | Session/rights/pairing model | HMI trust boundary | Device identity support | Pairing/replacement procedure |
| Integration | Disposable DB and isolated protocol harness plan | Acceptance gates and environment | Controller interface availability | Supervised hardware-in-the-loop |

## D. Implementation readiness

| Stage | Current assessment | Gate before execution |
|---|---|---|
| RE-01G.4 Device Authentication | **BLOCKED for complete implementation**; software interface design can be reviewed. | D01–D06 decisions, hardware TLS/storage confirmation, approved credential lifecycle, disposable V13 migration verification. |
| RE-01G.5 Controller Safety Integration | **BLOCKED**. | D08–D17 safety decisions, controller watchdog/ACK/telemetry interface and supervised test procedure. |
| RE-01G.6 Integration Verification | **BLOCKED**. | G.4/G.5 implementation, isolated backend–gateway–BFF environment, disposable PostgreSQL, then hardware-in-the-loop authorization. |

The current system is not physically READY. `registrationStatus=VERIFIED` and connection ONLINE would still be insufficient without authenticated session and controller evidence.

## E. Acceptance criteria — NOT TESTED

| Criterion | Evidence required | Verification layer/prerequisite | Status |
|---|---|---|---|
| Device authentication rejects unknown/invalid/disabled | Gateway denial and backend audit, no bound robot session | Isolated backend–gateway; D02/D06 | NOT TESTED |
| Registry binding uses backend `robotId` | Credential ID, Device Code and registry record correlation without secret | Disposable DB integration; D01/D06 | NOT TESTED |
| Credential revocation expires active and future sessions | Old-session rejection and failed reconnect | Integration plus robot credential support; D05 | NOT TESTED |
| Target isolation prevents cross-robot commands | Two-robot trace; no delivery to other socket/controller | Isolated protocol test; D06/D08 | NOT TESTED |
| TELEOP rejects stale, wrong-mode or unowned motion | Sequence/expiry/lease decisions and controller input trace | Controller integration; D08/D09/D17 | NOT TESTED |
| Stop ACK is controller-origin and correlated | Matching `stopId`, epoch and timestamp; timeout becomes UNKNOWN | Controller integration; D10/D11 | NOT TESTED |
| Local deadman stops stale input | Timestamped velocity and motor-safe-state observation | Supervised physical test; D12 | NOT TESTED |
| Zero-velocity evidence is actual and fresh | Sensor provenance and timestamped telemetry | Supervised physical test; D13 | NOT TESTED |
| Emergency Stop operates independently | Written procedure and physical observation/measurement | Supervised physical test; D15 | NOT TESTED |
| Reconnect cannot replay movement | New proof/epoch, empty lease/queue and controller trace | Protocol and supervised physical test; D16 | NOT TESTED |

## F. Open risks

- V13 runtime migration is **NOT TESTED** on PostgreSQL disposable; no claim of migration PASS.
- Backend–gateway–BFF runtime integration is **NOT TESTED**. Prior gateway routing checks and backend compile do not establish full integration.
- Hardware authentication is absent; `router.handleSI` binds a client-claimed `robot_id` after administrative lookup, so a gateway robot session does not prove device identity.
- Browser `QUEUED_UNCONFIRMED`, gateway `SENT_UNCONFIRMED`, and backend/gateway HTTP 202 do not prove controller stop or motor state.
- Controller/local deadman, Stop ACK, actual velocity and E-stop are unverified.
- NEVO scalar TELEOP fields have no confirmed mapping to the hardware interface.
- Emergency credential revocation is not operational. `RobotRegistryApi.disable` can reject ONLINE/UNKNOWN connections, so a separate credential revocation path is required.
- `RealRobotAdapter.executeCommand` can record a validation rejection while `MissionApi.sendCommand` still returns 202; this response contract needs software review before physical commands are enabled.
- Existing documentation snapshot files may describe earlier demo capabilities; active safety authority is defined only by the current source and the proposed contracts, never by historical test claims.

## G. Implementation roadmap — proposed boundaries

| Stage | Software responsibility | Robot/hardware responsibility | Exit evidence |
|---|---|---|---|
| RE-01G.4 Device Authentication | Approved schema and provisioning API; backend proof validation; gateway binding, expiry, revalidation and fencing; no bypass. | Unique credential storage, WSS/proof client, replacement and revocation support. | Isolated auth/registry tests with disposable DB; no physical-command enablement. |
| RE-01G.5 Controller Safety Integration | Command ID, sequence, expiry, lease and mode checks; Stop status and telemetry handling. | Local deadman, control arbiter, controller ACK, actual velocity/fault telemetry and independent E-stop. | Protocol tests and owner-approved supervised hardware safety checks. |
| RE-01G.6 Integration Verification | Disposable PostgreSQL migration; isolated backend–gateway–BFF; fault injection and trace review. | Hardware-in-the-loop procedure, physical Stop/deadman/E-stop verification. | Signed acceptance evidence for each criterion, with unresolved risks explicit. |

No later stage begins automatically from this document. The next action is a joint review of D01–D17, with P0 motor safety and credential questions first.
