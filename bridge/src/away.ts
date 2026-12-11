import type { Presence } from './adapters/types.js';
import { log } from './log.js';
import type { BridgeSettings } from './protocol.js';
import { defaultPresenceProbe, type PresenceProbe, type PresenceSample } from './presence-probe.js';

export interface PresenceMonitorOptions {
  /** Current bridge settings (awayMode, awayIdleSeconds). */
  settings: () => BridgeSettings;
  /** Idle/lock probe; defaults to the OS probe (ioreg on macOS, loginctl/xprintidle on Linux). */
  probe?: PresenceProbe;
  /** Poll interval while `awayMode` is `auto` (default 10 s). */
  pollMs?: number;
}

export interface PresenceSnapshot {
  away: boolean;
  mode: BridgeSettings['awayMode'];
  idleSeconds: number | null;
  locked: boolean | null;
}

/** Away when locked, or idle for at least `awayIdleSeconds`; unknown readings count as present. */
export function evaluateAway(sample: PresenceSample | null, settings: BridgeSettings): boolean {
  if (settings.awayMode === 'on') return true;
  if (settings.awayMode === 'off') return false;
  if (!sample) return false;
  if (sample.locked === true) return true;
  return sample.idleSeconds !== null && sample.idleSeconds >= settings.awayIdleSeconds;
}

/**
 * Presence for the adapters (docs/ARCHITECTURE.md "Away mode"): `on` → away, `off` → present,
 * `auto` → polls the idle/lock probe every ~10 s. Listeners hear only real changes.
 */
export class PresenceMonitor implements Presence {
  private away = false;
  private sample: PresenceSample | null = null;
  private timer?: NodeJS.Timeout;
  private polling?: Promise<void>;
  private running = false;
  private readonly listeners = new Set<(away: boolean) => void>();
  private readonly probe: PresenceProbe;
  private readonly pollMs: number;

  constructor(private readonly opts: PresenceMonitorOptions) {
    this.probe = opts.probe ?? defaultPresenceProbe();
    this.pollMs = opts.pollMs ?? 10_000;
  }

  isAway(): boolean {
    return this.away;
  }

  onChange(listener: (away: boolean) => void): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  snapshot(): PresenceSnapshot {
    return {
      away: this.away,
      mode: this.opts.settings().awayMode,
      idleSeconds: this.sample?.idleSeconds ?? null,
      locked: this.sample?.locked ?? null,
    };
  }

  /** Start following the settings (and polling while `auto`). Resolves after the first evaluation. */
  async start(): Promise<void> {
    this.running = true;
    await this.reconfigure();
  }

  stop(): void {
    this.running = false;
    this.stopTimer();
  }

  /** Re-read the settings (call after they change). For `auto`, probes again right away. */
  async reconfigure(): Promise<void> {
    const s = this.opts.settings();
    if (s.awayMode !== 'auto') {
      this.stopTimer();
      this.set(s.awayMode === 'on');
      return;
    }
    // Apply the last reading at once (e.g. new idle threshold), then refresh it.
    this.set(evaluateAway(this.sample, s));
    if (this.running && !this.timer) {
      this.timer = setInterval(() => void this.poll(), this.pollMs);
      this.timer.unref();
    }
    await this.poll();
  }

  /** Take one reading and re-evaluate. Concurrent calls share the in-flight probe. */
  poll(): Promise<void> {
    if (this.polling) return this.polling;
    this.polling = (async () => {
      let sample: PresenceSample | null;
      try {
        sample = await this.probe();
      } catch (e) {
        log.debug('presence probe failed', e);
        sample = null;
      }
      this.sample = sample;
      const s = this.opts.settings();
      if (s.awayMode === 'auto') this.set(evaluateAway(sample, s));
    })().finally(() => {
      this.polling = undefined;
    });
    return this.polling;
  }

  private stopTimer(): void {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = undefined;
    }
  }

  private set(away: boolean): void {
    if (away === this.away) return;
    this.away = away;
    log.info(`presence: ${away ? 'away' : 'at the computer'}`);
    for (const l of [...this.listeners]) {
      try {
        l(away);
      } catch (e) {
        log.warn('presence listener failed', e);
      }
    }
  }
}
