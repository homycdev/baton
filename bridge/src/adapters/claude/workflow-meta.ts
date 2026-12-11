/**
 * The `meta` block of a Claude Code Workflow script. The Workflow tool requires every script to begin
 * with `export const meta = { name, description, phases }` as a pure literal (sdk-tools.d.ts
 * WorkflowInput.script); `phases` is a list of `{ title, detail? }`. It is read here with a small
 * literal parser: nothing in the script is ever evaluated.
 */
import { isRecord, oneLine } from './util.js';

export interface WorkflowMeta {
  name?: string;
  description?: string;
  /** Phase titles in declaration order. */
  phases: string[];
}

/** Only the head of a script is searched (the meta block comes first). */
const MAX_SCAN = 64 * 1024;
const MAX_DEPTH = 8;
const MAX_PHASES = 50;

class ParseError extends Error {}

/** A recursive-descent reader for JavaScript literals: objects, arrays, strings, numbers, true/false/null. */
class LiteralReader {
  constructor(
    private readonly src: string,
    private pos: number,
  ) {}

  value(depth = 0): unknown {
    if (depth > MAX_DEPTH) throw new ParseError('too deep');
    this.skip();
    const c = this.src[this.pos];
    if (c === '{') return this.object(depth);
    if (c === '[') return this.array(depth);
    if (c === '"' || c === "'") return this.string(c);
    if (c === '`') return this.template();
    if (c !== undefined && /[-+.\d]/.test(c)) return this.number();
    const id = this.identifier();
    if (id === 'true') return true;
    if (id === 'false') return false;
    if (id === 'null') return null;
    if (id === 'undefined') return undefined;
    throw new ParseError(`not a literal: ${id || c}`);
  }

  private skip(): void {
    const s = this.src;
    for (;;) {
      while (this.pos < s.length && /\s/.test(s[this.pos]!)) this.pos++;
      if (s.startsWith('//', this.pos)) {
        const nl = s.indexOf('\n', this.pos);
        this.pos = nl < 0 ? s.length : nl + 1;
      } else if (s.startsWith('/*', this.pos)) {
        const end = s.indexOf('*/', this.pos + 2);
        if (end < 0) throw new ParseError('unterminated comment');
        this.pos = end + 2;
      } else {
        return;
      }
    }
  }

  private expect(ch: string): void {
    this.skip();
    if (this.src[this.pos] !== ch) throw new ParseError(`expected ${ch}`);
    this.pos++;
  }

  private identifier(): string {
    const m = /^[A-Za-z_$][\w$]*/.exec(this.src.slice(this.pos, this.pos + 256));
    if (!m) return '';
    this.pos += m[0].length;
    return m[0];
  }

  private object(depth: number): Record<string, unknown> {
    this.expect('{');
    const out: Record<string, unknown> = {};
    for (;;) {
      this.skip();
      if (this.src[this.pos] === '}') {
        this.pos++;
        return out;
      }
      const c = this.src[this.pos];
      let key: string;
      if (c === '"' || c === "'") key = this.string(c);
      else if (c !== undefined && /\d/.test(c)) key = String(this.number());
      else key = this.identifier();
      if (!key) throw new ParseError('bad key');
      this.skip();
      if (this.src[this.pos] === ':') {
        this.pos++;
        out[key] = this.value(depth + 1);
      } else {
        out[key] = undefined; // shorthand property: not a literal value
      }
      this.skip();
      if (this.src[this.pos] === ',') this.pos++;
      else if (this.src[this.pos] !== '}') throw new ParseError('expected , or }');
    }
  }

  private array(depth: number): unknown[] {
    this.expect('[');
    const out: unknown[] = [];
    for (;;) {
      this.skip();
      if (this.src[this.pos] === ']') {
        this.pos++;
        return out;
      }
      if (this.src[this.pos] === ',') {
        this.pos++; // hole
        continue;
      }
      out.push(this.value(depth + 1));
      this.skip();
      if (this.src[this.pos] === ',') this.pos++;
      else if (this.src[this.pos] !== ']') throw new ParseError('expected , or ]');
    }
  }

  private number(): number {
    const m = /^[-+]?(?:0[xX][\da-fA-F]+|(?:\d[\d_]*)?\.?\d*(?:[eE][-+]?\d+)?)/.exec(this.src.slice(this.pos, this.pos + 64));
    if (!m || !m[0]) throw new ParseError('bad number');
    this.pos += m[0].length;
    return Number(m[0].replace(/_/g, ''));
  }

  private string(quote: string): string {
    const s = this.src;
    this.pos++;
    let out = '';
    while (this.pos < s.length) {
      const c = s[this.pos++]!;
      if (c === quote) return out;
      if (c === '\n' && quote !== '`') throw new ParseError('newline in string');
      if (c !== '\\') {
        out += c;
        continue;
      }
      out += this.escape();
    }
    throw new ParseError('unterminated string');
  }

  private template(): string {
    const s = this.src;
    this.pos++;
    let out = '';
    while (this.pos < s.length) {
      const c = s[this.pos++]!;
      if (c === '`') return out;
      if (c === '$' && s[this.pos] === '{') throw new ParseError('template expression');
      if (c !== '\\') {
        out += c;
        continue;
      }
      out += this.escape();
    }
    throw new ParseError('unterminated template');
  }

  private escape(): string {
    const s = this.src;
    const e = s[this.pos++];
    switch (e) {
      case 'n':
        return '\n';
      case 't':
        return '\t';
      case 'r':
        return '\r';
      case 'b':
        return '\b';
      case 'f':
        return '\f';
      case 'v':
        return '\v';
      case '0':
        return '\0';
      case '\n':
        return ''; // line continuation
      case 'x': {
        const hex = s.slice(this.pos, this.pos + 2);
        this.pos += 2;
        return /^[\da-fA-F]{2}$/.test(hex) ? String.fromCharCode(parseInt(hex, 16)) : '';
      }
      case 'u': {
        if (s[this.pos] === '{') {
          const end = s.indexOf('}', this.pos);
          const hex = end > 0 ? s.slice(this.pos + 1, end) : '';
          this.pos = end > 0 ? end + 1 : this.pos;
          const cp = parseInt(hex, 16);
          return Number.isFinite(cp) && cp <= 0x10ffff ? String.fromCodePoint(cp) : '';
        }
        const hex = s.slice(this.pos, this.pos + 4);
        this.pos += 4;
        return /^[\da-fA-F]{4}$/.test(hex) ? String.fromCharCode(parseInt(hex, 16)) : '';
      }
      case undefined:
        throw new ParseError('dangling escape');
      default:
        return e;
    }
  }
}

/** The script's `meta` (name, description, phase titles), or undefined when there is none to read. */
export function workflowMeta(script: unknown): WorkflowMeta | undefined {
  if (typeof script !== 'string' || !script) return undefined;
  const src = script.length > MAX_SCAN ? script.slice(0, MAX_SCAN) : script;
  const m = /export\s+const\s+meta\s*=\s*/.exec(src);
  if (!m) return undefined;
  let v: unknown;
  try {
    v = new LiteralReader(src, m.index + m[0].length).value();
  } catch {
    return undefined;
  }
  if (!isRecord(v)) return undefined;
  const meta: WorkflowMeta = { phases: [] };
  if (typeof v.name === 'string' && v.name.trim()) meta.name = oneLine(v.name, 120);
  if (typeof v.description === 'string' && v.description.trim()) meta.description = oneLine(v.description, 300);
  if (Array.isArray(v.phases)) {
    for (const p of v.phases.slice(0, MAX_PHASES)) {
      const title = typeof p === 'string' ? p : isRecord(p) && typeof p.title === 'string' ? p.title : undefined;
      if (title?.trim()) meta.phases.push(oneLine(title, 120));
    }
  }
  return meta;
}
