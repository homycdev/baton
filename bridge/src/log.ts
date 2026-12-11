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

function emit(level: Level, args: unknown[]): void {
  if (ORDER[level] < ORDER[threshold]) return;
  const ts = new Date().toISOString().slice(11, 23);
  process.stderr.write(`${ts} ${level.toUpperCase().padEnd(5)} ${args.map(fmt).join(' ')}\n`);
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
