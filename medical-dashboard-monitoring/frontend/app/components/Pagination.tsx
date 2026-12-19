import type { ReactNode } from 'react';
import { useLanguage } from './LanguageProvider';

export const PAGE_SIZE = 10;

type Props = {
  page: number;
  total: number;
  onPageChange: (page: number) => void;
  label: string;
};

export function boundedPage(page: number, total: number): number {
  return Math.min(Math.max(1, page), Math.max(1, Math.ceil(total / PAGE_SIZE)));
}

export default function Pagination({ page, total, onPageChange, label }: Props) {
  const { language } = useLanguage();
  const isId = language === 'id';
  const previous = isId ? 'Sebelumnya' : 'Previous';
  const next = isId ? 'Berikutnya' : 'Next';
  if (total === 0) return null;
  const totalPages = Math.ceil(total / PAGE_SIZE);
  const current = boundedPage(page, total);
  const first = (current - 1) * PAGE_SIZE + 1;
  const last = Math.min(current * PAGE_SIZE, total);
  const start = Math.max(1, Math.min(current - 2, totalPages - 4));
  const nearby = new Set([1, totalPages]);
  for (let number = start; number <= Math.min(totalPages, start + 4); number += 1) nearby.add(number);
  const numbers = Array.from(nearby).sort((a, b) => a - b);
  const parts: ReactNode[] = [];
  numbers.forEach((number, index) => {
    if (index > 0 && number - numbers[index - 1] > 1) {
      parts.push(<span key={`gap-${number}`} className="nevo-pagination-gap" aria-hidden="true">…</span>);
    }
    parts.push(<button key={number} type="button" aria-label={`${label}, ${isId ? 'halaman' : 'page'} ${number}`}
      aria-current={number === current ? 'page' : undefined}
      onClick={() => onPageChange(number)}>{number}</button>);
  });

  return <nav className="nevo-pagination" aria-label={`${isId ? 'Halaman' : 'Pages'} · ${label}`}>
    <span className="nevo-pagination-count">{isId ? 'Menampilkan' : 'Showing'} {first}–{last} {isId ? 'dari' : 'of'} {total}</span>
    {totalPages > 1 && <div className="nevo-pagination-controls">
      <button type="button" disabled={current === 1} onClick={() => onPageChange(current - 1)} aria-label={`${previous} · ${label}`}>{previous}</button>
      {parts}
      <button type="button" disabled={current === totalPages} onClick={() => onPageChange(current + 1)} aria-label={`${next} · ${label}`}>{next}</button>
    </div>}
  </nav>;
}
