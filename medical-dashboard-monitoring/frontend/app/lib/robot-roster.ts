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

/** Tegangan dari frame BATTERY: `bus_voltage` (ina226_bridge robot) atau `voltage` (bentuk lama). */
export function batteryFrameVoltage(d: any): number | null {
  return reportedBatteryVoltage(d?.bus_voltage) ?? reportedBatteryVoltage(d?.voltage);
}

/** Keadaan yang butuh tindakan manusia, dikumpulkan relay dari frame robot, tablet, dan gateway. */
export interface RobotAlerts {
  estopLatched?: boolean;
  estopReleasedAt?: number;
  stuck?: { reason: string; at: number };
  attention?: { sequence: number; reason: 'PICKUP_TIMEOUT' | 'IDENTITY_BLOCKED' | 'NURSE_REQUEST'; at: number };
}

/** Frame buatan gateway: tanpa sessionEpoch, jadi tidak ikut guard urutan telemetri dan bukan bukti robot hidup. */
export const GATEWAY_FRAMES = new Set(['HMI_ATTENTION', 'HMI_REPORT']);

export function applyAlerts(e: RobotAlerts, code: string, d: any, now: number): void {
  if (code === 'ROBOT_PRESENCE' && typeof d.estop_latched === 'boolean') e.estopLatched = d.estop_latched;
  if (code === 'EMERGENCY_STOP') { e.estopLatched = d.latched !== false; e.estopReleasedAt = undefined; }
  if (code === 'ESTOP_RESET') { if (e.estopLatched) e.estopReleasedAt = now; e.estopLatched = false; }
  if (code === 'HMI_ATTENTION') {
    e.attention = d.active === true && (d.reason === 'PICKUP_TIMEOUT' || d.reason === 'IDENTITY_BLOCKED' || d.reason === 'NURSE_REQUEST')
      ? { sequence: Number(d.sequence), reason: d.reason, at: Date.parse(d.timestamp) || now } : undefined;
  }
  if (code === 'ROBOT_STUCK') e.stuck = { reason: typeof d.reason === 'string' ? d.reason.slice(0, 200) : '', at: now };
  if (code === 'GOAL_COMPLETE') { e.stuck = undefined; e.estopReleasedAt = undefined; }
  if (code === 'ACK' && ['ENQUEUED', 'ACCEPTED', 'RESUMED', 'RETURNING_HOME'].includes(d.status) &&
      ['OP', 'MOVE', 'INTERRUPT_CANCEL', 'INTERRUPT_CONFIRM'].includes(d.command_id)) { e.stuck = undefined; e.estopReleasedAt = undefined; }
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

/** Nama robot dari registry untuk layar petugas; robot_id tetap dipakai pada data, CSV, dan halaman teknis. */
export function robotLabel(robots: ReadonlyArray<{ robotId: string; name?: string }>, robotId: string | null | undefined): string {
  if (!robotId) return '-';
  return robots.find((robot) => robot.robotId === robotId)?.name?.trim() || robotId;
}

type TimedRosterState = {
  lastSeen: number;
  online?: boolean;
  batteryAt?: string;
  position?: { gatewayReceivedAt?: string } | null;
};

export function rosterFreshness(robot: TimedRosterState, now: number, ttl: number) {
  const session = now - robot.lastSeen < ttl && robot.online !== false;
  const timestampFresh = (value?: string) => {
    const age = value ? now - Date.parse(value) : Infinity;
    return age >= -5000 && age < ttl;
  };
  return {
    session,
    battery: session && timestampFresh(robot.batteryAt),
    position: session && timestampFresh(robot.position?.gatewayReceivedAt),
  };
}
