/**
 * Ids of threads Baton created (thread/start, thread/fork). Codex records app-server threads with
 * source "vscode", so Baton keeps its own list (in ~/.baton, never in ~/.codex) to show them with
 * origin "baton". Bounded, written atomically, tolerant of a missing or corrupt file.
 */
import fs from 'node:fs';
import path from 'node:path';
import { log } from '../../log.js';
import { isRecord } from './util.js';

const MAX_IDS = 2000;

export class OwnedThreads {
  private readonly ids: string[] = [];
  private readonly set = new Set<string>();
  private loaded = false;

  constructor(private readonly file: string | undefined) {}

  has(id: string): boolean {
    this.load();
    return this.set.has(id);
  }

  add(id: string): void {
    this.load();
    if (this.set.has(id)) return;
    this.set.add(id);
    this.ids.push(id);
    while (this.ids.length > MAX_IDS) {
      const old = this.ids.shift();
      if (old) this.set.delete(old);
    }
    this.save();
  }

  private load(): void {
    if (this.loaded) return;
    this.loaded = true;
    if (!this.file) return;
    try {
      const v: unknown = JSON.parse(fs.readFileSync(this.file, 'utf8'));
      const list = isRecord(v) && Array.isArray(v.owned) ? v.owned : [];
      for (const id of list) {
        if (typeof id === 'string' && id && !this.set.has(id)) {
          this.set.add(id);
          this.ids.push(id);
        }
      }
    } catch {
      /* first run or unreadable: start empty */
    }
  }

  private save(): void {
    if (!this.file) return;
    try {
      fs.mkdirSync(path.dirname(this.file), { recursive: true, mode: 0o700 });
      const tmp = `${this.file}.${process.pid}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify({ version: 1, owned: this.ids }), { mode: 0o600 });
      fs.renameSync(tmp, this.file);
    } catch (e) {
      log.debug('codex: cannot save Baton-owned thread ids', e);
    }
  }
}
