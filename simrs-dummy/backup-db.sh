#!/usr/bin/env bash
# Cadangan harian dua database Postgres (SIMRS dummy + monitoring NEVO). Dipanggil cron di server.
# Hasil: $BACKUP_DIR/<layanan>-<waktu>.sql.gz, retensi KEEP_DAYS hari. Tidak menyimpan password apa pun.
# Pulihkan: gunzip -c berkas.sql.gz | docker exec -i <kontainer> psql -U <user> -d <db>
set -euo pipefail

PROJECT="${COMPOSE_PROJECT_NAME:-medical-delivery-system}"
DEST="${BACKUP_DIR:-$HOME/nevo-backups}"
KEEP_DAYS="${KEEP_DAYS:-14}"

umask 077
mkdir -p "$DEST"
ts="$(date +%Y%m%d-%H%M%S)"

for svc in simrs-postgres medical-postgres; do
  cid="$(docker ps -q --filter "label=com.docker.compose.project=$PROJECT" --filter "label=com.docker.compose.service=$svc")"
  if [ -z "$cid" ]; then
    echo "lewati $svc: kontainer tidak berjalan" >&2
    continue
  fi
  out="$DEST/$svc-$ts.sql.gz"
  docker exec "$cid" sh -c 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" --no-owner' | gzip > "$out"
  # Berkas kosong/rusak jangan dibiarkan menggantikan cadangan lama.
  if [ "$(gzip -dc "$out" | head -c 100 | wc -c)" -lt 50 ]; then
    echo "GAGAL: $out terlalu kecil, dihapus" >&2
    rm -f "$out"
    exit 1
  fi
  echo "ok $out"
done

find "$DEST" -name '*.sql.gz' -mtime +"$KEEP_DAYS" -delete
