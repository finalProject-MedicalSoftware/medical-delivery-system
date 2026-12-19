# Panggilan suara perawat untuk robot asli: yang perlu kita sepakati

Konteks: di `main` (PR "BISMILLAH SEMPRO") panggilan suara web ↔ tablet hanya untuk simulasi. Kita butuh perawat bisa berbicara dengan pasien lewat robot asli (TFRB5). Gate keselamatannya tidak ingin saya ubah sepihak.

## Yang menghalangi sekarang

| Di kode | Efek |
|---|---|
| `VoiceCallService.eligible()`: wajib `synthetic-enabled=true` dan `ROBOT_MODE=sim` | `ROBOT_MODE=real` → `VOICE_SAFETY_APPROVAL_PENDING` |
| `eligible()`: perangkat harus `SIMULATOR_VOICE_TEST` | Tablet fisik ditolak |
| `eligible()`: misi harus `simulated=true`, `SUCCEEDED`, ≤ 10 menit | Misi robot asli tidak dihitung |
| `HmiIntegrationService.authenticate(..., voice=true)` | Hanya sesi perangkat simulator |

## Pertanyaan

1. Apa maksud "pending controller provenance"? Bukti apa yang harus ada sebelum suara boleh untuk robot asli?
2. Apakah jalur robot asli sudah kamu rencanakan? Kalau ya, kapan?

## Usulan (kalau kamu setuju)

- Flag terpisah, misalnya `NEVO_VOICE_PHYSICAL_ENABLED`, bawaan **mati**.
- Saat flag hidup: terima perangkat `PHYSICAL` yang sudah disetujui OPERATOR pada robot berstatus `VERIFIED` (jalur daftar dan setujui perangkat fisik sudah ada; TFRB5 sudah `VERIFIED`).
- Syarat "tiba di pasien" memakai misi asli, dengan bukti kedatangan yang menurutmu sah.
- Uji hanya diawasi, dengan data sintetis. Suara tidak memicu gerakan robot.

Siapa mengerjakan apa: backend di kamu, sisi tablet (tanda tangan request, sesi, polling, WebRTC) di saya. Kontrak sisi tablet sudah saya baca dari kodemu.

## Temuan lain

1. `compose.yaml` tidak meneruskan `NEVO_SIMULATOR_IDENTITY_TEST_ENABLED` dan `NEVO_SIMULATOR_IDENTITY_ENVIRONMENT_ID`, jadi mode uji simulator belum bisa diaktifkan lewat Docker.
2. Belum ada route atau layar untuk attestation dan pendaftaran perangkat simulator (`app/api/hmi-admin` hanya `devices`, `approve`, `revoke`).
3. **Keamanan:** dengan overlay `voice-https`, backend mempercayai `X-Forwarded-Proto`, sementara port 8082 terbuka di `0.0.0.0`. Pemeriksaan "wajib HTTPS" bisa dilewati dari jaringan lokal.
4. 9 test backend gagal di `main` (sudah gagal sebelum PR-mu): `MissionPlanningServiceTest` dan `RobotCommandRestP1Test`.
