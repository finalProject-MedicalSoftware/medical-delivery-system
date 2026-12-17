# Medical Delivery System — AGENTS

## 1. Tujuan dan Ruang Lingkup

Repository `medical-delivery-system` merupakan proyek pengembangan sistem robot pengantar obat NEVO, mencakup aplikasi web monitoring dan kendali, backend, WebSocket gateway, integrasi SIMRS Dummy, HMI, serta komponen robot.

Dokumen ini menjadi pedoman untuk AI coding agent, termasuk Codex CLI, dalam melakukan analisis, reverse engineering, implementasi, perbaikan, dan dokumentasi.

Prioritas utama:

1. Correctness.
2. Security.
3. Robot and patient safety.
4. Data integrity.
5. Maintainability.
6. Token efficiency.

Efisiensi token penting, tetapi tidak boleh menjadi alasan untuk melewati pemeriksaan source yang diperlukan demi mencegah kerusakan sistem, kebocoran data, atau perilaku robot yang tidak aman.

---

## 2. Struktur Repository

Struktur berikut adalah gambaran organisasi proyek. Periksa direktori aktual sebelum mengasumsikan setiap folder tersedia atau memiliki Git repository sendiri.

```text
medical-delivery-system/             # Root repository, dokumentasi, kontrak, orkestrasi
├── medical-backend/                 # Java Spring Boot backend
├── medical-ws/                      # WebSocket gateway dan transport event
├── medical-dashboard-monitoring/    # Web monitoring Next.js + BFF
│   └── frontend/
├── medical-hmi/                     # HMI robot (repo Git sendiri, di-ignore root)
├── simrs-dummy/
│   └── medical-simrs-web/           # SIMRS Dummy Next.js
├── robot/                           # Source robot (lokal saja; di-ignore root, tidak dilacak di repo ini)
├── docs/
│   ├── analisis/                    # Laporan RE permanen
│   ├── implementasi/                # Laporan IMP permanen
│   └── api-contracts/               # Kontrak API dan integrasi
└── AGENTS.md
```

Perhatikan:

- Beberapa komponen dapat merupakan repository Git terpisah.
- Jangan mengasumsikan root Git mencakup semua submodule atau nested repository.
- Periksa struktur dan Git status aktual sebelum melakukan perubahan.
- Source robot dan perubahan Git pengguna harus dilindungi.
- Jangan mengubah repository TIFA kecuali ada instruksi eksplisit.

---

## 3. Status Komponen dan Baseline

Status berikut merupakan konteks pekerjaan, bukan bukti bahwa seluruh komponen telah terverifikasi secara runtime.

| Komponen | Baseline |
|---|---|
| `medical-backend/` | Spring Boot REST API, PostgreSQL, Flyway, autentikasi/session, manajemen misi, integrasi SIMRS, simulator/adapter robot |
| `medical-ws/` | WebSocket gateway, komunikasi event, robot session, dan transport command dengan safety restrictions |
| `medical-dashboard-monitoring/frontend/` | Next.js App Router, TypeScript, BFF, Dashboard, Misi, Kendali Robot, Peta, SIMRS, Settings, Activity Log |
| `simrs-dummy/medical-simrs-web/` | SIMRS Dummy, patient/bed/delivery API, outbox, webhook relay, dan mock handoff |
| `medical-hmi/` | Repo sendiri (`finalProject-MedicalSoftware/medical-hmi`). Kiosk tablet: wajah (Care/Klasik/LED/EKG/Geometri), aturan pakai, klip suara, gelang QR, video call. Sambungan: gateway (SI UI + token perangkat hasil pairing kode 6 digit), WS lokal, USB; Pengaturan di Mode Perawat (kontrak `hmi.md` §10.4, `robot-ws-tifa.md` §3a). Status runtime wajib diperiksa pada source terbaru |
| `robot/` | Tidak dilacak di root (di-ignore sejak cleanup folder); source robot dikelola di luar repo ini. Kesiapan hardware dan controller tidak boleh diasumsikan |
| `docs/analisis/` | Dokumen hasil analisis RE |
| `docs/implementasi/` | Dokumen hasil implementasi IMP |

### 3.1 Baseline RE/IMP Terakhir

Berdasarkan laporan yang telah tersedia:

| Tahap | Status |
|---|---|
| RE-00 sampai RE-06 | Analysis completed |
| IMP-02 sampai IMP-04 | Partial/offline verified, dengan batas runtime/hardware |
| RE-05 | Analysis completed |
| IMP-05 | PARTIAL |
| RE-06 | Analysis completed |
| IMP-06 | PARTIAL; source implemented, database/runtime verification pending |
| RE-07 | Analysis completed |
| IMP-07 | Implementation planned; periksa laporan terbaru sebelum menyatakan telah dimulai |
| RE-08 dan seterusnya | Planned |

Status ini adalah snapshot historis.

Sebelum mengerjakan tahap baru, gunakan laporan terbaru dan source aktual untuk memperbarui pemahaman status.

Jangan menganggap dokumen lama lebih otoritatif daripada source terbaru.

### 3.1a Integrasi branch `feat/hmi-pairing-settings` (digabung 2026-12-03)

Masuk bersama baseline RE/IMP di atas; status = `SOURCE_IMPLEMENTED`, verifikasi runtime gabungan masih `RUNTIME_UNVERIFIED`:

- Pairing tablet HMI kode 6 digit + token perangkat (`medical-ws` `DeviceRegistry`), `instance_id`/close 4001, `EMERGENCY_STOP`, jalur USB.
- Frame perintah TIFA (`robot-frames`) di gateway dan adapter `real` backend (`RealMissionService`) — tetap tunduk pada safety gate §9.
- Status `NOT_COLLECTED` end-to-end (robot → backend → SIMRS), aturan pakai terstruktur, gelang QR + jadwal keluarga di SIMRS.

### 3.2 Catatan Arsitektur Historis

Pada fase awal proyek:

- Backend memiliki adapter `sim` dan `real` melalui `ROBOT_MODE`.
- WebSocket gateway menangani bridge event HTTP/Kafka/WS.
- Dashboard menggunakan BFF/SSE.
- SIMRS Dummy menggunakan outbox dan webhook relay.
- Frontend mempunyai konfigurasi runtime, teleop tombol, dan WASD.
- Terdapat dokumentasi uji demo downlink pada November 2026.

Catatan tersebut merupakan riwayat implementasi.

Hasil RE/IMP yang lebih baru mengidentifikasi pembatasan command, provenance robot, controller ACK, physical Stop, dan hardware readiness yang belum seluruhnya terverifikasi.

**Jangan menganggap jalur demo atau keberhasilan pengiriman frame WebSocket sebagai izin atau bukti bahwa robot fisik aman bergerak.**

Safety gate aktual pada source terbaru wajib dipertahankan.

---

## 4. Aturan Umum AI Agent

1. Baca hanya dokumen kontrak, status, dan source yang relevan dengan tugas.
2. Gunakan source code aktual sebagai bukti utama.
3. Jangan melakukan analisis ulang jika informasi yang dibutuhkan sudah tersedia dan masih valid.
4. Jangan memperluas scope tanpa kebutuhan teknis yang jelas.
5. Jangan melakukan refactoring besar yang tidak berkaitan dengan task.
6. Jangan mengubah kontrak/API/topologi secara diam-diam.
7. Jelaskan perubahan kontrak dan dampaknya dalam laporan.
8. Pertahankan backward compatibility jika memungkinkan dan aman.
9. Jangan membuat fitur dummy untuk menutupi pekerjaan yang belum selesai.
10. Jangan menganggap mock/simulator sebagai real hardware.
11. Jangan menghilangkan blocker atau risiko substantif.
12. Jangan melakukan commit atau push kecuali diminta eksplisit.
13. Jangan menghapus source atau dokumentasi permanen tanpa instruksi dan alasan yang jelas.
14. Jangan melakukan tindakan terhadap sistem produksi atau data pasien nyata.
15. Bedakan pekerjaan yang telah diimplementasikan, dianalisis, dan belum diverifikasi.

---

# 5. TOKEN EFFICIENCY RULES — WAJIB

Bagian ini berlaku untuk seluruh tahap RE, IMP, continuation, analisis bug, dan pekerjaan Codex berikutnya.

**TUJUAN: Meminimalkan penggunaan token tanpa mengorbankan correctness, security, atau safety.**

## 5.1 No Automated Testing by Default

JANGAN menjalankan:

- JUnit.
- Jest.
- Vitest.
- Playwright.
- Cypress.
- E2E testing.
- Integration testing.
- Automated regression testing.
- Database integration testing.
- Test suite lain secara otomatis.

Pengecualian hanya jika pengguna secara eksplisit meminta testing.

Jangan otomatis membuat test suite besar.

Jika menemukan bug melalui source review, lakukan perbaikan secara langsung dan evaluasi logikanya secara statis.

Jangan menyatakan automated tests PASS apabila tidak dijalankan.

## 5.2 No Build, Typecheck, or Runtime Execution by Default

JANGAN menjalankan secara otomatis:

- `npm run build`
- `npm run dev`
- `npm run test`
- `npm run lint`
- `npx tsc --noEmit`
- `mvn test`
- `mvn package`
- `mvn verify`
- Docker build
- Database migration
- PostgreSQL runtime checks
- SIMRS runtime execution
- Robot runtime execution

Perintah tersebut hanya dijalankan jika pengguna memintanya secara eksplisit.

Pemeriksaan ringan melalui pembacaan source, pencarian simbol, analisis kontrak, dan Git diff diperbolehkan.

## 5.3 No Mermaid Diagrams

**JANGAN membuat diagram Mermaid dalam bentuk apa pun.**

Larangan mencakup:

- Mermaid flowchart.
- Mermaid sequenceDiagram.
- Mermaid stateDiagram.
- Mermaid classDiagram.
- Mermaid ER diagram.
- Mermaid architecture diagram.
- Mermaid source code blocks.

Jangan membuat diagram menggunakan alat lain sebagai pengganti secara otomatis.

Jika penjelasan alur diperlukan, gunakan:

- Teks singkat.
- Tabel.
- Urutan langkah ringkas.
- Penjelasan hubungan modul.

Diagram hanya dibuat jika pengguna secara eksplisit meminta diagram.

## 5.4 Targeted Source Inspection

Jangan membaca seluruh repository secara membabi buta.

Gunakan strategi:

1. Identifikasi task.
2. Tentukan modul yang relevan.
3. Cari file, fungsi, class, route, atau simbol.
4. Baca bagian source yang diperlukan.
5. Telusuri dependency/call chain yang berhubungan.
6. Perluas pencarian hanya jika ditemukan masalah lintas modul.
7. Hentikan penelusuran jika bukti sudah cukup.

Hindari mencetak isi file besar ke terminal.

Hindari menampilkan seluruh hasil pencarian tanpa filtering.

Hindari membaca file yang sama berulang kali.

## 5.5 Selective Documentation Reading

Jangan membaca seluruh dokumen RE-00 sampai RE terbaru pada setiap tugas.

Prioritaskan:

1. Dokumen utama tahap berjalan.
2. Laporan implementasi terakhir yang relevan.
3. Kontrak API yang digunakan.
4. Source aktual.

Buka laporan lama hanya jika terdapat dependency, gap reference, atau perubahan yang membutuhkan konteks historis.

Jangan mengulang isi laporan lama di laporan baru.

## 5.6 Avoid Repeated TIFA Reverse Engineering

TIFA adalah referensi internal pengembangan.

Jangan melakukan reverse engineering atau perbandingan TIFA pada setiap tahap secara otomatis.

Lakukan hanya jika:

- Ada gap yang membutuhkan referensi TIFA.
- Ada kontrak atau mekanisme yang belum jelas dari NEVO.
- Pengguna meminta perbandingan secara eksplisit.

Jika tidak diperlukan, tulis singkat:

`TIFA comparison: NOT REQUIRED FOR CURRENT SCOPE.`

Jangan membaca seluruh repository TIFA hanya untuk memenuhi formalitas laporan.

Jangan memasukkan TIFA dalam naskah skripsi.

## 5.7 Avoid Repeated Gap Analysis

Gunakan gap register sebelumnya.

Untuk setiap gap:

- Periksa apakah masih relevan.
- Periksa apakah sudah diimplementasikan.
- Periksa apakah masih pending.
- Periksa apakah merupakan gap baru atau kelanjutan gap lama.

Jangan membuat gap ID baru untuk pekerjaan yang sebenarnya sudah tercatat.

Gunakan cross-reference jika diperlukan.

Jangan mengulang implementasi yang sudah ada.

## 5.8 Limit Terminal Output

Output terminal harus singkat.

Jangan:

- Menampilkan seluruh source file.
- Menampilkan dump Git diff panjang.
- Menyalin seluruh laporan Markdown ke terminal.
- Mengulang seluruh analisis.
- Menampilkan log besar tanpa filtering.
- Menuliskan penjelasan panjang untuk setiap file apabila cukup satu tabel.

Prioritaskan:

- Status task.
- Gap utama.
- Perubahan penting.
- File yang berubah.
- Blocker.
- Lokasi laporan permanen.
- Next action.

## 5.9 Compact Permanent Reports

Laporan permanen tetap WAJIB.

Namun, tulis secara ringkas, jelas, dan berbasis evidence.

Fokus:

- Objective/scope.
- Relevant source evidence.
- Gap IDs.
- Before/after.
- Implementation status.
- Security/safety impact.
- Static review findings.
- Outstanding dependencies.
- File change inventory.
- Roadmap.

Hindari paragraf panjang yang mengulang informasi sebelumnya.

Hindari diagram.

Hindari bagian yang tidak memiliki informasi baru.

## 5.10 Compact Roadmap

Roadmap REA/IMP tetap wajib dicantumkan pada akhir laporan.

Gunakan tabel ringkas:

| Stage | Status | Pending |
|---|---|---|
| RE-XX | ANALYSIS COMPLETED | - |
| IMP-XX | PARTIAL | Gap/verification |
| RE-Next | NOT STARTED | - |

Jangan menguraikan seluruh sub-tahap historis secara panjang kecuali diminta.

Tetap cantumkan tahap/sub-tahap yang relevan dengan pekerjaan saat ini.

## 5.11 No Unnecessary Retry Loops

Jika sebuah perintah atau pemeriksaan gagal:

1. Baca pesan error yang relevan.
2. Identifikasi kemungkinan penyebab melalui source.
3. Perbaiki jika termasuk scope.
4. Jangan menjalankan loop percobaan berulang tanpa hipotesis baru.

Karena automated testing dinonaktifkan, jangan menjalankan test/debug cycles secara otomatis.

## 5.12 Prefer Small, Focused Changes

Dalam tahap IMP:

- Edit file yang benar-benar perlu.
- Hindari restrukturisasi besar tanpa kebutuhan.
- Pertahankan API compatibility.
- Jangan membuat abstraction berlebihan.
- Hindari dependency baru jika tidak diperlukan.
- Jangan membuat banyak file dokumentasi untuk satu task.

Utamakan satu laporan permanen per tahap.

## 5.13 Short Final Response

Setelah task selesai, output terminal cukup memuat:

1. Status.
2. Ringkasan perubahan.
3. Gap tersisa.
4. Jumlah dan daftar file berubah.
5. Lokasi laporan permanen.
6. Roadmap ringkas.
7. Next action.

Jangan mengulang isi lengkap laporan.

---

# 6. STATIC SOURCE REVIEW — PENGGANTI AUTOMATED TESTING

Untuk tahap RE dan IMP, gunakan pemeriksaan langsung dari source code sebagai metode verifikasi default.

## 6.1 Source-Level Verification

Periksa:

- Function behavior.
- Caller/callee relationship.
- Data flow.
- API request/response.
- Type contract.
- Database queries.
- SQL migrations.
- Authentication.
- Authorization.
- Error handling.
- Input validation.
- State transitions.
- Transaction boundaries.
- Idempotency.
- Concurrency risks.
- Retry/recovery.
- Data ownership.
- Frontend/backend consistency.
- Robot safety restrictions.

## 6.2 Post-Implementation Review

Setelah mengubah source:

1. Periksa file yang benar-benar diedit.
2. Periksa Git diff yang relevan.
3. Telusuri perubahan call chain.
4. Periksa kontrak API.
5. Periksa potensi null/undefined/error state.
6. Periksa pengaruh terhadap modul terkait.
7. Periksa authorization dan data mutation.
8. Periksa apakah safety gate tetap aktif.
9. Perbaiki bug yang dapat dibuktikan melalui source.
10. Dokumentasikan batas verifikasi.

Jangan menjalankan automated tests atau build.

## 6.3 Static Verification Status

Gunakan status:

- `SOURCE_IMPLEMENTED`
- `STATICALLY_REVIEWED`
- `SOURCE_GAP_FOUND`
- `PARTIAL`
- `SOFTWARE_PENDING`
- `DATABASE_VERIFICATION_PENDING`
- `RUNTIME_UNVERIFIED`
- `HARDWARE_BLOCKED`
- `NEEDS_OWNER_DECISION`
- `NOT_STARTED`

Jangan gunakan `TESTED`, `PASS`, atau `PRODUCTION_READY` tanpa pengujian yang benar-benar dilakukan.

**Static review tidak membuktikan bahwa sistem berhasil dijalankan.**

---

# 7. PERMANENT DOCUMENTATION RULES

## 7.1 RE Stage

Untuk setiap tahap RE:

- Analisis source secara terarah.
- Identifikasi gap.
- Bandingkan existing behavior dengan requirement.
- Dokumentasikan risiko.
- Susun handoff IMP.
- Jangan implementasi source.
- Jangan menjalankan automated testing.
- Jangan membuat diagram Mermaid.

Simpan satu laporan utama:

`docs/analisis/RE-XX_<TOPIC>_ANALYSIS.md`

## 7.2 IMP Stage

Untuk setiap tahap IMP:

- Implementasikan gap yang disetujui.
- Pertahankan fitur existing.
- Periksa source dan diff secara statis.
- Dokumentasikan perubahan.
- Catat pekerjaan yang belum diverifikasi.
- Jangan menjalankan automated testing/build.
- Jangan membuat diagram Mermaid.

Simpan satu laporan utama:

`docs/implementasi/IMP-XX_<TOPIC>_IMPLEMENTATION_REPORT.md`

## 7.3 Full File Change Inventory

Setiap tahap wajib mencantumkan seluruh file yang benar-benar:

- ADDED.
- MODIFIED.
- DELETED.

Format:

| File | Type | Before → After | Reason |
|---|---|---|---|

Gunakan path relatif repository.

Penjelasan harus singkat tetapi spesifik.

Pisahkan perubahan agent saat ini dari perubahan pengguna atau tahap sebelumnya.

File yang hanya dibaca tidak perlu didaftarkan satu per satu. Cukup sebutkan source utama yang diaudit pada bagian evidence.

## 7.4 Evidence Requirements

Setiap gap penting harus mempunyai:

- Gap ID.
- Source path.
- Function/route jika diketahui.
- Current behavior.
- Expected behavior.
- Impact.
- Status.

Nomor baris tidak wajib jika akan menambah pekerjaan tanpa nilai signifikan, tetapi file dan simbol harus dapat ditelusuri.

Jangan mengarang evidence, test results, atau data database.

---

# 8. NEVO ROLE & PERMISSION BASELINE

Target final NEVO menggunakan dua role:

- `OPERATOR`
- `PERAWAT`

`PERAWAT` adalah nama baru role `FARMASI` (migrasi `V22__perawat_role.sql`, forward-only; sesi lama dicabut).

Role `ADMIN` lama akan digabung ke OPERATOR pada tahap implementasi role.

Periksa source terbaru untuk menentukan apakah migrasi tersebut sudah dilakukan.

## 8.1 OPERATOR

Boleh:

- Dashboard.
- Monitoring seluruh misi.
- Monitoring robot.
- Technical robot control sesuai safety gate.
- Robot registry/maintenance.
- Map dan waypoint management.
- Log Aktivitas.
- Seluruh Settings.
- User/role management.
- SIMRS configuration.
- SIMRS sync/retry.
- Reconciliation monitoring.

Tidak boleh:

- Create mission.
- Assign mission.
- Dispatch mission.
- Reassign mission.
- Schedule mission.
- Reschedule mission.
- Cancel mission.

## 8.2 PERAWAT

Boleh:

- Dashboard.
- Monitoring misi.
- Create/assign/cancel mission.
- Reassign mission jika valid secara lifecycle.
- Memilih pasien dari card SIMRS.
- Mengirim misi sekarang atau terjadwal.
- Log Aktivitas.
- Seluruh Settings.
- User/role management.
- SIMRS configuration.
- SIMRS sync/retry.

Tidak boleh:

- Technical teleoperation.
- Robot registry/maintenance.
- Technical map management.
- Waypoint mutation.
- Robot safety bypass.

## 8.3 Shared Settings

Kedua role dapat melihat dan mengubah semua fitur Settings, termasuk user management dan system configuration.

Pengamanan tambahan:

- Self-role change dilarang.
- Sensitive changes memerlukan reauthentication.
- Self-delete/self-disable dilarang.
- Last-active-account protection.
- Session revocation setelah perubahan sensitif.
- Durable audit.
- Tidak ada arbitrary clinical status override.

## 8.4 Mission Assignment

Perawat memilih pasien melalui card yang datanya berasal dari SIMRS.

Setelah memilih pasien:

1. Sistem membuat draft manifest.
2. Satu pasien mendapatkan satu tray khusus.
3. Satu tray dapat berisi beberapa obat/requestCodes.
4. Perawat meninjau manifest.
5. Perawat memilih:

   - Kirim Misi Sekarang.
   - Kirim Misi Terjadwal.

Untuk misi terjadwal:

- Jadwal disimpan secara durable.
- Waktu dan timezone divalidasi.
- Aktivasi tidak boleh mendahului jadwal.
- Pasien/bed/request harus divalidasi ulang saat jatuh tempo.
- Kegagalan validasi menyebabkan hold.
- Tidak ada otomatisasi movement yang melewati safety gate.
- OPERATOR hanya memantau jadwal.

Status implementasi fitur ini harus diverifikasi pada source, bukan diasumsikan selesai.

---

# 9. ROBOT SAFETY & CLINICAL BOUNDARIES

## 9.1 Robot Command

User role bukan bukti kesiapan hardware.

Robot movement harus tetap tunduk pada:

- Device identity.
- Gateway safety.
- Controller authorization.
- Command freshness.
- Deadman/Stop behavior.
- Command acknowledgment.
- Navigation result provenance.
- Physical verification.

Jangan mengaktifkan gate yang belum memenuhi syarat.

Jangan menganggap WebSocket ACK sebagai physical execution proof.

## 9.2 Clinical Delivery

Pisahkan:

- Mission created.
- Mission queued.
- Navigation started.
- Navigation arrived.
- SIMRS status synchronized.
- QR mock verification.
- Mock handoff confirmed.
- Physical medication receipt.

Jangan mengubah `SUCCEEDED` navigation menjadi bukti obat diterima.

Jangan mengklaim handoff fisik tanpa evidence yang sah.

## 9.3 SIMRS

SIMRS adalah sumber data klinis pasien, bed, dan delivery request pada prototipe ini.

NEVO mengelola mission, manifest, navigation observations, dan synchronization intents.

Pertahankan:

- Patient placement validation.
- RequestCode correlation.
- Multi-request one-tray invariant.
- Webhook idempotency.
- Safe retry.
- Outbox status.
- Reconciliation state.
- Fail-closed clinical checks.

---

# 10. CONTRACT & INTEGRATION RULES

Aturan berikut berasal dari baseline lama dan tetap berlaku sepanjang tidak bertentangan dengan kontrak/source terbaru yang telah disetujui.

1. Gunakan data sintetis pada pengembangan dan contoh dokumentasi.
2. Status simulasi wajib dibedakan secara eksplisit dari status riil.
3. `compartmentNo` harus bertipe integer. Ikuti kontrak terbaru untuk lokasi field; jangan memasukkannya ke endpoint yang tidak membutuhkan data kompartemen.
4. QR menggunakan kontrak token bertanda tangan dan expiry sesuai source terbaru. Contoh kontrak historis: `{base}/scan/{mrn}?t=<token>`, dengan HMAC-SHA256. Jangan menganggap contoh lama sebagai jaminan kompatibilitas terbaru.
5. Validasi QR dilakukan sebelum akses data pasien yang dilindungi.
6. Serah-terima obat memerlukan tindakan manusia; tidak ada automatic arrival-to-handover.
7. Tidak boleh hardcode URL, port, token, atau credential.
8. Gunakan environment/configuration system sesuai kontrak terbaru.
9. Secret tidak boleh dicommit.
10. Token autentikasi API antarlayanan dikirim melalui header, bukan URL/query parameter. Parameter `t` pada QR historis adalah kontrak khusus QR, bukan izin menaruh token API umum di URL.
11. Jangan mencetak token utuh dalam log; secara default hindari mencetak token sama sekali. Jika kontrak logging lama memerlukan prefix empat karakter, pastikan tidak menambah risiko kebocoran.
12. Perubahan kontrak harus dijelaskan dan dicatat.
13. SIMRS Dummy menggunakan mekanisme outbox/webhook sesuai source terbaru.
14. Kafka berada dalam `medical-ws` menurut baseline arsitektur; jangan menambah direct Kafka producer/consumer backend tanpa keputusan owner dan pemeriksaan source aktual.
15. Tidak boleh mengubah konfigurasi perangkat keras atau mengirim movement command tanpa otorisasi eksplisit.
16. Jangan mengklaim integrasi klinis atau hardware sebagai berhasil hanya berdasarkan simulator.

---

# 11. GIT SAFETY & FILE PROTECTION

Sebelum melakukan perubahan:

1. Periksa working directory.
2. Periksa repository root.
3. Periksa Git status.
4. Identifikasi existing modified files.
5. Identifikasi staged deletions.
6. Identifikasi untracked files.
7. Bedakan perubahan milik pengguna dari perubahan task saat ini.

Dilarang tanpa izin eksplisit:

- `git reset --hard`
- `git clean -fd`
- Mass restore.
- Recursive deletion.
- Destructive checkout.
- Commit.
- Push.
- Mengubah source robot dengan provenance tidak pasti.
- Mengubah repository TIFA.
- Menghapus dokumentasi permanen.
- Mengubah database pengguna.
- Menjalankan migration pada database produksi.

Jangan melakukan `git add .` sebagai bagian pekerjaan otomatis.

Gunakan diff terarah untuk review.

---

# 12. MASTER PROMPT CLEANUP

Master prompt di root repository merupakan instruksi kerja sementara, tetapi beberapa masih diperlukan untuk continuation.

Aturan:

1. Jangan otomatis menghapus semua prompt lama.
2. Periksa nama dan isi file.
3. Periksa status tahap terkait.
4. Jangan menghapus prompt yang masih diperlukan.
5. Jangan menghapus file milik pengguna yang tidak jelas provenance-nya.
6. Jangan menghapus laporan permanen di `docs/`.
7. Jika cleanup diminta, lakukan secara selektif berdasarkan exact path.
8. Jika ragu, pertahankan file dan laporkan sebagai kandidat cleanup.

Tidak boleh menggunakan wildcard deletion.

---

# 13. WORKFLOW RE — TOKEN OPTIMIZED

Urutan kerja default:

1. Baca task dan scope.
2. Identifikasi dokumen RE/IMP relevan.
3. Periksa Git baseline.
4. Cari source yang berkaitan.
5. Telusuri fungsi/call chain.
6. Identifikasi gap.
7. Cross-reference gap lama.
8. Susun rekomendasi.
9. Buat laporan analisis permanen.
10. Periksa konsistensi laporan secara statis.
11. Buat full file change inventory.
12. Tampilkan roadmap ringkas.
13. Sampaikan next action.

Jangan:

- Mengimplementasikan code.
- Automated testing.
- Build.
- Runtime execution.
- Mermaid diagram.
- Membaca seluruh repository tanpa kebutuhan.
- Mengulang analisis TIFA tanpa alasan.

---

# 14. WORKFLOW IMP — TOKEN OPTIMIZED

Urutan kerja default:

1. Baca task dan baseline relevan.
2. Periksa Git baseline.
3. Identifikasi source target.
4. Pastikan gap belum diimplementasikan.
5. Rancang perubahan minimal.
6. Implementasikan source sesuai scope.
7. Telusuri call chain terkait.
8. Review targeted Git diff.
9. Perbaiki bug yang ditemukan secara statis.
10. Periksa authorization, data integrity, error handling, dan safety.
11. Buat laporan implementasi permanen.
12. Buat full file change inventory.
13. Catat verification pending.
14. Lakukan safe prompt cleanup hanya jika diminta/diizinkan.
15. Tampilkan roadmap ringkas.
16. Sampaikan next action.

Jangan:

- Automated testing.
- Build/typecheck.
- Runtime execution.
- Database migration execution.
- Mermaid diagram.
- Refactoring besar di luar scope.
- Commit/push.

---

# 15. OVERRIDE RULES FOR FUTURE RE/IMP PROMPTS

Aturan `AGENTS.md` ini berlaku sebagai default untuk tahap RE dan IMP berikutnya.

Jika master prompt lama meminta:

- Automated testing.
- Build.
- Typecheck.
- Full repository scan.
- Membaca seluruh laporan historis.
- Perbandingan TIFA tanpa kebutuhan.
- Diagram Mermaid.
- Output terminal panjang.
- Roadmap sangat panjang.

Maka gunakan aturan token efficiency dalam dokumen ini sebagai pengganti, **kecuali pengguna secara eksplisit meminta kegiatan tersebut pada tugas terbaru**.

Jika terdapat konflik dengan aturan keselamatan, perlindungan data, atau instruksi dengan prioritas lebih tinggi, ikuti aturan yang lebih tinggi dan laporkan konflik yang relevan.

Jangan menggunakan optimasi token untuk menyembunyikan error atau mengurangi pemeriksaan terhadap perubahan berisiko tinggi.

---

# 16. FINAL RESPONSE FORMAT

Setelah setiap task RE/IMP, gunakan output terminal ringkas:

### Status
`ANALYSIS COMPLETED / SOURCE_IMPLEMENTED / PARTIAL / BLOCKED`

### Summary
Ringkasan singkat pekerjaan.

### Main Findings
Hanya gap atau perubahan penting.

### File Changes
Daftar singkat seluruh file ADDED/MODIFIED/DELETED.

### Verification
`STATICALLY_REVIEWED`, dan batasan yang masih pending.

### Permanent Report
Path laporan di `docs/analisis/` atau `docs/implementasi/`.

### Roadmap
Tabel singkat status REA/IMP.

### Next Action
Satu tindakan berikutnya yang direkomendasikan.

Jangan menyalin isi laporan permanen ke terminal.

---

# 17. FINAL NON-NEGOTIABLES

1. No automated testing by default.
2. No build/typecheck by default.
3. No Mermaid diagrams.
4. No unnecessary full repository reads.
5. No repeated reading of all historical reports.
6. No unnecessary TIFA comparison.
7. No duplicated gap implementation.
8. No excessive terminal output.
9. No excessively verbose permanent reports.
10. Full file change inventory remains mandatory.
11. Permanent RE/IMP documentation remains mandatory.
12. Static code review replaces automated verification by default.
13. Runtime/database/hardware verification limitations must be explicit.
14. No false claims of test success.
15. No unauthorized mission operations.
16. No robot movement safety bypass.
17. No fabricated clinical handoff evidence.
18. No destructive Git operations.
19. No commit/push without instruction.
20. No modification of unrelated user work.

**Final principle:**

> Kerjakan hanya yang diperlukan, baca hanya yang relevan, ubah hanya yang berkaitan, dokumentasikan secara ringkas, dan jangan mengorbankan keamanan atau keselamatan demi penghematan token.