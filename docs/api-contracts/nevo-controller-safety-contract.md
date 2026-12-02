# NEVO Controller Safety Contract

> Status: **PROPOSED — REQUIRES CONFIRMATION** (RE-01G.3, 2026-11-16). This is the active NEVO preparation contract for physical command safety. It does not enable movement. Controller and hardware behavior are **NOT TESTED**. Identity prerequisites are in [device authentication](nevo-device-auth-contract.md); open decisions are in [hardware decisions](nevo-hardware-decisions.md).

## A. Purpose and scope

Define evidence and responsibility from browser command through gateway and robot bridge to controller/motor. The trust boundary ends at each receiver: HTTP 202, WebSocket `send`, robot receipt, controller ACK, zero velocity, and physical stop are different observations. The controller or local control layer must own the primary deadman, independent of network availability. All numerical hardware limits and timeouts remain symbolic pending agreement.

## B. Existing command flow — EXISTING

| Path | Source evidence | Current result and limit |
|---|---|---|
| Browser → BFF | `medical-dashboard-monitoring/frontend/app/api/ws/command/route.ts` (`POST`), `app/lib/ws-relay.ts` (`sendDownlink`), `app/robots/page.tsx` (`canMove`, `enqueue`, `stop`). | Session/role, target and numeric TELEOP checks; only targeted zero velocity accepted. BFF replies `QUEUED_UNCONFIRMED` after WS send is queued, without gateway/controller ACK. `hardwareAuthenticated=false` blocks UI movement. |
| BFF → gateway → robot | `medical-ws/src/ws/router.js` (`resolveTarget`, `handleUIDownlink`), `session-manager.js` (`getRobot`). | Target required; registry checked; movement rejected with `DEVICE_AUTH_UNAVAILABLE`. Zero velocity to one open SI socket may yield `SENT_UNCONFIRMED`. SI robot is not hardware authenticated. |
| Backend → publisher → gateway | `medical-backend/src/main/java/id/nevo/monitoring/MissionApi.java` (`sendCommand`), `RealRobotAdapter.java` (`executeCommand`), `InternalPublisher.java` (`publishCommandChecked`), `medical-ws/src/ws/server.js` (`handlePublish`), `router.js` (`deliverRobotCommand`). | Backend real mode requires VERIFIED and gateway HTTP 202 before its 202. Gateway only accepts targeted `CMD_TELEOP_DRIVE` with zero values while device auth is unavailable; other operational commands return 409. Gateway 202 is `SENT_UNCONFIRMED`, not execution. |
| Robot bridge → ROS/controller | No verified NEVO controller ACK or motor feedback contract in the inspected backend/gateway/BFF code. | Hardware behavior is **REQUIRES CONFIRMATION**. No source-level assertion here establishes physical stop. |

Gateway `eventId` dedupe exists for HTTP envelopes; it is not controller `commandId` dedupe. No command expiry, sequence, control lease, or controller ACK correlation is implemented across these paths. `RealRobotAdapter` stores commands in `t_robot_command`; backend does not consume controller results. Its validation-rejection path can return an API 202 after recording a rejected command: this is a documented follow-up risk, not changed in RE-01G.3. Sources: `RealRobotAdapter.executeCommand/reject`, `MissionApi.sendCommand`.

## C. TELEOP contract — PROPOSED, REQUIRES CONFIRMATION

| Field/rule | Proposed requirement |
|---|---|
| Target | Backend-issued `robotId` exactly matches authenticated session binding; no broadcast or empty target. |
| Identity and ownership | `sessionId`, `sessionEpoch`, `controlLeaseId`, authorized operator identity and TELEOP mode. |
| Idempotency/order | `commandId` and monotonic `sequence` scoped to robot plus session epoch; reject duplicate, old and out-of-order movement frames. |
| Velocity | Explicit linear and angular components, coordinate frame, units and conversion to controller input. Final range, axis mapping and acceleration limits are **REQUIRES CONFIRMATION**. |
| Time | Device/source timestamp plus gateway receive time and `validUntil`; reject future-invalid or expired frames. `T_command`, `T_clockSkew` are symbolic. |
| Zero | Exact zero is a Stop request with correlation ID, not proof motor velocity is zero. |
| Admission | Authenticated target, VERIFIED registry, fresh controller telemetry, no fault/e-stop, correct mode and active lease are all required for nonzero motion. |

**EXISTING shape:** BFF sends `{code:"TELEOP",data:{robot_id,linear,angular}}` with scalar numbers; backend command uses `CMD_TELEOP_DRIVE` with scalar `params.linear/angular`. Source validates software ranges, but those ranges are not confirmed hardware limits. The internal TIFA ROS reference `tifa_robot_api/src/robot_api_node.cpp` (`handleTeleop`) reads vector paths `data.linear.x` and `data.angular.z` and publishes `TwistStamped`; it does not establish NEVO hardware compatibility. The mapping and units are **REQUIRES CONFIRMATION** before any nonzero command is enabled.

Evidence levels must be reported separately: API accepted → gateway forwarded → robot received → controller ACK → velocity applied → physical motion/stop. None of the later levels follows automatically from an earlier one.

## D. Stop contract — PROPOSED, REQUIRES CONFIRMATION

| State | Required evidence | Existing support |
|---|---|---|
| `REQUESTED` | Operator/UI or safety subsystem issued a targeted `stopId` | UI has `stop()`; no shared `stopId`. |
| `QUEUED_UNCONFIRMED` | BFF queued frame on its WS socket | **EXISTING** BFF response. |
| `SENT_UNCONFIRMED` | Gateway attempted send to one robot socket | **EXISTING** gateway response. |
| `ROBOT_RECEIVED` | Robot bridge ACK with matching `stopId` and epoch | **PROPOSED**. |
| `CONTROLLER_ACKNOWLEDGED` | Controller ACK of zero-velocity/safe-state request | **PROPOSED**. |
| `VELOCITY_ZERO_CONFIRMED` | Fresh actual-velocity telemetry within approved tolerance | **PROPOSED; REQUIRES CONFIRMATION**. |
| `PHYSICAL_STOP_CONFIRMED` | Independent sensor or supervised physical evidence, if available | **PROPOSED; REQUIRES CONFIRMATION**. |
| `UNKNOWN` | Offline, timeout, invalid/missing ACK or telemetry | **EXISTING** uncertainty outcome; never claim success. |

Stop is targeted, prioritized above movement, idempotent by `stopId`, and permitted when operational readiness is absent **only for an already authenticated and bound target**. No unauthenticated broadcast or arbitrary robot ID bypass is proposed. Existing zero-velocity forwarding to a registry-eligible but unauthenticated SI session remains a best-effort attempt; it cannot be counted as the safety mechanism. On `T_stopAck` timeout, report UNKNOWN and rely on local deadman/E-stop. Retry uses the same ID only if controller idempotency is confirmed. A gateway ACK is not a controller ACK; one zero frame is not proof of motor stop.

## E. Deadman and watchdog — PROPOSED

| Layer | Responsibility | Existing evidence |
|---|---|---|
| Frontend | Hold-to-move; release, blur, hidden-tab and connection-loss cancellation; show uncertainty. | Partial in `app/robots/page.tsx`. |
| Gateway | Check auth, target, lease, sequence and expiry; reject stale commands and never replay velocity on reconnect. | Target isolation and movement denial exist; lease/expiry/sequence absent. |
| ROS bridge | Detect WS/ROS/controller link loss, suppress stale velocity and signal local stop. | **REQUIRES CONFIRMATION** for NEVO hardware. |
| Controller/local control | Primary `T_velocity` deadman: stale input leads to a safe state even with no browser/gateway. Safe startup and reconnect; arbitrate velocity sources. | **REQUIRES CONFIRMATION**. |
| Hardware | Independent E-stop, motor fault response and watchdog behavior. | **REQUIRES CONFIRMATION**. |

`T_velocity`, `T_bridge`, `T_stopAck`, `T_lease`, `T_fresh`, velocity tolerance and limits are parameters to approve with the hardware team, not values chosen by this document.

## F. Disconnect and reconnect — PROPOSED

| Event | Detecting layer and symbolic deadline | Safe response; displayed evidence |
|---|---|---|
| Browser/tab or BFF loss | Frontend/BFF and lease expiry `T_lease` | Stop request if channel survives; no new movement; UNKNOWN until controller evidence. |
| Gateway unavailable/restart | Bridge `T_bridge`; gateway after restart | Local watchdog enters safe state; new auth and epoch required; connection UNKNOWN/OFFLINE. |
| Robot WS disconnect | Gateway ping/pong `T_ws`, bridge locally | Remove session, release lease, local deadman; OFFLINE means socket lost, not physically stopped. |
| ROS bridge loss | Controller `T_bridge` | Controller safe state; readiness UNKNOWN/NOT_READY. |
| Controller communication loss | Bridge/controller `T_controller` | Inhibit motor commands and surface fault if telemetry exists; otherwise UNKNOWN. |
| Backend/registry loss | Gateway validation/revalidation `T_registry` | Fail closed for new authority; suspend session and new movement; local watchdog protects motor. |
| Robot restart/reconnect | Controller startup and gateway handshake | Boot in safe state, discard old velocity/lease, authenticate with new epoch, require fresh telemetry before readiness. |

Detection and motor response times are **REQUIRES CONFIRMATION**. Network OFFLINE events do not prove Stop.

## G. Control ownership — PROPOSED

One active control lease per robot. TELEOP and autonomous navigation cannot provide competing velocity. A mode switch revokes or pauses the old source, establishes safe/zero input, receives a controller mode-transition ACK, then grants a new lease. Lease expiry, operator loss or session replacement rejects new movement. Controller-side priority places emergency stop and local safety above network command. HMI has no implicit motor-control privilege. Ownership, arbitration and handover are **REQUIRES CONFIRMATION** with the robot team.

## H. Telemetry and readiness

| Axis | Authority and interpretation |
|---|---|
| Registration | **EXISTING** backend `registrationStatus`: DRAFT/PENDING_VERIFICATION/VERIFIED/DISABLED/ARCHIVED. VERIFIED is administrative eligibility, not physical readiness. |
| Connection | **EXISTING** gateway/backend ONLINE/OFFLINE/UNKNOWN, based on open SI socket; current robot session is unauthenticated. |
| Operational | **PROPOSED** controller IDLE/BUSY/ERROR/UNKNOWN, sourced from authenticated, fresh telemetry. |
| Readiness | **PROPOSED** READY/NOT_READY/UNKNOWN only from controller evidence, mode, faults and freshness. WebSocket ping/pong and client `READY` frame alone are insufficient. |

**PROPOSED minimum telemetry:** bound `robotId`, source timestamp and gateway receive timestamp, controller connection, mode, navigation state, actual velocity, fault, E-stop state, command/Stop ACK correlation, battery if available. Agree `T_telemetry`, `T_fresh`, clock synchronization and stale handling. Missing, stale or untrusted data produces UNKNOWN/NOT_READY and blocks movement. `router.handleUplink` currently overwrites `data.timestamp` with server time and marks `device_authenticated:false`; the proposed design must preserve both source and receive times after authentication.

## I. Safety requirement matrix

Status describes **EXISTING source**, not the proposed contract.

| Requirement | Frontend | Gateway | ROS/controller | Hardware | Existing status | Dependency / verification layer |
|---|---|---|---|---|---|---|
| Device authentication | Motion blocked | No device proof | Unknown | Unknown | MISSING | Credential integration / isolated then hardware |
| Target isolation | Target required | Single target | Unknown | — | PARTIAL | End-to-end multi-robot trace |
| TELEOP deadman | Hold/release/blur | No physical guarantee | Unknown | Unknown | PARTIAL | Local watchdog / hardware |
| Velocity expiry | No final expiry | No `validUntil` | Unknown | Unknown | MISSING | Sequence/expiry and local timeout |
| Stop ACK | Unconfirmed | Unconfirmed | Unknown | Unknown | MISSING | Controller correlation / hardware |
| Zero-velocity evidence | None | None | Unknown | Unknown | REQUIRES CONFIRMATION | Actual velocity telemetry / hardware |
| Controller disconnect | Warning partial | Socket OFFLINE | Unknown | Unknown | UNKNOWN | Fault response / hardware |
| Mode arbitration | Motion disabled | No lease | Unknown | Unknown | MISSING | Controller mode ACK / hardware |
| READY telemetry | No authoritative source | No controller proof | Unknown | Unknown | REQUIRES CONFIRMATION | Semantics and freshness |
| Emergency Stop | No physical control | No safety authority | Unknown | Unknown | UNKNOWN | Independent E-stop / hardware |
| Safe reconnect | UI generation guard | New socket; no velocity backlog | Unknown | Unknown | PARTIAL | Session epoch and local reset |
| Replay prevention | UI generation guard | HTTP event dedupe | Unknown | — | PARTIAL | Command sequence and controller idempotency |

## J. Hardware dependencies — REQUIRES CONFIRMATION

Motor command interface and ROS mapping; velocity units/axes/limits and update interval; local watchdog and fault response; Stop schema and controller ACK; measured velocity and sensor provenance; E-stop design; mode arbitration; safe startup/reconnect; telemetry frequency and timestamp source. A reference ROS implementation cannot settle the NEVO hardware contract.

## K. Acceptance criteria — NOT TESTED

| Expected behavior | Required evidence | Condition/layer |
|---|---|---|
| No-target or broadcast movement rejected; no frame reaches other robot | Two-target gateway trace | Isolated protocol integration after auth contract |
| Non-authenticated, non-VERIFIED or non-READY target cannot move | Backend/gateway decisions and controller log | Isolated integration, then hardware |
| Old/expired/out-of-order velocity rejected after disconnect/reconnect | Epoch/sequence trace and controller input record | Protocol simulation and supervised hardware |
| Only one lease/mode commands velocity | Arbiter log and mode ACK | Controller integration |
| Input timeout enters approved safe state locally | Timestamped actual velocity and motor observation | Supervised physical test |
| Stop ACK refers to the same `stopId` and epoch | Controller-origin ACK, not socket send | Controller integration |
| Zero velocity and physical stop are reported only with their own evidence | Fresh velocity sensor and, if available, independent stop observation | Supervised physical test |
| E-stop works without gateway/browser | Hardware measurement and documented procedure | Supervised physical test |

All criteria remain **NOT TESTED**. Movement must stay blocked until authentication, controller safety and physical evidence are accepted.
