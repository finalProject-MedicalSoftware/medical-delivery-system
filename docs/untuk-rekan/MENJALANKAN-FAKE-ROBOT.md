# Menjalankan fake-robot (robot tiruan)

Fake-robot adalah skrip Node yang **menyamar sebagai robot NEVO** dan tersambung ke gateway `medical-ws`,
persis seperti robot fisik. Dengan ini web monitoring, backend, dan tablet HMI bisa diuji tanpa robot:
boot/INIT, teleop, mapping (mulai, tandai titik, simpan peta, hentikan), misi, baterai, dan E-stop.

Ada dua fake-robot di proyek ini, jangan tertukar:

| Skrip | Untuk apa | Tersambung ke |
|---|---|---|
| `medical-ws/scripts/fake-robot.js` | **Uji rantai penuh** web → backend → gateway → robot → tablet | gateway `ws://127.0.0.1:8083` (ia klien) |
| `medical-hmi/scripts/fake-robot.mjs` | Uji tampilan tablet saja, tanpa web/gateway | tablet langsung, port `8765` (ia server) |

Dokumen ini membahas yang pertama. Yang kedua ada di lampiran.

---

## 1. Syarat

- Docker Desktop menyala, dan stack sudah pernah jalan sesuai README utama (Tutorial 1–5).
- Node.js 20+ di komputer (fake-robot dijalankan di luar Docker).
- Sekali saja: `cd medical-ws && npm install`.

## 2. Isi `.env` (sekali)

Buka `simrs-dummy/.env`, aktifkan baris berikut (hapus `#`):

```env
ROBOT_MODE=real                 # backend kirim perintah lewat gateway, bukan robot simulasi bawaan
ALLOW_ROBOT_MOTION=true         # izinkan teleop/misi gerak (aman: ini robot tiruan)
ROBOT_MAP_UPLOAD_ENABLED=true   # supaya "Simpan peta" bisa mengunggah peta ke backend
```

Nyalakan ulang service:

```bash
cd simrs-dummy
docker compose --profile apps --profile ws up -d --build
docker compose ps          # semua harus running/healthy
```

Cek cepat: http://localhost:8083/healthz (gateway) dan http://localhost:8082/actuator/health (backend).

## 3. Daftarkan robot (sekali)

Gateway **menolak** robot yang tidak terdaftar dengan status `VERIFIED` (log fake-robot berisi
`UNKNOWN_ROBOT` atau `ROBOT_NOT_ELIGIBLE`).

1. Buka http://localhost:3100, masuk sebagai **operator** → **Robot → Registri** → tambah robot:
   ID **`TFRB5`** (default fake-robot), isi nama dan Device Code apa saja (data sintetis).
   Status jadi `PENDING_VERIFICATION`.
2. Belum ada tombol "verifikasi" di web (alur verifikasi resmi belum dibuat), jadi **khusus database lokal**
   ubah lewat SQL:

```bash
cd simrs-dummy
docker compose exec medical-postgres psql -U nevo -d nevo -c \
  "UPDATE m_robot SET registration_status='VERIFIED', updated_at=now() WHERE robot_id='TFRB5';"
```

Jangan lakukan ini di server bersama/produksi. Mau ID lain? Daftarkan ID itu dan jalankan fake-robot dengan
`ROBOT_ID=<ID>` (bagian 5).

## 4. Jalankan

macOS / Linux:

```bash
cd medical-ws
BOOT_MS=5000 SWAP_MS=8000 npm run fake-robot
```

Windows (PowerShell):

```powershell
cd medical-ws
$env:BOOT_MS=5000; $env:SWAP_MS=8000; npm run fake-robot
```

Log yang benar:

```text
[robot] SI TFRB5 -> ws://127.0.0.1:8083/ws/v1/deliveries
[robot] INIT INITIALIZING: System boot started. Waiting for grace period.
[robot] INIT READY: All system topics OK
```

Di web halaman **Robot**, robot terlihat online. Hentikan dengan `Ctrl+C`.

## 5. Pengaturan (environment variable)

| Variabel | Default | Arti |
|---|---|---|
| `WS_URL` | `ws://127.0.0.1:8083/ws/v1/deliveries` | alamat gateway |
| `ROBOT_ID` / `UI_ID` | `TFRB5` / `TFUI5` | identitas robot dan tablet pasangannya |
| `BOOT_MS` | `15000` | lama "boot" (INIT INITIALIZING) sebelum siap; `0` = langsung siap |
| `SWAP_MS` | `8000` | lama restart stack saat mulai/hentikan mapping |
| `TRAVEL_MS` | `6000` | lama "berjalan" ke tiap tujuan misi |
| `AUTO_PICKUP_MS` | `8000` | obat dianggap diambil otomatis; `0` = tunggu PICKUP_CONFIRM sungguhan |
| `BATTERY` | `87` | baterai awal (%), turun pelan tiap 10 detik |
| `UPLOAD_URL` | `http://127.0.0.1:8082/api/v1/robot-maps/upload` | tujuan unggah peta saat Simpan peta |
| `UPLOAD_TOKEN` | kosong | isi bila backend memakai `ROBOT_MAP_UPLOAD_TOKEN` |

## 6. Yang bisa dicoba

| Dari web | Fake-robot membalas | Tablet HMI menampilkan |
|---|---|---|
| (saat tersambung) | INIT INITIALIZING → INIT READY, READY tiap 5 dtk | layar persiapan → wajah |
| Teleop (Q W E / A D / Z S C) | pose bergeser, POSITION tiap 2 dtk | — |
| **Mulai mapping** | ACK STARTED → restart stack (`SWAP_MS`) → READY mapping | persiapan "mode pemetaan" → layar memetakan |
| **Tandai titik bed** | ACK FLAGGED (+ nama titik dari gateway) | kartu titik ditandai |
| **Simpan peta** | ACK SAVED + unggah `.pgm`/`.yaml` ke backend | — |
| **Hentikan mapping** | ACK STOPPED → restart ke navigasi | persiapan "mode navigasi" → wajah |
| Kirim misi (farmasi) | ACK ENQUEUED → GOAL_COMPLETE per tujuan | perjalanan → tiba → ambil obat |
| **STOP** merah | ACK STOPPED, teleop diabaikan | layar henti darurat |
| **Reset E-stop** | ACK RESET | kembali ke wajah |

Urutan mapping wajib **Simpan peta sebelum Hentikan**, sama dengan robot asli: setelah berhenti, SLAM mati
dan peta tidak bisa disimpan.

## 7. Sambungkan tablet HMI (opsional)

```bash
cd medical-hmi && npm install && npm run dev
```

Web NEVO → **Pengaturan → Sistem → Pasangkan tablet HMI** → isi ID UI `TFUI5` → buat kode 6 digit →
di tablet/browser: Mode Perawat → Pengaturan → Koneksi → Gateway → masukkan kode.

## 8. Masalah umum

| Gejala | Penyebab | Solusi |
|---|---|---|
| `ECONNREFUSED 127.0.0.1:8083` | gateway belum jalan | `docker compose --profile ws up -d`, cek `/healthz` |
| `ERROR UNKNOWN_ROBOT` / `ROBOT_NOT_ELIGIBLE` | robot belum terdaftar / belum `VERIFIED` | bagian 3 |
| `ERROR REGISTRY_UNAVAILABLE` | backend mati atau `INTERNAL_PUBLISH_SECRET` kosong | cek backend health dan `.env` |
| `DUPLICATE_ROBOT_ID` | fake-robot/robot lain ber-ID sama masih tersambung | matikan yang lain, tunggu ±10 dtk |
| Teleop tidak menggeser pose | `ALLOW_ROBOT_MOTION` belum `true`, atau E-stop aktif | bagian 2, atau Reset E-stop |
| Simpan peta gagal | `ROBOT_MAP_UPLOAD_ENABLED` belum `true`, atau mapping sudah dihentikan | bagian 2; simpan sebelum hentikan |
| Web tidak mengirim apa pun ke robot | `ROBOT_MODE` masih `sim` | bagian 2, lalu `up -d --build` ulang |

Jangan jalankan fake-robot bersamaan dengan robot fisik ber-ID sama. Fake-robot hanya meniru frame
WebSocket; keberhasilannya bukan bukti robot fisik aman bergerak.

---

## Lampiran: fake-robot khusus tablet (`medical-hmi`)

Untuk menguji tampilan tablet saja tanpa Docker:

```bash
cd medical-hmi
npm run fake-robot -- --port 8765 --auto
```

Di tablet: Mode Perawat → Pengaturan → Koneksi → **WS lokal** → `ws://<IP komputer>:8765`. Ketik perintah di
terminal: `demo` (urutan lengkap), `arrive`, `phase <NAMA>`, `battery <N>`, `stuck`, `error`, `help`.
