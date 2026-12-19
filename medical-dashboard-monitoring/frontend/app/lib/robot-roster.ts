/** Monitoring count only; it does not grant command or physical readiness. */
export function countOnlineRobots(connected: boolean, robots: ReadonlyArray<{ status: string }>): number {
  if (!connected) return 0;
  return robots.filter((robot) => ['ONLINE', 'READY', 'READY_UNVERIFIED', 'CONNECTED', 'INITIALIZING', 'IDLE', 'CHARGING'].includes(robot.status)).length;
}

export function reportedRobotMode(value: unknown): string | undefined {
  if (typeof value !== 'string') return undefined;
  const mode = value.trim().toUpperCase();
  return mode && mode !== 'OFFLINE' && mode !== 'UNKNOWN' ? mode : undefined;
}

export function reportedBatteryVoltage(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : null;
}

export function formatBatteryVoltage(voltage: number | null | undefined, locale: string): string {
  return voltage == null ? '—' : `${voltage.toLocaleString(locale, { maximumFractionDigits: 3 })} V`;
}

/**
 * Status boot dari nevo_diagnostic_node (lewat /nevo/ws_out):
 *   INIT {status:"INITIALIZING", init_message} → persiapan (grace period + cek topik),
 *   INIT {status:"READY"} → semua topik sehat, ERROR {error_code:"SYSTEM_BOOT_FAIL"} → boot gagal.
 */
export function applyBootStatus(e: { status: string; diag?: string; initMessage?: string }, code: string, d: any): void {
  if (code === 'INIT') {
    if (d.status === 'READY') { e.diag = 'READY'; e.initMessage = undefined; e.status = 'READY_UNVERIFIED'; }
    else { e.diag = 'INITIALIZING'; e.status = 'INITIALIZING'; e.initMessage = typeof d.init_message === 'string' ? d.init_message.slice(0, 200) : undefined; }
  }
  if (code === 'ERROR' && d.error_code === 'SYSTEM_BOOT_FAIL') {
    e.diag = 'FAILED'; e.status = 'BOOT_FAILED';
    e.initMessage = typeof d.error_message === 'string' ? d.error_message.slice(0, 200) : undefined;
  }
}
