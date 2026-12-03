/** Monitoring count only; it does not grant command or physical readiness. */
export function countOnlineRobots(connected: boolean, robots: ReadonlyArray<{ status: string }>): number {
  if (!connected) return 0;
  return robots.filter((robot) => ['ONLINE', 'READY', 'READY_UNVERIFIED', 'IDLE', 'CHARGING'].includes(robot.status)).length;
}
