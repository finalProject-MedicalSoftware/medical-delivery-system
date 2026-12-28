# Kontrak WS robot TIFA — robot fisik ↔ medical-ws

> **LEGACY / HISTORICAL REFERENCE (RE-01G.3 alignment, 2026-11-16).** This records the earlier protocol target and demo decisions; it is **not the active NEVO hardware authentication or controller safety contract**. Current NEVO preparation contracts are [device authentication](nevo-device-auth-contract.md), [controller safety](nevo-controller-safety-contract.md), and [open decisions](nevo-hardware-decisions.md). No robot credential or physical safety capability is established by this historical text.
>
> **Current source delta — EXISTING:** `medical-ws/src/ws/router.js` `handleSI` performs an administrative registry lookup on client-claimed `robot_id`, then replies `ACK_SOFT` with `authenticated:false`; `session-manager.js` stores `authenticated:false`. `handleUIDownlink` and `deliverRobotCommand` require one target and reject movement/other operational commands with `DEVICE_AUTH_UNAVAILABLE`; only targeted TELEOP zero is attempted, with `SENT_UNCONFIRMED` or `UNKNOWN`. There is no broadcast fallback. `medical-dashboard-monitoring/frontend/app/api/ws/command/route.ts` only queues targeted zero Stop as `QUEUED_UNCONFIRMED`. Sections 2–6 below describe the earlier target/demo and must not be used to enable physical commands. The earlier test claims do not establish current end-to-end or controller safety.

> Status: **Kontrak target TIFA lintas fase — direvisi 4/11/2026** (tercatat,
> sesi replikasi protokol WS TIFA, diskusi dengan owner). Revisi: (1) auth
> pindah ke dalam SI (§2–3), (2) duplicate error memakai string persis
> `DUPLICATE_ROBOT_ID`/`DUPLICATE_UI_ID`, (3) downlink dua jalur: relay
> verbatim UI SI→robot (whitelist kode) + envelope `ROBOT_COMMAND` backend
> (§5), (4) roster sesi `/internal/robots`. Implementasi gateway & BFF
> dashboard untuk semuanya sudah aktif dan lulus selfcheck. Perubahan isi
> kontrak = diskusi dan tercatat lebih dulu (AGENTS.md aturan 6), bukan
> diubah diam-diam.

## 1. Sumber protokol

Frame `{code, data}` **verbatim** dari TIFA (`tifa-ws`). Robot fisik
(NEVO) tidak perlu tahu sistem medis — dia bicara protokol TIFA standar.

## 2. Koneksi dan auth

- Endpoint sama dengan UI: `ws://<host>:<WS_PORT><WS_PATH>`.
- Upgrade HTTP boleh anonim; auth asli dilakukan di dalam frame SI (§3),
  berdasarkan `type` identitas:
  - `type: ROBOT` — tanpa token, tidak boleh mendaftar UI.
  - `type: UI` — wajib membawa `token` yang dicek terhadap env
    `WS_AUTH_TOKEN`; jika env kosong → semua SI UI ditolak (fail-closed).
- Header `Authorization: Bearer $WS_AUTH_TOKEN` pada upgrade tetap
  divalidasi **bila dibawa**; gagal → close `4401` (jalur UI lama).
  Tanpa bearer, klien harus SI supaya dapat frame apa pun.
- Frame pertama dari server untuk jalur legacy tetap
  `{"type":"SNAPSHOT_REQUIRED",...}`; klien TIFA mengabaikan frame
  non-`{code,data}`. Jalur `action:"subscribe"` legacy wajib membawa
  bearer ATAU sudah berupa sesi SI-UI, selain itu ditolak.

## 3. Handshake (SI)

Robot → server:

```json
{ "code": "SI", "data": { "type": "ROBOT", "robot_id": "nevo-01" } }
```

Server → robot:

```json
{ "code": "ACK_SOFT", "data": { "robot_id": "nevo-01", "timestamp": "..." } }
```

UI → server (token wajib; identitas UI dipakai untuk downlink dan roster):

```json
{ "code": "SI", "data": { "type": "UI", "ui_id": "monitoring-dashboard", "token": "..." } }
{ "code": "ACK_SOFT", "data": { "ui_id": "monitoring-dashboard", "timestamp": "..." } }
```

Error (socket tetap terbuka kecuali dinyatakan lain):

| Kondisi | Respons |
|---|---|
| `robot_id` bukan string/kosong, payload SI tak valid | `ERROR/INVALID_SI` + close **4003** |
| `robot_id` sudah punya sesi aktif yang hidup | `ERROR/DUPLICATE_ROBOT_ID` (socket baru tetap terbuka; kick hanya bila socket lama sudah DEAD) |
| `ui_id` sudah punya sesi aktif yang hidup | `ERROR/DUPLICATE_UI_ID` (idem) |
| token UI salah / env kosong | `ERROR/UNAUTHORIZED` |
| frame `code` bukan string | `ERROR/INVALID_MESSAGE` |

- `ROBOT` tidak boleh registernya sebagai UI dan sebaliknya (mismatch
  `type` dianggap `INVALID_SI`).

## 3a. Pairing perangkat UI (tablet HMI) — disetujui owner 26/11/2026, diimplementasi di `medical-ws` (uji: `npm run check:pairing`)

> Alasan: token bersama `WS_AUTH_TOKEN` panjang, diketik manual di tiap
> tablet, hilang saat tablet restart, dan satu kebocoran mengenai semua
> klien. Pairing memberi tiap tablet **token perangkat** sendiri yang bisa
> dicabut satu per satu. Jalur token bersama tetap berlaku untuk
> dashboard/BFF (tidak berubah). Acuan perilaku sesi: `reference-app/nevo-app`
> (`WebSocketService.js`), tidak disalin.

### Kode pairing (admin)

- Dibuat lewat `npm run pair -- <ui_id>` di `medical-ws`, atau
  `POST /internal/pairing` dengan header `x-internal-secret`
  (`INTERNAL_PUBLISH_SECRET`, dipakai BFF dashboard). Body `{ "ui_id": "TFUI5" }`.
  Respons: `{ "ui_id", "code", "expires_at" }`.
- `code` berisi 6 digit acak (crypto) dan hanya berlaku sekali.
  Berlaku selama `PAIRING_TTL_SEC` (bawaan 86400 detik = 24 jam), lalu gugur; admin membuat kode baru (dashboard: Pengaturan → Perangkat HMI).
  Kode juga gugur setelah 5 kali percobaan salah.
  Satu `ui_id` hanya punya satu kode aktif; membuat kode baru membatalkan kode lama.
- Kode hanya disimpan di memori gateway (hilang saat restart gateway) dan
  tidak pernah ditulis ke log.
- `GET /internal/pairing` (header `x-internal-secret`) → `{ "devices": [...], "codes": [{ "ui_id", "code", "expires_at", "attempts_left" }] }`.
  `codes` = kode yang masih berlaku, agar dashboard (OPERATOR) bisa menampilkannya lagi setelah halaman dimuat ulang.
  Tambahan 2026-12-04, kompatibel mundur (field baru).
- Kode juga bisa dipakai sebagai QR untuk dipindai tablet. Isi QR:
  `{"ws":"<url>","ui_id":"TFUI5","code":"123456"}`.

### Tablet → gateway (sebelum SI)

```json
{ "code": "PAIR", "data": { "ui_id": "TFUI5", "code": "123456", "instance_id": "<uuid tetap per instalasi>" } }
{ "code": "PAIR_OK", "data": { "ui_id": "TFUI5", "device_token": "<43 karakter base64url>", "paired_at": "..." } }
```

- `device_token` berisi 32 byte acak. Gateway hanya menyimpan
  `sha256(device_token)` bersama `ui_id`, `instance_id`, `paired_at`,
  dan `last_seen` di `DEVICES_FILE` (bawaan `data/devices.json`, volume Docker).
- Satu `ui_id` dipasangkan ke **satu** perangkat. Pairing baru mencabut
  perangkat lama untuk `ui_id` itu. Bila perangkat lama (instance lain) sedang
  tersambung, sesinya ditutup close **4002** `DEVICE_REVOKED`.
- Salah, kedaluwarsa, atau sudah terpakai → `ERROR/PAIR_INVALID`. Pesan sengaja
  sama untuk ketiganya agar tidak membocorkan alasan. Socket tetap terbuka.
  Batas: 5 `PAIR` per socket per menit.

### SI UI dengan token perangkat

```json
{ "code": "SI", "data": { "type": "UI", "ui_id": "TFUI5", "instance_id": "<uuid>", "device_token": "..." } }
{ "code": "ACK_SOFT", "data": { "ui_id": "TFUI5", "auth": "device", "timestamp": "..." } }
```

- `device_token` harus cocok dengan `ui_id` **dan** `instance_id`. Kalau tidak cocok →
  `ERROR/DEVICE_UNPAIRED` (tablet menampilkan "Pasangkan ulang").
- SI dengan `token` (token bersama) tetap diterima seperti §3 dan dibalas dengan `auth: "shared"`.

### Sesi ganda (perubahan aturan duplikat UI)

| Kondisi saat `ui_id` sudah punya sesi hidup | Respons |
|---|---|
| `instance_id` sama (tablet yang sama tersambung ulang; sesi lama = "hantu") | Sesi lama ditutup dengan close **4001** `SESSION_REPLACED`, sesi baru diterima |
| `instance_id` beda | `ERROR/DUPLICATE_UI_ID` (seperti sekarang) |
| `instance_id` beda + `force: true` + auth sah | Sesi lama ditutup dengan **4001**, sesi baru diterima. Hanya dari tombol manual "Ambil alih sesi" di tablet |

Klien yang menerima close **4001** **tidak boleh** reconnect otomatis,
supaya dua perangkat tidak saling menendang. Aturan duplikat ROBOT tidak berubah.

### Mencabut perangkat

- Dari tablet (sesi SI-UI dengan `auth: device`): `{ "code": "UNPAIR", "data": {} }` →
  `UNPAIR_OK`. Token dihapus dari `DEVICES_FILE`, lalu socket ditutup dengan close 1000.
- Dari admin: `npm run pair -- --revoke <ui_id>` atau
  `DELETE /internal/pairing/<ui_id>` (header `x-internal-secret`).
  Sesi hidup milik perangkat itu ikut ditutup dengan close **4002** `DEVICE_REVOKED`.

### Log

Token perangkat dicatat maksimal 4 karakter awal (aturan 7). Kode pairing
tidak pernah dicatat; yang dicatat hanya "kode dibuat untuk TFUI5, berlaku s.d. …".

## 4. Uplink (robot → server)

Setelah SI, setiap frame `{code, data}` dianggap uplink. Server:

1. **Enrich** (tidak mengubah bentuk frame):
   `data.robot_id` (dari identitas sesi) + `data.timestamp` (ISO server) +
   top-level `message_id` (UUID bila tidak ada).
2. **Kafka**: produce ke `simrs.robot.events.v1`, key = `robot_id`
   (at-least-once; order per robot dijamin via key). Tidak ada silent drop
   — Kafka off (bridge HTTP mode) berarti hanya broadcast WS.
3. **Broadcast WS**: frame yang sama (sudah di-enrich) dikirim verbatim
   ke semua sesi UI — baik sesi SI-UI maupun jalur `subscribe` legacy —
   yang match channel `robot:<robot_id>` atau `all`. Gateway juga
   menyimpan `lastCode/lastSeen/status/position/battery` per robot
   (roster) dan mengumumkan join/leave sesi robot.

Kode uplink umum (non-eksklusif; kode tak dikenal tetap dialirkan):
`STATUS`, `ACK`, `READY`, `ERROR`, `POSITION`, `BATTERY`, `GOAL_COMPLETE`,
`MAPPING_STATUS`, `MAPPING_COMPLETE`, `ROBOT_STUCK`,
`EMERGENCY_STOP` (26/11, disetujui: robot berhenti darurat. HMI wajib menghentikan
presentasi dan menampilkan layar henti; data mengikuti kiriman robot,
minimal `robot_id`).

**Status boot (`nevo_diagnostic_node` → `/nevo/ws_out`, didokumentasikan 4/12/2026):**
`INIT {status:"INITIALIZING", init_message}` saat boot, setelah grace period, dan berkala
selama cek topik; `INIT {status:"READY"}` bila semua topik sehat; `ERROR
{error_code:"SYSTEM_BOOT_FAIL"}` bila melewati batas waktu. `READY {mode, ready:true}` dari
`robot_api_node` dikirim tiap 5 dtk (maks 18x) sejak konek **walau diagnostic belum lolos**,
jadi dashboard memprioritaskan `INIT`: status `INITIALIZING` (dengan pesan + lama) →
`READY_UNVERIFIED`, atau `BOOT_FAILED`. Robot yang terlewat INIT/READY tetapi masih mengirim
telemetri tampil `CONNECTED`. `robot_id` diagnostic di-hardcode di launch robot, tetapi
gateway menimpanya dengan identitas sesi.

Frame tanpa SI dulu → `ERROR/NO_SESSION` (socket tetap terbuka).

## 5. Downlink (UI → robot) — dua jalur

### 5a. Relay verbatim sesi SI-UI (baru, aktif)

UI yang sudah SI (`type: UI`) boleh mengirim `{code, data}` downlink
langsung tanpa pembungkus envelope. Gateway relay **verbatim** — frame
diteruskan apa adanya ke robot, tanpa konversi `commandId` dsb.

Aturan gateway `medical-ws`:

- Hanya sesi SI-UI boleh downlink; lainnya → `ERROR/UI_SESSION_REQUIRED`.
- Whitelist kode (`DOWNLINK_CODES`): `TELEOP`, `MOVE`, `OP`, `MODE`,
  `MAPPING_START`, `MAPPING_STOP`, `MAPPING_SAVE`, `MAPPING_FLAG`,
  `MAP_SELECTED`, `MAP_DATA`, `INTERRUPT`, `INTERRUPT_CONFIRM`,
  `INTERRUPT_CANCEL`, `PICKUP_CONFIRM`, `PRESENT_DONE`, `CALL_STATE`,
  `EMERGENCY_STOP`, `ESTOP_RESET` (§5c) — di luar itu
  `ERROR/CODE_NOT_ALLOWED`.
- Target: `data.robot_id` (string, di-inject ulang oleh gateway sebelum
  diteruskan) atau top-level `{action:"robot", id}`; absen → broadcast ke
  semua robot. Robot target offline → `ERROR/ROBOT_OFFLINE` (berisi
  `robot_id`) ke UI pengirim.
- Kode uplink yang dikirim UI (mis. `READY`) dialirkan pula sebagai
  enrichment — tidak diblokir, hanya tidak masuk whitelist downlink.

Sisi dashboard monitoring: dikendalikan lewat BFF (bukan WS langsung dari
browser) — `POST /api/ws/command {code, data}` pada
`medical-dashboard-monitoring/frontend` memvalidasi whitelist yang sama,
`MAP_ID_MUST_BE_INTEGER` untuk `data.map_id`, `RELAY_NOT_CONNECTED` (503)
bila relay belum SI ke gateway, lalu meneruskan frame ke relay. Teleop
halaman `/robots` (tombol hold + WASD, pola TIFA `TeleopDpad`, revisi
3/12/2026) mengirim `{code:"TELEOP", data:{linear,angular,robot_id}}`
**ulang tiap 150 ms selama ditahan** dengan ramp naik 25/50/75/100 %,
ramp turun 75/50/25 % lalu `{linear:0, angular:0}` saat dilepas; tombol
Stop/E-stop/blur tab tetap langsung nol. `linear`/`angular` adalah fraksi
batas gateway (`TELEOP_MAX_LINEAR/ANGULAR`); level Pelan = 0,5 (default),
Normal = 1,0. Kontrol mapping memakai payload §5d.

#### ACK `MAPPING_FLAG` membawa pose (keputusan kontrak — 5/11/2026)

Robot menjawab `MAPPING_FLAG` dengan ACK uplink `{code:"MAPPING_FLAG",
data:{...}}` yang kini **memuat koordinat pose saat flag**: `data.x`,
`data.y`, `data.yaw` (numerik). UI `tifa-web` membaca ACK ini lalu insert
`m_goal` lokal (`goal_type='CUSTOM'`) pada `m_device.active_map_id` milik
`data.robot_id`. Gate: hanya insert bila `data.x` & `data.y` hadir — echo
flag dari UI tidak punya pose sehingga tidak di-insert. Tanpa pose robot,
tidak ada goal koordinat live; jalur prod yang sudah terbukti tetaplah
`POST /api/maps/upload/full` → `saveMapMetadata` (`m_goal` CUSTOM).

### 5c. Stop darurat perangkat lunak `EMERGENCY_STOP` / `ESTOP_RESET` (baru 3/12/2026, pola TIFA)

Robot NEVO **tidak punya E-stop fisik**; ini upaya henti lewat jaringan,
bukan pengganti pengawasan manusia.

| Frame UI → gateway | Data | Aturan |
|---|---|---|
| `EMERGENCY_STOP` | `{robot_id, reason?}` (reason ≤ 80 karakter) | Lolos gate `ALLOW_ROBOT_MOTION`, tanpa rate limit (kategori `stop`), tanpa cek registry backend. Gateway mengirim ke robot berurutan: `EMERGENCY_STOP {robot_id, reason}`, `TELEOP` vektor nol, `INTERRUPT {robot_id}` (cadangan untuk robot yang belum mengenal `EMERGENCY_STOP`; `INTERRUPT` saat robot tidak MOVING dijawab `ACK REJECTED` tanpa efek). Balasan ke UI: `STOP_DELIVERY {robot_id, sent:"EMERGENCY_STOP", outcome:"SENT_UNCONFIRMED"\|"UNKNOWN"}`; dicatat `logger.warn`. |
| `ESTOP_RESET` | `{robot_id}` | Diteruskan verbatim; ikut gate `ALLOW_ROBOT_MOTION`. Tidak melanjutkan misi: misi terjeda tetap butuh `INTERRUPT_CANCEL` (lanjut) atau `INTERRUPT_CONFIRM` (batal). |

**Kunci gateway (25/12/2026, menggantikan "ikut gate" pada baris `ESTOP_RESET`).** `EMERGENCY_STOP` mengunci robot di gateway
(`estop.json`, satu direktori dengan `DEVICES_FILE`), juga bila robot sedang offline. Selama terkunci hanya `EMERGENCY_STOP`, `TELEOP` nol,
`INTERRUPT`, dan kode non-gerak yang diteruskan; selain itu `ERROR {error:"ESTOP_LATCHED"}` (command backend ditolak 409). Robot yang
tersambung lagi menerima ulang frame henti. `ESTOP_RESET` melepas kunci walau robot offline atau gate gerak mati, hanya dari sesi token bersama
(BFF memeriksa OPERATOR); sesi tablet ditolak `ESTOP_RESET_OPERATOR_ONLY`. Frame ke robot tetap ikut gate; bila tidak dikirim, balasannya
`DOWNLINK_SENT {outcome:"LATCH_RELEASED"}`. `ROBOT_PRESENCE` membawa `estop_latched:boolean` dan siaran `EMERGENCY_STOP` membawa `latched:boolean`.
Kunci tidak berlaku untuk perintah lewat WS lokal/USB dan bukan pengganti E-stop fisik.

**Dari tablet ke backend (25/12/2026).** `PICKUP_CONFIRM` dari tablet terpasang yang berhasil dikirim ke robot juga diteruskan ke
`/internal/robot-events` (`collected`, `method`, `source:"HMI"`). `BATTERY` robot memakai `bus_voltage`; `voltage` tetap diterima.

BFF `POST /api/ws/command`: `EMERGENCY_STOP` boleh oleh **semua pengguna
login** (OPERATOR/FARMASI), tanpa gate gerak dan tanpa cek roster,
`reason = "WEB:<username>"`; `ESTOP_RESET` hanya OPERATOR. Tombol STOP
global ada di header dashboard (target semua robot online) dan di Mode
Perawat HMI (`reason:"HMI_PERAWAT"`, layar henti darurat lokal).

Balasan robot yang diharapkan (rancangan, ditiru `fake-robot.js`):
`ACK EMERGENCY_STOP STOPPED`, `ACK ESTOP_RESET RESET|REJECTED`. **Robot
NEVO saat ini belum punya handler** (rencana R2); sampai itu ada, yang
efektif hanya `TELEOP` nol dan `INTERRUPT` (jeda goal Nav2). ACK/WS
terkirim bukan bukti robot berhenti secara fisik.

### 5d. Mapping manual dari web + unggah peta + aktivasi (baru 3/12/2026)

Payload mengikuti `robot_api_node` (`handleMapping*`, `uploadMapToServer`,
`handleMapData`, `handleMapSelected`):

| Frame | Data wajib | ACK robot |
|---|---|---|
| `MAPPING_START` | `status:true` | `STARTED` / `REJECTED` |
| `MAPPING_FLAG` | `status:true, is_auto:false, goal_name` (hanya mode MAPPING) | `FLAGGED` / `REJECTED` |
| `MAPPING_STOP` | `status:false` | `STOPPED` / `REJECTED` |
| `MAPPING_SAVE` | `status:true, map_name, category, category_type` | `SAVED`, lalu robot mengunggah; gagal → `ERROR UPLOAD_ERROR` |
| `MAP_DATA` | `map_id:int, format:"zip", encoding:"base64", payload` | `RECEIVED`; galat `MAP_FORMAT_ERROR`/`MAP_DATA_ERROR` |
| `MAP_SELECTED` | `map_id:int` | `PENDING_MAP_DATA` \| `LOADING` → `SUCCESS`; galat `MAP_FILE_MISSING`/`MAP_LOAD_FAILED`/`MAP_ERROR` |

**Urutan wajib:** `MAPPING_SAVE` selagi masih mode MAPPING, tunggu `ACK SAVED`, baru
`MAPPING_STOP`. Di robot `MAPPING_STOP` menjalankan `nevo_restart.sh nav` (SLAM mati);
save setelah stop gagal (`save_map` tidak tersedia) dan hasil mapping hilang. Web
meminta konfirmasi bila Hentikan ditekan sebelum ada `SAVED`.

Konvensi `goal_name` dari web: `RUANG:NOMOR_BED` (mis. `R-MAWAR-201:A`) atau `RUANG` (kode SIMRS),
selain itu nama bebas `[A-Za-z0-9_.-]{1,60}`. `map_name` `[A-Za-z0-9_.-]{1,60}`
(backend menerima ≤ 100).

**Unggah peta dari robot** — `POST /api/v1/robot-maps/upload` (backend,
multipart, format sama dengan yang robot kirim ke server TIFA
`/api/maps/upload/full`):

- Field: `mapName`, `uploadedBy` (diabaikan), `pgmFile` (.pgm), `yamlFile`
  (.yaml, `image` = nama file PGM), `categories` (diabaikan),
  `destinations` (JSON array ≤ 200: `destination_name`, `x`, `y`, `yaw`,
  `is_home`).
- Mati kecuali `ROBOT_MAP_UPLOAD_ENABLED=true` (404). Bila
  `ROBOT_MAP_UPLOAD_TOKEN` diisi, header `X-Robot-Upload-Token` wajib cocok
  (401). Tanpa sesi/CSRF (robot belum punya identitas perangkat) — hanya
  untuk jaringan uji tepercaya.
- Validasi YAML/PGM sama dengan impor ROS manual (`MapApi.importRos`).
  Disimpan sebagai peta ROS **tidak aktif**, `summary.source="ROBOT_UPLOAD"`,
  `reviewStatus="PENDING_REVIEW"`, `homeBase` dari tujuan `is_home=1`.
- Tiap flag di dalam batas peta → `m_waypoint` (`created_by=ROBOT_UPLOAD`);
  label `RUANG[:BED]` (BED = id atau nomor bed SIMRS, disimpan sebagai id) yang
  ada di direktori SIMRS aktif dan belum dipakai langsung dikaitkan
  `room_code`/`bed_id`, selain itu tanpa ruang/bed.
- Balasan 201: `{id, robotMapId, waypoints, linkedToSimrs, skippedOutOfBounds, reviewStatus}`.

**Nomor peta robot** — migrasi `V21`: `m_mapping_import.robot_map_id`
INTEGER identity unik (robot butuh `map_id` integer; id kita UUID).

**Kirim peta ke robot** — `GET /api/v1/maps/{id}/robot-package` (OPERATOR):
`{mapId, robotMapId, format:"zip", encoding:"base64", payload}` berisi
`map.yaml` + PGM (peta PNG ditolak 409). BFF `POST /api/ws/map-deploy
{mapId, robotId}` (OPERATOR, CSRF, gate `ALLOW_ROBOT_MOTION`, robot harus
online) mengambil paket itu dan mengirim `MAP_DATA`. Halaman Peta menunggu
`ACK MAP_DATA RECEIVED` (30 dtk), mengirim `MAP_SELECTED {map_id}`, menunggu
`ACK MAP_SELECTED SUCCESS` (120 dtk), baru menandai peta aktif di web
(`POST /maps/{id}/activate`). SUCCESS = robot memuat peta, bukan bukti
lokalisasi benar.

### 5b. Envelope ROBOT_COMMAND dari backend (kontrak robot-command.md)

Downlink berjalan lewat jalur yang
sama dengan uplink: backend mem-publish envelope `ROBOT_COMMAND` ke
`POST /internal/publish`; gateway meneruskan frame TIFA
`{code:<command>, data:{...params, robot_id, command_id}}`
ke socket robot terdaftar (`SI`), **tanpa** meneruskan envelope ini ke
topic `simrs.delivery.events.v1` (perintah bukan event delivery). Robot
yang tidak dikenal / offline menghasilkan uplink sintetis
`ROBOT_COMMAND_RESULT {result:"REJECTED", reason:"UNKNOWN_ROBOT"}`
(ke Kafka `simrs.robot.events.v1` + broadcast WS) sehingga dedupe
`commandId` per §5 `robot-command.md` tetap bekerja di kedua arah.

Status implementasi 4/11/2026: jalur 5a dan 5b **aktif** dan diuji
(`medical-ws/e2e.mjs` + `scripts/tifa-selfcheck.js`, 20 asersi).
Endpoint `GET /internal/robots` (header `X-Internal-Secret`, sama seperti
`/internal/publish`) melaporkan daftar robot yang terhubung SI.
Keputusan gate "real" pada §6 dibuka terpisah dengan keputusan tertulis
(setuju 3/11/2026).

### 5e. Frame khusus tablet terpasang (2026-12-26)

Gateway menangani sendiri `HMI_REPORT`, `HMI_ATTENTION`, `HMI_RESUME`, dan `CALL_*` (selain `CALL_STATE`): tidak pernah diteruskan ke robot, tidak ada
perubahan pada protokol robot. Rincian di `hmi.md` "Tambahan 2026-12-26". Gateway membaca `GOAL_COMPLETE`, `ACK`, `INIT`, dan `PICKUP_CONFIRM` yang lewat
hanya untuk mencatat apakah robot sedang berada di samping pasien.

## 6. Fase dan batas klaim

- `sim`: stand-in/simulator boleh dipakai untuk validasi envelope dan UI.
- `gazebo`: wajib membuktikan topic, TF, ACK, watchdog, dan perilaku empat
  command tanpa hardware.
- `real`: **keputusan 3/11/2026 (owner)** — setuju lingkungan real robot
  dibuka untuk integrasi downlink: backend memakai `RealRobotAdapter`
  (`ROBOT_MODE=real`) menggunakan gateway di atas, robot fisik/klien ROS
  menyambung lewat WS dari sisi klien (teleop WASD `±1`, speed `0..2`,
  cancel misi tetap kontrak). Ketentuan yang tetap berlaku sebelum uji
  gerak: robot harus memiliki owner di ruangan, operator di dekat robot
  saat perintah bergerak, dan prosedur stop (cancel + matikan klien robot)
  sudah diketahui — dicatat di dokumen, bukan penghalang kode. Uji
  disconnect/reconnect + watchdog tercakup di checklist owner
  (README prosedur uji robot).

## 7. Label data sintetis

Telemetri dari robot simulasi/ stand-in tetap mengikuti AGENTS.md aturan 1:
label `[MOCK]`/`SIMULATED` diproduksi sumber data (backend/robot sim),
bukan ditulis manual di gateway. Gateway tidak memodifikasi isi `data`
selain field enrichment di §4.


### Tambahan 2026-12-04: label titik pada ACK MAPPING_FLAG
Robot membalas `ACK {command_id:"MAPPING_FLAG", status:"FLAGGED"}` tanpa nama titik. Gateway mengingat `goal_name`
dari downlink `MAPPING_FLAG` terakhir per robot lalu menambahkannya ke ACK berikutnya sebagai `data.goal_name`
(hanya bila robot tidak mengirimnya sendiri). Field tambahan, kompatibel mundur. Koordinat tetap dari frame `POSITION`.
