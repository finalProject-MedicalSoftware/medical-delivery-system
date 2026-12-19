<div align="center">

<img src="medical-dashboard-monitoring/frontend/public/images/nevo/nevo-fullbody.webp" alt="Robot NEVO" height="340" />

# NEVO — Robot Pengantar Obat Rumah Sakit

**Dari resep di farmasi sampai obat diterima pasien di ruang rawat.**
Web monitoring & kendali, gateway robot, integrasi SIMRS, dan wajah robot (HMI) dalam satu repo.

`Spring Boot` · `Next.js` · `Node.js WebSocket` · `PostgreSQL` · `Redpanda/Kafka` · `ROS 2 (robot)`

</div>

> **Prototipe tugas akhir dengan data sintetis.** Bukan sistem klinis produksi. Status simulasi selalu
> ditandai (`[MOCK]`/`SIMULATED`), dan keberhasilan kirim perintah ≠ bukti robot fisik bergerak aman.

---

## Galeri

| Wajah robot (HMI tablet) | Edukasi aturan pakai | Serah-terima obat (animasi 3D) |
|---|---|---|
| <img src="docs/assets/readme/hmi-face.jpg" alt="Wajah robot di tablet HMI" /> | <img src="docs/assets/readme/hmi-card.jpg" alt="Kartu aturan pakai: 2 kapsul dengan air" /> | <img src="docs/assets/readme/hmi-scene.jpg" alt="Animasi pasien mengambil obat dari tray robot" /> |

| Web monitoring & kendali NEVO | SIMRS Dummy (farmasi) |
|---|---|
| <img src="docs/assets/readme/dash-login.jpg" alt="Halaman masuk dashboard NEVO" /> | <img src="docs/assets/readme/simrs.jpg" alt="Halaman masuk SIMRS Dummy" /> |

---

## Cara kerja dalam 6 langkah

1. **Resep** — dokter menulis resep di SIMRS, apoteker memverifikasi dan menyiapkan obat.
2. **Misi** — Farmasi memilih kartu pasien di web NEVO; sistem menyusun manifest (1 pasien = 1 kompartemen tray).
3. **Kirim** — misi dikirim sekarang atau terjadwal; backend meneruskan ke robot lewat gateway.
4. **Berjalan** — robot bernavigasi ke bed; posisi, baterai, dan status tampil langsung di web.
5. **Tiba** — tablet di robot menyapa pasien, menjelaskan aturan pakai dengan animasi, bisa video call.
6. **Serah-terima** — pasien mengambil obat sendiri; status `COLLECTED` / `NOT_COLLECTED` kembali ke SIMRS.

Alur data: `SIMRS Dummy → (outbox + webhook) → medical-backend → (bridge HTTP / Kafka) → medical-ws → robot, tablet HMI, web (SSE)`.

## Isi repo

| Folder | Peran | Teknologi |
|---|---|---|
| [`medical-backend/`](medical-backend) | REST API, misi & manifest, sesi/role, integrasi SIMRS, adapter robot `sim`/`real` | Spring Boot 3, Java 21, PostgreSQL, Flyway |
| [`medical-ws/`](medical-ws) | Gateway WebSocket robot ↔ web ↔ tablet: pairing tablet, teleop, mapping, E-stop | Node.js, `ws`, KafkaJS (opsional) |
| [`medical-dashboard-monitoring/frontend/`](medical-dashboard-monitoring/frontend) | Web monitoring & kendali + BFF/SSE | Next.js (App Router), TypeScript |
| [`simrs-dummy/`](simrs-dummy) | SIMRS tiruan: pasien, bed, resep, gelang QR + **Docker Compose seluruh stack** | Next.js, Prisma |
| `medical-hmi/` | Wajah robot di tablet (repo terpisah: `finalProject-MedicalSoftware/medical-hmi`) | React, Vite, Three.js |
| [`docs/`](docs) | Kontrak API (`docs/api-contracts/`), analisis, panduan | Markdown |

Peran pengguna: **OPERATOR** (monitoring, teleop, peta, registri robot) dan **FARMASI** (buat/kirim/batal misi).
Keduanya bisa membuka Pengaturan.

---

## Tutorial

### 1. Siapkan alat

- Docker Desktop (cara termudah), **atau** Node.js 20+, JDK 21 + Maven, PostgreSQL 17
- Git, dan ±8 GB RAM bebas bila semua service jalan bersamaan

### 2. Ambil kode

```bash
git clone git@github.com:finalProject-MedicalSoftware/medical-delivery-system.git
cd medical-delivery-system
# HMI tablet ada di repo sendiri (opsional):
git clone git@github.com:finalProject-MedicalSoftware/medical-hmi.git
```

### 3. Isi rahasia lokal

```bash
cd simrs-dummy
cp .env.example .env
```

Isi password database, `INTERNAL_PUBLISH_SECRET`, `WS_AUTH_TOKEN`, `QR_SIGNING_SECRET`, dan token SIMRS dengan
string acak unik. File `.env` **tidak pernah di-commit**. Nilai yang harus sama antar-service sudah dirangkai
oleh compose dari satu file ini.

### 4. Nyalakan semua service

```bash
docker compose --profile apps --profile ws up -d --build
docker compose ps
```

| Profil | Yang menyala |
|---|---|
| *(tanpa profil)* | 2 PostgreSQL saja |
| `apps` | + SIMRS web, relay webhook, backend, dashboard |
| `ws` | + Redpanda (Kafka) dan gateway `medical-ws` |

Isi data contoh SIMRS (sekali saja):

```bash
docker compose exec simrs-web npx prisma migrate deploy
docker compose exec simrs-web npx prisma db seed
```

### 5. Buka aplikasinya

| Aplikasi | Alamat | Akun demo (lokal saja) |
|---|---|---|
| Web NEVO | http://localhost:3100 | `operator` / `operator-local-change-me`, `farmasi` / `farmasi-local-change-me` |
| SIMRS Dummy | http://localhost:3000 | lihat panel "Akun demo" di halaman masuk |
| Backend (health) | http://localhost:8082/actuator/health | — |
| Gateway (health) | http://localhost:8083/healthz | — |

Ganti semua password demo sebelum dipakai di luar komputer lokal.

### 6. Coba pengantaran pertama (tanpa robot)

1. Masuk SIMRS → buat/verifikasi resep untuk pasien rawat inap contoh.
2. Masuk web NEVO sebagai **farmasi** → **Misi** → pilih kartu pasien → tinjau manifest → **Kirim Misi Sekarang**.
3. Dengan `ROBOT_MODE=sim`, backend memakai robot simulasi: pantau status di **Dashboard** dan **Misi**.

### 7. Robot tiruan + tablet HMI (uji integrasi tanpa robot fisik)

```bash
# terminal 1 — robot tiruan yang meniru frame robot asli (boot, teleop, mapping, baterai)
cd medical-ws && BOOT_MS=5000 SWAP_MS=8000 npm run fake-robot

# terminal 2 — wajah robot di browser/tablet
cd medical-hmi && npm install && npm run dev
```

Panduan lengkap (isi `.env`, daftarkan robot `TFRB5`, variabel, masalah umum):
[docs/untuk-rekan/MENJALANKAN-FAKE-ROBOT.md](docs/untuk-rekan/MENJALANKAN-FAKE-ROBOT.md).

Robot asli (Raspberry Pi) + tablet HMI dari laptop Windows, termasuk prompt untuk Codex:
[docs/untuk-rekan/SETUP-ROBOT-RASPI-TABLET-CODEX.md](docs/untuk-rekan/SETUP-ROBOT-RASPI-TABLET-CODEX.md).

**Pasangkan tablet:** web NEVO → **Pengaturan → Sistem → Pasangkan tablet HMI** → buat kode 6 digit (berlaku
24 jam, sekali pakai) → di tablet: Mode Perawat → Pengaturan → Koneksi → Pasangkan. Token perangkat berlaku
sampai dicabut. Kode hilang bila gateway restart, buat ulang setelah rebuild.

### 8. Kendalikan robot dari web (OPERATOR)

Buka **Robot**:

| Fitur | Cara |
|---|---|
| Teleop | tahan tombol di layar atau keyboard **Q W E / A D / Z S C** (W/S maju-mundur, A/D putar, Q/E/Z/C serong); lepas = berhenti |
| Kecepatan | Pelan 50% / Normal 100% dari batas gateway `TELEOP_MAX_LINEAR` / `TELEOP_MAX_ANGULAR` |
| Mapping | **Mulai mapping** → tunggu robot siap → jalankan robot → **Tandai titik bed** → **Simpan peta** → **Hentikan** |
| Henti darurat | tombol **STOP** merah di header (tablet ikut menampilkan layar henti) → **Reset E-stop** di halaman Robot |

Tablet menampilkan layar "memetakan ruangan" dan kartu titik setiap kali titik ditandai, sehingga integrasi
web → gateway → robot → tablet bisa dicek sekilas.

### 9. Menuju robot fisik

Sebelum robot asli tersambung:

1. Deploy backend + gateway ke server yang terjangkau robot (VPS + `wss://`/TLS, atau Tailscale/LAN).
2. Backend: `ROBOT_MODE=real`, `GATEWAY_URL` → gateway. Gateway: batas teleop pelan dulu
   (mis. `TELEOP_MAX_LINEAR=0.15`, `TELEOP_MAX_ANGULAR=0.5`).
3. Di robot: arahkan alamat server robot ke `ws(s)://<server>/ws/v1/deliveries`, set `robot_id`/`ui_id`,
   dan alamat unggah peta ke backend.
4. Uji gerak pertama dengan roda terangkat dan orang siap di tombol stop fisik.

Kontrak frame robot: [`docs/api-contracts/robot-ws-tifa.md`](docs/api-contracts/robot-ws-tifa.md) ·
tablet: [`docs/api-contracts/hmi.md`](docs/api-contracts/hmi.md).

---

## Referensi

### Peta port (host)

| Service | Port | Env |
|---|---|---|
| SIMRS web | `3000` | `SIMRS_WEB_PORT` |
| Web NEVO (dashboard) | `3100` | `DASHBOARD_PORT` |
| medical-backend | `8082` → kontainer `8080` | `MEDICAL_BACKEND_PORT` |
| medical-ws | `8083` → kontainer `8081` | `MEDICAL_WS_PORT` |
| PostgreSQL SIMRS / medical | `5433` / `5434` | — |
| Redpanda (Kafka, dari host) | `9093` | — |

### Env penting

| Service | Variabel | Keterangan |
|---|---|---|
| backend | `ROBOT_MODE` | `sim` (robot simulasi) atau `real` (robot fisik via gateway) |
| backend | `GATEWAY_URL`, `INTERNAL_PUBLISH_URL`, `INTERNAL_PUBLISH_SECRET` | jalur backend → gateway; secret **sama** dengan gateway |
| backend | `SIMRS_BASE_URL`, `SIMRS_MONITORING_TOKEN`, `SIMRS_WEBHOOK_TOKEN` | integrasi SIMRS |
| gateway | `WS_AUTH_TOKEN` | kosong = semua koneksi ditolak (`4401`) |
| gateway | `KAFKA_ENABLED`, `KAFKA_BROKERS` | `false` = cukup bridge HTTP |
| gateway | `PAIRING_TTL_SEC` | masa berlaku kode pairing tablet (bawaan 86400 = 24 jam) |
| gateway | `TELEOP_MAX_LINEAR`, `TELEOP_MAX_ANGULAR` | batas kecepatan teleop |
| dashboard | `BACKEND_URL`, `WS_BACKEND_URL`, `WS_AUTH_TOKEN` | dibaca server BFF; bisa dioverride dari Pengaturan → Sistem |
| SIMRS | `QR_SIGNING_SECRET`, `MONITORING_CALLBACK_URL`, `MONITORING_CALLBACK_TOKEN` | token QR gelang & relay webhook |

`NEXT_PUBLIC_*` ditanam saat build: mengubahnya berarti rebuild, bukan sekadar restart.

### Jalankan manual (tanpa Docker untuk aplikasi)

```bash
cd simrs-dummy && docker compose up -d                       # hanya database
cd simrs-dummy/medical-simrs-web && npm install && npm run dev   # :3000, plus `npm run relay` di terminal lain
cd medical-backend && mvn spring-boot:run                    # :8080
cd medical-ws && npm install && npm start                    # :8081
cd medical-dashboard-monitoring/frontend && npm install && npm run dev -- -p 3100
```

### Masalah umum

| Gejala | Periksa |
|---|---|
| Web tidak menerima event | `WS_AUTH_TOKEN` dashboard = gateway; relay aktif di Pengaturan → Sistem |
| Teleop diblokir | robot harus tersambung & terautentikasi; login sebagai OPERATOR |
| Tablet tidak tersambung | kode pairing kedaluwarsa/gateway restart → buat kode baru |
| Backend `401` ke gateway | `INTERNAL_PUBLISH_SECRET` berbeda antara backend dan gateway |

### Dokumen

- [`docs/README.md`](docs/README.md) — indeks dokumen dan status kebenarannya
- [`docs/api-contracts/`](docs/api-contracts) — kontrak REST, WebSocket, event, HMI (sumber kebenaran)
- [`AGENTS.md`](AGENTS.md) — aturan kerja, keselamatan robot, dan batas klinis
