/**
 * Tolerant JSONL reading for Claude Code transcripts: byte-range reads, a line splitter that keeps
 * the partial last line, and a cheap pre-filter for the large line types Baton never needs
 * (`api-request*` payloads, data-flow records, …) so they are skipped without JSON.parse.
 */
import { promises as fs } from 'node:fs';
import { isRecord } from './util.js';

/** Lines whose first key is `type` with one of these values carry nothing Baton shows. */
const SKIP_TYPES = [
  'api-request',
  'api-request-blob',
  'api-request-route',
  'api-request-shape',
  'data-flow-records',
  'file-history-snapshot',
  'file-history-delta',
  'atis-latch',
  'queue-operation',
  'bridge-session',
  'tools-used',
  'derived-from',
  'last-prompt',
];
const SKIP_PREFIXES = SKIP_TYPES.map((t) => `{"type":"${t}"`);

/** True for lines that can be dropped unparsed. */
export function sniffSkip(line: string): boolean {
  if (!line.startsWith('{"type":"')) return false;
  for (const p of SKIP_PREFIXES) {
    if (line.startsWith(p) && (line[p.length] === ',' || line[p.length] === '}')) return true;
  }
  return false;
}

/** Parse a transcript line into an object; undefined for blank, invalid or skipped lines. */
export function parseLine(line: string): Record<string, unknown> | undefined {
  const s = line.trim();
  if (!s || sniffSkip(s)) return undefined;
  try {
    const o: unknown = JSON.parse(s);
    return isRecord(o) ? o : undefined;
  } catch {
    return undefined;
  }
}

const NL = 0x0a;

/**
 * Splits a byte stream into complete lines, keeping the trailing partial line for the next push.
 * Lines are decoded individually, so multi-byte characters split across chunks are safe. A single
 * line longer than `maxLine` bytes is discarded instead of growing the buffer without bound.
 */
export class LineSplitter {
  private pending: Buffer[] = [];
  private pendingLen = 0;
  private discarding = false;

  constructor(private readonly maxLine = 16 * 1024 * 1024) {}

  /** Bytes held for the incomplete last line. */
  get pendingBytes(): number {
    return this.pendingLen;
  }

  push(chunk: Buffer): string[] {
    const lines: string[] = [];
    let start = 0;
    for (;;) {
      const i = chunk.indexOf(NL, start);
      if (i < 0) break;
      const part = chunk.subarray(start, i);
      if (this.discarding) {
        this.discarding = false;
      } else if (this.pendingLen > 0) {
        this.pending.push(part);
        lines.push(Buffer.concat(this.pending).toString('utf8'));
      } else {
        lines.push(part.toString('utf8'));
      }
      this.pending = [];
      this.pendingLen = 0;
      start = i + 1;
    }
    if (start < chunk.length && !this.discarding) {
      const rest = chunk.subarray(start);
      if (this.pendingLen + rest.length > this.maxLine) {
        this.pending = [];
        this.pendingLen = 0;
        this.discarding = true;
      } else {
        // Copy: the caller may reuse its buffer.
        this.pending.push(Buffer.from(rest));
        this.pendingLen += rest.length;
      }
    }
    return lines;
  }

  reset(): void {
    this.pending = [];
    this.pendingLen = 0;
    this.discarding = false;
  }
}

/** Read bytes [start, end) of a file. */
export async function readRange(file: string, start: number, end: number): Promise<Buffer> {
  const len = Math.max(0, end - start);
  if (len === 0) return Buffer.alloc(0);
  const fh = await fs.open(file, 'r');
  try {
    const buf = Buffer.alloc(len);
    let off = 0;
    while (off < len) {
      const { bytesRead } = await fh.read(buf, off, len - off, start + off);
      if (bytesRead === 0) break;
      off += bytesRead;
    }
    return off === len ? buf : buf.subarray(0, off);
  } finally {
    await fh.close();
  }
}

export interface HeadTail {
  size: number;
  mtimeMs: number;
  /** Complete lines from the start of the file (all lines when the file is small). */
  head: string[];
  /** Complete lines from the end window (empty when `head` already covers the whole file). */
  tail: string[];
  /** Byte offset just past the last complete line (where tailing should continue). */
  endOffset: number;
}

/** Read the head and tail of a (possibly huge) JSONL file without reading the middle. */
export async function readHeadTail(file: string, headBytes: number, tailBytes: number): Promise<HeadTail> {
  const st = await fs.stat(file);
  const size = st.size;
  if (size <= headBytes + tailBytes) {
    const buf = await readRange(file, 0, size);
    const { lines, consumed } = completeLines(buf);
    return { size, mtimeMs: st.mtimeMs, head: lines, tail: [], endOffset: consumed };
  }
  const headBuf = await readRange(file, 0, headBytes);
  const head = completeLines(headBuf).lines;
  const tailStart = size - tailBytes;
  const tailBuf = await readRange(file, tailStart, size);
  // Drop the first (cut) line of the tail window.
  const firstNl = tailBuf.indexOf(NL);
  const body = firstNl < 0 ? Buffer.alloc(0) : tailBuf.subarray(firstNl + 1);
  const { lines, consumed } = completeLines(body);
  const bodyStart = tailStart + (firstNl < 0 ? tailBuf.length : firstNl + 1);
  return { size, mtimeMs: st.mtimeMs, head, tail: lines, endOffset: bodyStart + consumed };
}

/** Complete lines of a buffer and the number of bytes they span (excluding a partial last line). */
export function completeLines(buf: Buffer): { lines: string[]; consumed: number } {
  const lastNl = buf.lastIndexOf(NL);
  if (lastNl < 0) return { lines: [], consumed: 0 };
  const lines = buf.subarray(0, lastNl).toString('utf8').split('\n');
  return { lines, consumed: lastNl + 1 };
}
