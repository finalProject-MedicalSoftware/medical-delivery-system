'use client';

import { useState, useEffect, useRef } from 'react';
import { useApp, type RobotTelemetry } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';
import OperatorDashboard from './OperatorDashboard';
import NurseDashboard from './NurseDashboard';
import { Bot, ChevronDown } from 'lucide-react';

function RobotPicker({ robots, selectedRobotId, selectRobot }: {
  robots: RobotTelemetry[];
  selectedRobotId: string;
  selectRobot: (robotId: string) => void;
}) {
  const { language } = useLanguage();
  const [open, setOpen] = useState(false);
  const rootRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const optionRefs = useRef<(HTMLButtonElement | null)[]>([]);
  const selectedIndex = robots.findIndex((robot) => robot.robotId === selectedRobotId);
  const selected = robots[selectedIndex];
  const hasOptions = robots.length > 0;
  const label = selected ? selected.model || selected.name || selected.robotId : (language === 'id' ? 'Pilih robot' : 'Select robot');

  useEffect(() => {
    if (!open) return;
    const closeOutside = (event: PointerEvent) => {
      if (!rootRef.current?.contains(event.target as Node)) setOpen(false);
    };
    const closeEscape = (event: KeyboardEvent) => {
      if (event.key === 'Escape') { setOpen(false); triggerRef.current?.focus(); }
    };
    document.addEventListener('pointerdown', closeOutside);
    document.addEventListener('keydown', closeEscape);
    return () => {
      document.removeEventListener('pointerdown', closeOutside);
      document.removeEventListener('keydown', closeEscape);
    };
  }, [open]);

  useEffect(() => {
    if (!hasOptions) setOpen(false);
    else if (open) optionRefs.current[Math.max(0, selectedIndex)]?.focus();
  }, [open, hasOptions, selectedIndex]);

  const choose = (robotId: string) => {
    selectRobot(robotId);
    setOpen(false);
    triggerRef.current?.focus();
  };

  return <div className="dashboard-robot-picker" ref={rootRef}
    onBlur={(event) => { if (event.relatedTarget && !event.currentTarget.contains(event.relatedTarget)) setOpen(false); }}>
    <button id="dashboard-robot-picker" ref={triggerRef} type="button" className="dashboard-robot-select"
      aria-label={`${language === 'id' ? 'Pilih robot' : 'Select robot'}: ${label}`}
      aria-haspopup="listbox" aria-expanded={open} aria-controls={open ? 'dashboard-robot-options' : undefined}
      disabled={!robots.length} onClick={() => setOpen((value) => !value)}
      onKeyDown={(event) => { if (event.key === 'ArrowDown' || event.key === 'ArrowUp') { event.preventDefault(); setOpen(true); } }}>
      <Bot size={24} aria-hidden="true" />
      <span className="dashboard-robot-select-label">{label}</span>
      <ChevronDown size={19} aria-hidden="true" className={open ? 'rotate-180' : ''} />
    </button>
    {open && <div id="dashboard-robot-options" role="listbox" aria-labelledby="dashboard-robot-picker" className="dashboard-robot-options">
      {robots.map((robot, index) => <button key={robot.robotId} ref={(element) => { optionRefs.current[index] = element; }}
        type="button" role="option" aria-selected={robot.robotId === selectedRobotId}
        className="dashboard-robot-option" onClick={() => choose(robot.robotId)}
        onKeyDown={(event) => {
          if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
            event.preventDefault();
            optionRefs.current[(index + (event.key === 'ArrowDown' ? 1 : robots.length - 1)) % robots.length]?.focus();
          } else if (event.key === 'Home' || event.key === 'End') {
            event.preventDefault();
            optionRefs.current[event.key === 'Home' ? 0 : robots.length - 1]?.focus();
          }
        }}>
        <Bot size={19} aria-hidden="true" />
        <span><strong>{robot.model || robot.name || robot.robotId}</strong><small>{robot.robotId}{robot.status ? ` · ${robot.status}` : ''}</small></span>
        {robot.robotId === selectedRobotId && <span className="dashboard-robot-selected" aria-hidden="true" />}
      </button>)}
    </div>}
  </div>;
}

export default function DashboardPage() {
  const { user, robots, selectedRobotId, selectRobot } = useApp();
  const picker = <RobotPicker robots={robots} selectedRobotId={selectedRobotId} selectRobot={selectRobot} />;
  if (user?.role?.toUpperCase() === 'OPERATOR') {
    return <OperatorDashboard picker={picker} />;
  }
  return <NurseDashboard picker={picker} />;
}
