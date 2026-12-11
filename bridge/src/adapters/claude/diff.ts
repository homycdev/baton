/**
 * A small line-based unified diff. Common prefix/suffix are trimmed first (most edits are local),
 * the middle is aligned with an LCS table when it is small enough, otherwise it is shown as a
 * whole-block replacement. Output is a standard unified diff with 3 lines of context.
 */

export type DiffOp = { t: ' ' | '-' | '+'; s: string };

const MAX_LCS_CELLS = 4_000_000;

export function splitLines(s: string): string[] {
  if (s.length === 0) return [];
  const lines = s.split(/\r?\n/);
  if (lines[lines.length - 1] === '') lines.pop();
  return lines;
}

export function diffLines(a: string[], b: string[]): DiffOp[] {
  let pre = 0;
  while (pre < a.length && pre < b.length && a[pre] === b[pre]) pre++;
  let suf = 0;
  while (suf < a.length - pre && suf < b.length - pre && a[a.length - 1 - suf] === b[b.length - 1 - suf]) suf++;

  const ops: DiffOp[] = [];
  for (let i = 0; i < pre; i++) ops.push({ t: ' ', s: a[i] });
  const am = a.slice(pre, a.length - suf);
  const bm = b.slice(pre, b.length - suf);
  ops.push(...diffMiddle(am, bm));
  for (let i = a.length - suf; i < a.length; i++) ops.push({ t: ' ', s: a[i] });
  return ops;
}

function diffMiddle(a: string[], b: string[]): DiffOp[] {
  const n = a.length;
  const m = b.length;
  if (n === 0) return b.map((s) => ({ t: '+', s }));
  if (m === 0) return a.map((s) => ({ t: '-', s }));
  if ((n + 1) * (m + 1) > MAX_LCS_CELLS) {
    return [...a.map((s): DiffOp => ({ t: '-', s })), ...b.map((s): DiffOp => ({ t: '+', s }))];
  }
  // lcs[i][j] = LCS length of a[i..] and b[j..]
  const w = m + 1;
  const lcs = new Uint32Array((n + 1) * w);
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      lcs[i * w + j] = a[i] === b[j] ? lcs[(i + 1) * w + j + 1] + 1 : Math.max(lcs[(i + 1) * w + j], lcs[i * w + j + 1]);
    }
  }
  const ops: DiffOp[] = [];
  let i = 0;
  let j = 0;
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      ops.push({ t: ' ', s: a[i] });
      i++;
      j++;
    } else if (lcs[(i + 1) * w + j] >= lcs[i * w + j + 1]) {
      ops.push({ t: '-', s: a[i++] });
    } else {
      ops.push({ t: '+', s: b[j++] });
    }
  }
  while (i < n) ops.push({ t: '-', s: a[i++] });
  while (j < m) ops.push({ t: '+', s: b[j++] });
  return ops;
}

export interface UnifiedOptions {
  /** Path shown in the `---`/`+++` header (relative paths get `a/` and `b/` prefixes). */
  path?: string;
  /** The old side does not exist (new file): header `--- /dev/null`. */
  newFile?: boolean;
  context?: number;
  /** Line number of the first line of `oldText` in the real file (snippet diffs). Default 1. */
  oldStart?: number;
  newStart?: number;
  /** Omit the `---`/`+++` header (used when concatenating several hunks of one file). */
  noHeader?: boolean;
}

/** Unified diff of two texts; empty string when they are equal. */
export function unifiedDiff(oldText: string, newText: string, opts: UnifiedOptions = {}): string {
  if (oldText === newText) return '';
  const ops = diffLines(splitLines(oldText), splitLines(newText));
  const hunks = toHunks(ops, opts.context ?? 3, opts.oldStart ?? 1, opts.newStart ?? 1);
  if (hunks.length === 0) return '';
  return (opts.noHeader ? '' : header(opts.path, opts.newFile)) + hunks.join('');
}

export function header(p: string | undefined, newFile?: boolean): string {
  const name = p ?? 'file';
  const prefixed = (side: string) => (name.startsWith('/') || name.startsWith('~') ? name : `${side}/${name}`);
  return `${newFile ? '--- /dev/null' : `--- ${prefixed('a')}`}\n+++ ${prefixed('b')}\n`;
}

function toHunks(ops: DiffOp[], context: number, oldStart: number, newStart: number): string[] {
  const changes: number[] = [];
  ops.forEach((op, i) => {
    if (op.t !== ' ') changes.push(i);
  });
  if (changes.length === 0) return [];

  // Group change indices whose gap of context lines is small enough to share a hunk.
  const groups: [number, number][] = [];
  let gStart = changes[0];
  let gEnd = changes[0];
  for (let k = 1; k < changes.length; k++) {
    if (changes[k] - gEnd - 1 <= context * 2) {
      gEnd = changes[k];
    } else {
      groups.push([gStart, gEnd]);
      gStart = gEnd = changes[k];
    }
  }
  groups.push([gStart, gEnd]);

  // Line numbers before each op index.
  const oldLine: number[] = new Array(ops.length + 1);
  const newLine: number[] = new Array(ops.length + 1);
  let o = oldStart;
  let n = newStart;
  for (let i = 0; i < ops.length; i++) {
    oldLine[i] = o;
    newLine[i] = n;
    if (ops[i].t !== '+') o++;
    if (ops[i].t !== '-') n++;
  }
  oldLine[ops.length] = o;
  newLine[ops.length] = n;

  return groups.map(([s, e]) => {
    const from = Math.max(0, s - context);
    const to = Math.min(ops.length - 1, e + context);
    let oldCount = 0;
    let newCount = 0;
    const body: string[] = [];
    for (let i = from; i <= to; i++) {
      const op = ops[i];
      if (op.t !== '+') oldCount++;
      if (op.t !== '-') newCount++;
      body.push(op.t + op.s);
    }
    const oStart = oldCount === 0 ? oldLine[from] - 1 : oldLine[from];
    const nStart = newCount === 0 ? newLine[from] - 1 : newLine[from];
    return `@@ -${range(oStart, oldCount)} +${range(nStart, newCount)} @@\n${body.join('\n')}\n`;
  });
}

function range(start: number, count: number): string {
  return count === 1 ? `${start}` : `${start},${count}`;
}

export interface StructuredHunk {
  oldStart: number;
  oldLines: number;
  newStart: number;
  newLines: number;
  lines: string[];
}

/** Render Claude Code's `structuredPatch` (tool result) as unified diff text. */
export function renderStructuredPatch(hunks: StructuredHunk[], p: string | undefined, newFile?: boolean): string {
  if (hunks.length === 0) return '';
  const body = hunks
    .map((h) => `@@ -${range(h.oldStart, h.oldLines)} +${range(h.newStart, h.newLines)} @@\n${h.lines.join('\n')}\n`)
    .join('');
  return header(p, newFile) + body;
}
