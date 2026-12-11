/* Minimal leveled logger. Writes to stderr so stdout stays clean for `baton hook` replies. */

type Level = 'debug' | 'info' | 'warn' | 'error';
const ORDER: Record<Level, number> = { debug: 10, info: 20, warn: 30, error: 40 };

let threshold: Level = (process.env.BATON_LOG as Level) in ORDER ? (process.env.BATON_LOG as Level) : 'info';

function fmt(v: unknown): string {
  if (v instanceof Error) return v.stack ?? v.message;
  if (typeof v === 'string') return v;
  try {
    return JSON.stringify(v);
  } catch {
    return String(v);
  }
}

// eslint-disable-next-line no-control-regex
const CONTROL_RE = /[\u0000-\u0008\u000b-\u001f\u007f-\u009f]/g;

/**
 * Log lines carry agent-chosen text (commands, paths, error messages). Escape C0/C1 control
 * characters (keeping newlines and tabs) so nothing written to the log can drive the terminal of
 * whoever tails it: no OSC 52 clipboard writes, no erased lines.
 */
export function escapeControls(s: string): string {
  return s.replace(CONTROL_RE, (c) => `\\u${c.charCodeAt(0).toString(16).padStart(4, '0')}`);
}

function emit(level: Level, args: unknown[]): void {
  if (ORDER[level] < ORDER[threshold]) return;
  const ts = new Date().toISOString().slice(11, 23);
  process.stderr.write(`${ts} ${level.toUpperCase().padEnd(5)} ${escapeControls(args.map(fmt).join(' '))}\n`);
}

export const log = {
  setLevel(level: Level): void {
    threshold = level;
  },
  debug: (...a: unknown[]) => emit('debug', a),
  info: (...a: unknown[]) => emit('info', a),
  warn: (...a: unknown[]) => emit('warn', a),
  error: (...a: unknown[]) => emit('error', a),
};
