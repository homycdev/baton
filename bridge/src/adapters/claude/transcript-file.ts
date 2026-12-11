/**
 * One transcript file: metadata from its head and tail at discovery, incremental tailing by byte
 * offset (keeping the partial last line), and on demand a full item mapping (bounded to the last
 * `windowBytes` of very large files). All access is serialised per file.
 */
import { promises as fs } from 'node:fs';
import type { TranscriptItem } from '../../protocol.js';
import { LineSplitter, parseLine, readHeadTail, readRange } from './jsonl.js';
import { MetaTracker, type ToolResultSeen } from './meta.js';
import { TranscriptMapper, type ItemChange } from './transcript-map.js';
import { errorCode } from './util.js';

export interface TranscriptFileOptions {
  headBytes?: number;
  tailBytes?: number;
  /** A full load parses at most this many trailing bytes. */
  windowBytes?: number;
  /** Without a loaded mapper, a jump larger than this re-reads only the tail for metadata. */
  skipAheadBytes?: number;
  maxItems?: number;
}

export interface CatchUpResult {
  /** Item changes (only when the mapper is loaded). */
  changes: ItemChange[];
  /** Tool results seen in the new lines. */
  toolResults: ToolResultSeen[];
  /** True when any line was consumed (metadata may have changed). */
  advanced: boolean;
}

export interface LoadResult {
  mapper: TranscriptMapper;
  /** What this load consumed beyond the previous read position: dispatch it like a catch-up. */
  result: CatchUpResult;
}

const CHUNK = 4 * 1024 * 1024;
/** Read size when looking for the first line boundary of a windowed load. */
const BOUNDARY_PROBE = 1024 * 1024;
const EMPTY: CatchUpResult = { changes: [], toolResults: [], advanced: false };

/** Changes that turn `before` into `after` (a re-read mapper): new items are adds, changed ones updates. */
function diffItems(before: TranscriptItem[], after: TranscriptItem[]): ItemChange[] {
  const prev = new Map(before.map((i) => [i.id, i]));
  const out: ItemChange[] = [];
  for (const item of after) {
    const old = prev.get(item.id);
    if (!old) out.push({ op: 'add', item });
    else if (old !== item && JSON.stringify(old) !== JSON.stringify(item)) out.push({ op: 'update', item });
  }
  return out;
}

export class TranscriptFile {
  meta = new MetaTracker();
  private mapper: TranscriptMapper | undefined;
  private splitter = new LineSplitter();
  /** Bytes read so far (complete lines plus the splitter's pending partial line). */
  private readPos = 0;
  private initialized = false;
  private chain: Promise<unknown> = Promise.resolve();
  private readonly o: Required<TranscriptFileOptions>;

  constructor(
    readonly path: string,
    opts: TranscriptFileOptions = {},
  ) {
    this.o = {
      headBytes: opts.headBytes ?? 48 * 1024,
      tailBytes: opts.tailBytes ?? 128 * 1024,
      windowBytes: opts.windowBytes ?? 32 * 1024 * 1024,
      skipAheadBytes: opts.skipAheadBytes ?? 8 * 1024 * 1024,
      maxItems: opts.maxItems ?? 20_000,
    };
  }

  get loaded(): boolean {
    return this.mapper !== undefined;
  }

  get isInitialized(): boolean {
    return this.initialized;
  }

  /** The loaded mapper, if any (no I/O). */
  peekMapper(): TranscriptMapper | undefined {
    return this.mapper;
  }

  /** Release the item cache (metadata tracking continues). */
  dropMapper(): void {
    this.mapper = undefined;
  }

  /** Read new bytes since the last call. Initialises from head/tail on first use. */
  catchUp(): Promise<CatchUpResult> {
    return this.serial(() => this.doCatchUp());
  }

  /** Ensure the full item mapping is loaded and current; returns it. */
  async load(): Promise<TranscriptMapper> {
    return (await this.loadWithChanges()).mapper;
  }

  /**
   * Like load(), and also returns what the read consumed beyond the previous position (item changes
   * when a mapper was loaded already, tool results). The caller must forward that like a catch-up:
   * those lines are not read again.
   */
  loadWithChanges(): Promise<LoadResult> {
    return this.serial(async () => {
      const result = this.mapper ? await this.doCatchUp() : await this.fullLoad();
      return { mapper: this.mapper ?? new TranscriptMapper({ maxItems: this.o.maxItems }), result };
    });
  }

  private serial<T>(fn: () => Promise<T>): Promise<T> {
    const run = this.chain.then(fn, fn);
    this.chain = run.catch(() => undefined);
    return run;
  }

  private async size(): Promise<number | undefined> {
    try {
      return (await fs.stat(this.path)).size;
    } catch (e) {
      if (errorCode(e) === 'ENOENT' || errorCode(e) === 'ENOTDIR') return undefined;
      throw e;
    }
  }

  private async init(): Promise<void> {
    const ht = await readHeadTail(this.path, this.o.headBytes, this.o.tailBytes);
    const meta = new MetaTracker();
    for (const line of [...ht.head, ...ht.tail]) {
      const rec = parseLine(line);
      if (rec) meta.apply(rec);
    }
    this.meta = meta;
    this.readPos = ht.endOffset;
    this.splitter.reset();
    this.initialized = true;
  }

  private async doCatchUp(): Promise<CatchUpResult> {
    const size = await this.size();
    if (size === undefined) return EMPTY;
    if (!this.initialized) {
      // E.g. the file appeared after a phone started watching it: its (empty) mapper is replaced,
      // and the difference goes out as changes.
      if (this.mapper) return { ...(await this.reload(this.mapper)), advanced: true };
      await this.init();
      return { ...EMPTY, advanced: true };
    }
    if (size < this.readPos) {
      // Truncated or rewritten: start over.
      const old = this.mapper;
      this.mapper = undefined;
      this.initialized = false;
      if (old) return { ...(await this.reload(old)), advanced: true };
      await this.init();
      return { ...EMPTY, advanced: true };
    }
    if (size === this.readPos) return EMPTY;
    if (!this.mapper && size - this.readPos > this.o.skipAheadBytes) {
      await this.init(); // far behind and nobody needs items: refresh metadata from the tail
      return { ...EMPTY, advanced: true };
    }
    const result: CatchUpResult = { changes: [], toolResults: [], advanced: false };
    while (this.readPos < size) {
      const end = Math.min(size, this.readPos + CHUNK);
      const buf = await readRange(this.path, this.readPos, end);
      if (buf.length === 0) break;
      this.readPos += buf.length;
      for (const line of this.splitter.push(buf)) {
        const rec = parseLine(line);
        if (!rec) continue;
        result.advanced = true;
        result.toolResults.push(...this.meta.apply(rec));
        if (this.mapper) result.changes.push(...this.mapper.consume(rec));
      }
    }
    return result;
  }

  /** A fresh full load replacing `old`; the differences come back as changes. */
  private async reload(old: TranscriptMapper): Promise<CatchUpResult> {
    const before = old.list();
    const result = await this.fullLoad();
    return { ...result, changes: diffItems(before, this.mapper?.list() ?? []) };
  }

  /** First line boundary at or after `from` (scanning as far as needed), or `size` when there is none. */
  private async nextLineStart(from: number, size: number): Promise<number> {
    for (let pos = from; pos < size; pos += BOUNDARY_PROBE) {
      const probe = await readRange(this.path, pos, Math.min(size, pos + BOUNDARY_PROBE));
      if (probe.length === 0) break;
      const nl = probe.indexOf(0x0a);
      if (nl >= 0) return pos + nl + 1;
    }
    return size;
  }

  /** Load the item mapping from scratch; returns the tool results of lines past the previous read position. */
  private async fullLoad(): Promise<CatchUpResult> {
    const size = await this.size();
    const mapper = new TranscriptMapper({ maxItems: this.o.maxItems });
    if (size === undefined) {
      this.mapper = mapper;
      return EMPTY;
    }
    if (!this.initialized) await this.init();
    // Begin at a line boundary inside the trailing window (a line can be several MB: base64 images).
    const start = size > this.o.windowBytes ? await this.nextLineStart(size - this.o.windowBytes, size) : 0;
    const splitter = new LineSplitter();
    const meta = this.meta;
    const result: CatchUpResult = { changes: [], toolResults: [], advanced: false };
    // Metadata already covers the lines before this offset (a line boundary); only newer ones update it.
    const metaPos = Math.max(start, this.readPos - this.splitter.pendingBytes);
    const consume = (buf: Buffer, withMeta: boolean) => {
      for (const line of splitter.push(buf)) {
        const rec = parseLine(line);
        if (!rec) continue;
        mapper.consume(rec);
        if (withMeta) {
          result.advanced = true;
          result.toolResults.push(...meta.apply(rec));
        }
      }
    };
    let pos = start;
    while (pos < size) {
      const end = Math.min(size, pos + CHUNK);
      const buf = await readRange(this.path, pos, end);
      if (buf.length === 0) break;
      const from = pos;
      pos += buf.length;
      if (pos <= metaPos) consume(buf, false);
      else if (from >= metaPos) consume(buf, true);
      else {
        consume(buf.subarray(0, metaPos - from), false);
        consume(buf.subarray(metaPos - from), true);
      }
    }
    this.mapper = mapper;
    this.splitter = splitter;
    this.readPos = pos;
    this.initialized = true;
    return result;
  }
}
