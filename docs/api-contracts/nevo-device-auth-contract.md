# NEVO Device Authentication Contract

> Status: **PROPOSED — REQUIRES CONFIRMATION** (RE-01G.3, 2026-11-16). This is the active NEVO preparation contract for device identity. No hardware credential protocol is implemented. Physical operation is **BLOCKED**; all acceptance criteria are **NOT TESTED**. See [hardware decisions](nevo-hardware-decisions.md) and [controller safety](nevo-controller-safety-contract.md).

## A. Purpose and scope

Separate administrative registration, proof of device possession, connection, and operational readiness across the backend, WebSocket gateway, robot bridge, and HMI. This document specifies the proposed integration boundary; it does not authorize movement or create an API, credential, or database migration. The hardware team must confirm transport and secure storage capabilities.

## B. Existing identity model — EXISTING

| Item | Current contract and evidence | Limit |
|---|---|---|
| `robotId` | Stable `m_robot.robot_id` primary key; `t_robot_command.robot_id` references it. `RobotRegistryApi.register` issues an ID when absent and `update` rejects changing it. Source: `medical-backend/src/main/resources/db/migration/V8__robots_and_commands.sql`, `medical-backend/src/main/java/id/nevo/monitoring/RobotRegistryApi.java`. | SI `robot_id` is still client supplied. |
| `deviceCode` | Optional `m_robot.device_code`, unique when non-null; create with a code becomes `PENDING_VERIFICATION`, without one `DRAFT`. V13 also adds `internal_ip`, `ssid`, `registration_status`, `updated_at`, `disabled_at`. Source: V13 and `RobotRegistryApi.register/update`. | Identifier, not a credential or proof. V13 runtime migration is **NOT TESTED**. |
| Registration | `DRAFT`, `PENDING_VERIFICATION`, `VERIFIED`, `DISABLED`, `ARCHIVED`; no manual Set Verified endpoint. Admin-only mutation is configured in `SecurityConfiguration`. Source: V13, `RobotRegistryApi`, `SecurityConfiguration`. | There is no legitimate process yet to reach VERIFIED. |
| Registry lookup | `GET /internal/robots/{robotId}/eligibility`, `X-Internal-Secret`; body `{robotId,registrationStatus,eligible}` and only VERIFIED is eligible. Gateway `registry-client.lookup` checks body and fails closed after a two-second timeout. Source: `RobotGatewayRegistryApi.eligibility`, `registry-client.js`. | Shared interservice secret authenticates the caller, not the physical device. |
| Gateway session | `server.js` accepts an anonymous upgrade; `session-manager.attach` creates the socket record; `router.handleSI` looks up the **claimed** `robot_id` and calls `attachRobot` with `authenticated:false`. `ACK_SOFT` is not hardware authentication. | No robot credential, handshake deadline, session expiry, or periodic registration revalidation exists. |
| Duplicate/reconnect | `attachRobot` rejects a second open socket with the same ID and discards a closed ghost; `detach` removes identity on close. Gateway ping/pong detects dead sockets. | No session epoch, controller fencing, or forced expiry on revocation. |

`GET /internal/robots` on the gateway lists open SI robot sockets, including unauthenticated ones; ONLINE therefore does not imply authenticated or READY. Sources: `medical-ws/src/ws/server.js` (`handleListRobots`), `session-manager.js` (`listRobots`), `medical-backend/src/main/java/id/nevo/monitoring/RealRobotAdapter.java` (`getRobots`).

## C. Credential architecture — PROPOSED, REQUIRES CONFIRMATION

Each robot device has one or more versioned **unique** credentials during controlled rotation. The backend owns the authoritative binding `credentialId -> deviceCode -> m_robot.robot_id`; neither `deviceCode` nor a claimed `robotId` authenticates a device. Credential material must never enter source control, logs, URLs, or query parameters. Gateway-to-backend validation requires a protected, authenticated service channel distinct in purpose from device proof.

| Choice | Provisioning and validation | Revocation/rotation | Main dependency |
|---|---|---|---|
| Unique device token | Provision a random per-device bearer secret; device sends it only over WSS; backend stores a verifier/hash and validates through an internal service API. | Revoke by credential ID; expire bound sessions; allow short, audited overlap during rotation. | Protected credential storage and TLS on device. |
| HMAC challenge-response | Per-device secret signs a gateway nonce, context, and expiry; backend checks one-time nonce and signature. | Version secrets and invalidate nonce/session state on rotation. | Crypto support, nonce storage, clock-skew policy. |
| mTLS certificate | Unique certificate/private key; trusted termination validates chain and maps certificate identity to registry. | Certificate/CA lifecycle and revocation. | PKI and protected private key on device and termination point. |

**Interim recommendation:** unique token over WSS for the smallest integration change, conditional on hardware confirming TLS and secure storage. Otherwise choose HMAC or mTLS together with the hardware team. No shared fleet token or development bypass may permit physical commands. Proposed credential schema (ID, verifier, status, version, expiry, revocation and audit) is outside V13 and requires a later approved migration; none is created here.

Provisioning is an authorized, audited operation separate from registration. Never disclose an existing credential through a read API. Rotation issues a new version, verifies the new device, revokes the old version, and fences old sessions. Theft or board loss requires immediate credential revocation even if the robot is ONLINE or connection UNKNOWN; existing `RobotRegistryApi.disable` requires inactivity and cannot serve as the only emergency revocation path.

## D. Proposed handshake — PROPOSED, REQUIRES CONFIRMATION

1. Robot opens **WSS**. Gateway creates `CONNECTED_UNAUTHENTICATED` with deadline `T_handshake`; only handshake frames are allowed.
2. Device submits `deviceCode` and a public `credentialId` plus proof according to the selected option. A claimed `robotId`, if present for compatibility, is advisory.
3. Gateway asks the backend over the authenticated service channel to verify proof, credential status, binding, and `registrationStatus`. Backend returns the authoritative `robotId` and expiry only on success.
4. Gateway binds the socket to that backend `robotId`, `sessionId`, and `sessionEpoch`; state becomes `AUTHENTICATED_NOT_READY`. It becomes eligible for operational commands only after independent controller telemetry establishes readiness and control authorization.
5. Revalidate at `T_revalidate` or on revocation/status change. At `T_session` expiry, backend unavailability, or failed revalidation, enter `SUSPENDED`/`EXPIRED`, reject movement, release leases, and close the session as appropriate.
6. Reconnect always starts with fresh proof, a new epoch, and no queued velocity or inherited control lease.

`T_handshake`, `T_revalidate`, and `T_session` are symbolic until approved. Proposed states: `CONNECTED_UNAUTHENTICATED`, `AUTH_PENDING`, `AUTHENTICATED_NOT_READY`, `READY` (controller evidence only), `SUSPENDED`, `EXPIRED/CLOSED`. A failed proof cannot become `ACK_SOFT` authentication. Duplicate active identity is rejected by default; replacement needs an authorized operation that fences the old epoch before the new one can control anything.

## E. Device lifecycle — PROPOSED transitions over EXISTING statuses

| Status | Existing meaning | Proposed operational rule |
|---|---|---|
| DRAFT | New/legacy record without complete device evidence. | No credential-based operation; assign Device Code through Admin workflow. |
| PENDING_VERIFICATION | Code supplied or changed. | Provision unique credential, verify possession and physical-to-registry binding through an auditable process. Handshake success alone does not imply READY. |
| VERIFIED | Allowed by registry lookup, but no legitimate promotion flow exists yet. | Only a verified process may set it; movement still requires authenticated session, fresh controller telemetry, mode and lease. |
| DISABLED | Ineligible in registry. | Revoke credentials and expire sessions; preserve history. |
| ARCHIVED | Ineligible; `RobotRegistryApi` blocks editing archived rows. | Retain history; no credential reuse by default. |

Board replacement keeps `robotId` and command/mission history, revokes old credentials, changes `deviceCode` on the same record, and returns to PENDING_VERIFICATION. V13's partial unique index prevents a non-null Device Code from being assigned to two records, including archived records; any reuse policy needs an explicit decision and later schema/process review. Unknown or duplicate devices fail closed.

## F. HMI identity — PROPOSED, REQUIRES CONFIRMATION

Use a separate HMI device/session identity, explicitly paired with `robotId` and limited to approved HMI actions. HMI does not inherit motor control from the robot's credential or from physical attachment. Pairing, replacement, multi-client rights and revocation require an audit trail. The older `hmi.md` describes a mock-phase client and is not a hardware identity contract. HMI hardware storage and rights remain unconfirmed.

## G. Error and security handling — PROPOSED

| Condition | Result |
|---|---|
| Invalid/revoked credential, expired proof, unknown Device Code, or wrong binding | Deny authentication; do not attach a robot identity; record non-sensitive reason and correlation ID. |
| DRAFT, PENDING_VERIFICATION, DISABLED or ARCHIVED | Deny operational session/command. |
| Backend unavailable or invalid response | Fail closed; no cached eligibility grants new command authority. |
| Duplicate active identity | Reject newcomer unless authorized replacement fences old epoch. |
| Session expiry/revocation while connected | Revoke lease, reject new commands, disconnect/fence session; controller local watchdog handles loss of input. |

Logs may contain public IDs and reason codes, never proof/secret. A network Stop to an already bound target remains an uncertain safety attempt, not evidence of physical stopping; see the safety contract.

## H. API and message contract

**EXISTING:** `GET /internal/robots/{robotId}/eligibility` with `X-Internal-Secret`; success `{robotId,registrationStatus,eligible}`, unknown robot 404, missing/wrong secret 401. `router.handleSI` currently receives `{code:"SI",data:{type:"ROBOT",robot_id}}`; success is `ACK_SOFT` with `authenticated:false`. Source: `RobotGatewayRegistryApi`, `registry-client.js`, `router.js`. These fields must not be presented as device proof.

**PROPOSED, NOT IMPLEMENTED:** A dedicated internal validation endpoint and WS exchange require versioning and joint approval. Illustrative public-fields-only envelope:

```json
{"type":"DEVICE_HELLO","v":2,"messageId":"example-message-id","deviceCode":"example-device","credentialId":"example-credential-id","nonce":"example-nonce"}
```

The proof is intentionally omitted; its transport and format depend on the credential choice. Proposed response fields: `messageId` correlation, `resultCode`, backend-issued `robotId`, `sessionId`, `sessionEpoch`, `expiresAt`. Proposed error codes: `INVALID_CREDENTIAL`, `UNKNOWN_DEVICE`, `REGISTRATION_INELIGIBLE`, `CREDENTIAL_REVOKED`, `DUPLICATE_IDENTITY`, `REGISTRY_UNAVAILABLE`, `SESSION_EXPIRED`; exact HTTP/WS mapping is **REQUIRES CONFIRMATION**. The existing `X-Internal-Secret` must not be reused as a fleet device credential.

## I. Hardware dependencies — REQUIRES CONFIRMATION

Device Code format and physical provenance; WSS and certificate validation; protected credential storage and secure provisioning; supported token/HMAC/mTLS option; safe credential erase on board replacement; HMI device identity and pairing capabilities. None of these are inferred from an open socket or a ROS topic.

## J. Acceptance criteria — NOT TESTED

| Criterion | Required evidence | Layer |
|---|---|---|
| Unknown, invalid, revoked and disabled device denied | Backend decision/audit plus gateway without operational session | Isolated backend–gateway integration |
| Correct credential binds only to its registered `robotId` | Registry record, credential ID and session binding trace without secret | Integration with disposable database |
| Duplicate and replacement fence old session | Two-session trace; old epoch command rejected | Gateway/bridge protocol simulation |
| Backend unavailable and expiry fail closed | No new command; session suspended; no fallback | Isolated fault injection |
| Reconnect requires new proof and no old lease/velocity | New session/epoch trace and controller behavior | Protocol simulation, then supervised hardware |

All criteria are **NOT TESTED** in RE-01G.3. V13 runtime migration and full software integration remain **BLOCKED** pending isolated environments.
