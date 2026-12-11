/**
 * Filesystem accelerators for discovery (docs/research/codex-protocol.md §9.2): the writer-lock
 * directory (a thread gained/lost its owner) and the rollout directories of today and yesterday
 * (a thread wrote something). Both only trigger re-checks; the periodic thread/list poll remains
 * the source of truth, so a missed event costs at most one poll interval. Read-only.
 */
import fs from 'node:fs';
import path from 'node:path';
import { log } from '../../log.js';
import { sessionsDayDir, threadIdFromRolloutName } from './rollout.js';

export interface WatcherCallbacks {
  onLockChange(): void;
  onRolloutChange(threadId: string): void;
}

export class CodexWatchers {
  private lockWatcher: fs.FSWatcher | undefined;
  private readonly dayWatchers = new Map<string, fs.FSWatcher>();
  private lockTimer: NodeJS.Timeout | undefined;
  private disposed = false;

  constructor(
    private readonly codexHome: string,
    private readonly cb: WatcherCallbacks,
  ) {}

  /** (Re)establish watchers: call periodically (handles midnight and directories created later). */
  refresh(): void {
    if (this.disposed) return;
    if (!this.lockWatcher) this.lockWatcher = this.watch(path.join(this.codexHome, 'thread-writer-locks'), () => this.lockEvent(), () => {
      this.lockWatcher = undefined;
    });
    const now = Date.now();
    const wanted = new Set([sessionsDayDir(this.codexHome, new Date(now)), sessionsDayDir(this.codexHome, new Date(now - 86_400_000))]);
    for (const [dir, w] of this.dayWatchers) {
      if (!wanted.has(dir)) {
        w.close();
        this.dayWatchers.delete(dir);
      }
    }
    for (const dir of wanted) {
      if (this.dayWatchers.has(dir)) continue;
      const w = this.watch(
        dir,
        (name) => {
          const id = name ? threadIdFromRolloutName(name) : undefined;
          if (id) this.cb.onRolloutChange(id);
        },
        () => this.dayWatchers.delete(dir),
      );
      if (w) this.dayWatchers.set(dir, w);
    }
  }

  dispose(): void {
    this.disposed = true;
    this.lockWatcher?.close();
    this.lockWatcher = undefined;
    for (const w of this.dayWatchers.values()) w.close();
    this.dayWatchers.clear();
    if (this.lockTimer) clearTimeout(this.lockTimer);
    this.lockTimer = undefined;
  }

  private lockEvent(): void {
    if (this.lockTimer || this.disposed) return;
    this.lockTimer = setTimeout(() => {
      this.lockTimer = undefined;
      if (!this.disposed) this.cb.onLockChange();
    }, 250);
    this.lockTimer.unref?.();
  }

  private watch(dir: string, onEvent: (name: string | undefined) => void, onGone: () => void): fs.FSWatcher | undefined {
    try {
      if (!fs.statSync(dir).isDirectory()) return undefined;
    } catch {
      return undefined;
    }
    try {
      const w = fs.watch(dir, { persistent: false }, (_type, name) => {
        try {
          onEvent(typeof name === 'string' ? name : name ? String(name) : undefined);
        } catch (e) {
          log.debug('codex: watcher callback failed', e);
        }
      });
      w.on('error', () => {
        w.close();
        onGone();
      });
      return w;
    } catch (e) {
      log.debug(`codex: cannot watch ${dir}`, (e as Error).message);
      return undefined;
    }
  }
}
