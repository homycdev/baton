import fs from 'node:fs';
import path from 'node:path';
import type { Risk } from './protocol.js';

/**
 * Longer commands are not analysed: they are high risk outright (the phone cannot show them in full
 * either, see Hub.requestApproval), and the analysis stays linear in a bounded input.
 */
export const COMMAND_ANALYSIS_MAX = 16 * 1024;

/** Patterns on the whitespace-collapsed command. Each is linear: no `.*` or lazy scan before an alternation. */
const HIGH: RegExp[] = [
  /\bsudo\b/,
  /\brm\s+(-[a-zA-Z]*[rR][a-zA-Z]*|--recursive)\b/,
  /\bgit\s+reset\s+--hard\b/,
  /\bgit\s+clean\s+-[a-zA-Z]*f/,
  /\bgit\s+branch\s+-D\b/,
  /\bchmod\s+-R\b/,
  /\bchown\s+-R\b/,
  /\bmkfs(\.\w+)?\b/,
  /\bdd\s+if=/,
  /\b(drop|truncate)\s+(table|database|schema)\b/i,
  /\bkubectl\s+(delete|drain|apply)\b/,
  /\bterraform\s+(apply|destroy)\b/,
  /\bdocker\s+(system\s+prune|rm\s+-f|volume\s+rm)\b/,
  /\bnpm\s+publish\b/,
  /:\(\)\s*\{\s*:\|:&\s*\};:/,
  />\s*\/dev\/(sd|disk|nvme)/,
  /\bshutdown\b|\breboot\b/,
  // Remote code into a shell without a pipe: bash <(curl …), sh -c "$(curl …)", source <(curl …).
  /(?:^|[\s;&|(])(?:sh|bash|zsh|dash|ksh|source|\.)\s+<\(\s*(?:curl|wget)\b/,
  /\b(?:sh|bash|zsh|dash|ksh)\s+-c\s+["']?\$\(\s*(?:curl|wget)\b/,
];

/** Programs that execute what is piped into them. */
const SHELL_RE = /^(?:sudo\s+)?(?:sh|bash|zsh|dash|ksh|fish|python[0-9.]*|perl|ruby|node)\b/;

interface Segment {
  text: string;
  /** The operator that follows this segment (`|`, `&&`, `||`, `;`, newline), if any. */
  next?: string;
}

/** Split a command at `&&`, `||`, `;`, `|` and newlines (quotes are not interpreted: conservative). */
function splitSegments(command: string): Segment[] {
  const out: Segment[] = [];
  const s = command.replace(/>\|/g, '>'); // noclobber override is a plain redirect here
  const re = /\|\||&&|[;|\n]/g;
  let last = 0;
  for (const m of s.matchAll(re)) {
    const text = s.slice(last, m.index).trim();
    if (text) out.push({ text, next: m[0] });
    last = m.index + m[0].length;
  }
  const rest = s.slice(last).trim();
  if (rest) out.push({ text: rest });
  return out;
}

const ASSIGNMENT_RE = /^[A-Za-z_][A-Za-z0-9_]*=/;
const PREFIX_WORDS = new Set(['command', 'builtin', 'nohup', 'time', 'exec', 'nice', 'env']);

/** The words of a segment with leading `VAR=value` assignments and wrappers (`env`, `nohup`, …) removed. */
function commandWords(seg: string): string[] {
  const words = seg.split(/\s+/).filter(Boolean);
  let i = 0;
  while (i < words.length && (ASSIGNMENT_RE.test(words[i]!) || PREFIX_WORDS.has(words[i]!) || (i > 0 && words[i - 1] === 'env' && words[i]!.startsWith('-')))) i++;
  return words.slice(i);
}

function unquote(w: string): string {
  return w.replace(/^["']+|["']+$/g, '');
}

/** Redirection targets in a segment (`> f`, `>>f`, `2> f`, `&> f`, `>& f`); fd duplications (`2>&1`) are not targets. */
function redirectTargets(seg: string): string[] {
  const out: string[] = [];
  let i = 0;
  while (i < seg.length) {
    if (seg[i] !== '>') {
      i++;
      continue;
    }
    let j = i + 1;
    if (seg[j] === '>') j++;
    if (seg[j] === '&') {
      j++;
      if (j < seg.length && /[\d-]/.test(seg[j]!)) {
        i = j + 1; // >&2, >&-: duplication or close
        continue;
      }
    }
    while (j < seg.length && (seg[j] === ' ' || seg[j] === '\t')) j++;
    let k = j;
    while (k < seg.length && !/[\s;&|<>()]/.test(seg[k]!)) k++;
    if (k > j) out.push(unquote(seg.slice(j, k)));
    i = Math.max(k, i + 1);
  }
  return out;
}

/** Files a segment writes or deletes: redirections, `tee` files, `rm`/`mv` arguments, the `cp` destination. */
function writeTargets(seg: string): string[] {
  const targets = redirectTargets(seg);
  const words = commandWords(seg);
  const cmd = words[0];
  const args = words.slice(1).map(unquote);
  const operands = args.filter((a) => !a.startsWith('-'));
  // Output-file options: git diff/log --output, curl -o, wget -O, sort/tree -o.
  for (let i = 0; i < args.length; i++) {
    const a = args[i]!;
    const next = args[i + 1];
    const eq = /^--output(?:-document)?=(.+)$/.exec(a);
    if (eq) targets.push(eq[1]!);
    else if ((a === '--output' || a === '--output-document') && next) targets.push(next);
    else if (a === '-o' && next && (cmd === 'curl' || cmd === 'sort' || cmd === 'tree')) targets.push(next);
    else if (a === '-O' && next && cmd === 'wget') targets.push(next);
  }
  switch (cmd) {
    case 'tee':
    case 'rm':
    case 'mv':
    case 'unlink':
    case 'shred':
      targets.push(...operands);
      break;
    case 'cp': {
      const t = args.findIndex((a) => a === '-t' || a === '--target-directory');
      if (t >= 0 && args[t + 1]) targets.push(args[t + 1]!);
      for (const a of args) if (a.startsWith('--target-directory=')) targets.push(a.slice('--target-directory='.length));
      if (operands.length > 1) targets.push(operands.at(-1)!);
      break;
    }
    default:
      break;
  }
  return targets;
}

const HARMLESS_TARGET_RE = /^\/(?:dev\/(?:null|stdout|stderr|tty|fd\/\d+)$|tmp\/|private\/tmp\/)/;

/**
 * Whether `target` (as written in the command) lies outside `cwd`. Home-relative paths (`~/…`,
 * `$HOME/…`: dotfiles, keys) and unknown destinations (other variables, substitutions) count as
 * outside.
 */
function isOutside(target: string, cwd: string): boolean {
  const t = target;
  if (t === '~' || t.startsWith('~/') || /[$`]/.test(t)) return true;
  if (HARMLESS_TARGET_RE.test(t)) return false;
  const root = path.resolve(cwd);
  const abs = path.resolve(root, t);
  return abs !== root && !abs.startsWith(root + path.sep);
}

function writesOutside(segments: Segment[], cwd: string): boolean {
  return segments.some((s) => writeTargets(s.text).some((t) => isOutside(t, cwd)));
}

/** `curl … | sh`, also through other pipeline stages (`curl … | tee x | bash`). */
function pipesIntoShell(segments: Segment[]): boolean {
  let fetched = false;
  for (let i = 0; i < segments.length; i++) {
    const s = segments[i]!;
    if (fetched && SHELL_RE.test(commandWords(s.text).join(' '))) return true;
    if (/\b(?:curl|wget)\b/.test(s.text)) fetched = true;
    if (s.next !== '|') fetched = false;
  }
  return false;
}

/** `git push --force` / `-f` / `--force-with-lease`, checked per segment. */
function forcePush(segments: Segment[]): boolean {
  return segments.some((s) => /\bgit\s+push\b/.test(s.text) && /\s(?:--force|-f|--force-with-lease)(?:[\s=]|$)/.test(s.text));
}

/** `find … -delete`, or `find … -exec rm …`: a recursive delete. */
function findDeletes(segments: Segment[]): boolean {
  return segments.some((s) => {
    const words = commandWords(s.text);
    if (words[0] !== 'find') return false;
    return words.some((w, i) => w === '-delete' || (/^-(?:exec|execdir|ok|okdir)$/.test(w) && /^(?:rm|shred|unlink)$/.test(words[i + 1] ?? '')));
  });
}

const LISTING_BRANCH_FLAGS = new Set(['-a', '-r', '-v', '-vv', '-l', '--all', '--remotes', '--verbose', '--list', '--show-current', '--no-color']);
const SED_PRINT_RE = /^(['"]?)(?:(?:\d+|\$)(?:,(?:\d+|\$))?|\/[^/]*\/)p\1$/;

/** A segment that only reads: an exact allow-list of read-only programs and forms. */
function isReadOnly(seg: string): boolean {
  // Redirections, command and process substitution can write or run anything.
  if (/[>`]|\$\(|<\(/.test(seg)) return false;
  const words = commandWords(seg);
  // Any `VAR=value` prefix or wrapper (`PATH=/tmp/x ls`, `env …`) can change what actually runs.
  if (words.length === 0 || words.length !== seg.split(/\s+/).filter(Boolean).length) return false;
  const [cmd, ...args] = words as [string, ...string[]];
  const has = (...flags: string[]) => args.some((a) => flags.some((f) => a === f || a.startsWith(`${f}=`)));
  switch (cmd) {
    case 'ls':
    case 'll':
    case 'la':
    case 'pwd':
    case 'cat':
    case 'head':
    case 'tail':
    case 'less':
    case 'wc':
    case 'file':
    case 'stat':
    case 'which':
    case 'whoami':
    case 'date':
    case 'echo':
    case 'printenv':
    case 'du':
    case 'df':
    case 'grep':
    case 'ag':
    case 'cut':
    case 'jq':
      return true;
    case 'tree':
      return !has('-o');
    case 'sort':
      return !has('-o', '--output');
    case 'uniq':
      return args.filter((a) => !a.startsWith('-')).length <= 1; // a second operand is the output file
    case 'rg':
      return !has('--pre');
    case 'fd':
      return !has('-x', '--exec', '-X', '--exec-batch');
    case 'yq':
      return !has('-i', '--inplace');
    case 'find':
      return !args.some((a) => /^-(?:exec|execdir|ok|okdir|delete|fprint0?|fprintf|fls)$/.test(a));
    case 'sed': {
      // Only `sed -n '<lines>p' file…` / `sed -n '/re/p' file…`.
      if (args[0] !== '-n') return false;
      const rest = args[1] === '-e' ? args.slice(2) : args.slice(1);
      return !!rest[0] && SED_PRINT_RE.test(rest[0]) && rest.slice(1).every((a) => !a.startsWith('-'));
    }
    case 'git': {
      let g = 0;
      while (args[g] === '--no-pager' || (args[g] === '-C' && args[g + 1] !== undefined)) g += args[g] === '-C' ? 2 : 1;
      const [sub, ...gargs] = args.slice(g);
      if (gargs.some((a) => a === '--output' || a.startsWith('--output='))) return false;
      switch (sub) {
        case 'status':
        case 'log':
        case 'diff':
        case 'show':
        case 'rev-parse':
        case 'blame':
        case 'ls-files':
        case 'describe':
          return true;
        case 'branch':
          return gargs.every((a) => LISTING_BRANCH_FLAGS.has(a));
        case 'remote':
          return gargs.length === 0 || (gargs.length === 1 && (gargs[0] === '-v' || gargs[0] === '--verbose')) || ((gargs[0] === 'show' || gargs[0] === 'get-url') && gargs.length === 2);
        case 'tag':
          return gargs.length === 0 || ((gargs[0] === '-l' || gargs[0] === '--list') && gargs.length <= 2);
        default:
          return false;
      }
    }
    case 'node':
    case 'python':
    case 'python3':
    case 'ruby':
    case 'go':
    case 'cargo':
    case 'rustc':
    case 'java':
    case 'npm':
    case 'pnpm':
    case 'yarn':
      if (args.length === 1 && (args[0] === '-v' || args[0] === '-V' || args[0] === '--version')) return true;
      return (cmd === 'npm' || cmd === 'pnpm' || cmd === 'yarn') && args.length >= 1 && ['ls', 'list', 'view', 'outdated'].includes(args[0]!);
    default:
      return false;
  }
}

/** Heuristic risk label for a shell command (see docs/PROTOCOL.md §5.3). */
export function commandRisk(command: string, cwd?: string): Risk {
  if (command.length > COMMAND_ANALYSIS_MAX) return 'high';
  const c = ` ${command.replace(/\s+/g, ' ').trim()} `;
  if (HIGH.some((r) => r.test(c))) return 'high';
  const segments = splitSegments(command);
  if (pipesIntoShell(segments) || forcePush(segments) || findDeletes(segments)) return 'high';
  if (cwd && writesOutside(segments, cwd)) return 'high';
  if (segments.length > 0 && segments.every((s) => isReadOnly(s.text))) return 'low';
  return 'medium';
}

/** `p` with symlinks resolved as far as it exists (a new file's folder can still be a link). */
function realPathOf(p: string): string {
  const rest: string[] = [];
  for (let cur = p; ; ) {
    try {
      return path.join(fs.realpathSync(cur), ...rest.reverse());
    } catch {
      const parent = path.dirname(cur);
      if (parent === cur) return p;
      rest.push(path.basename(cur));
      cur = parent;
    }
  }
}

/** Risk for a file write/edit at `filePath`, judged by where it really lands (symlinks resolved). */
export function editRisk(filePath: string | undefined, cwd?: string): Risk {
  if (!filePath) return 'medium';
  if (!cwd) return 'medium';
  const root = path.resolve(cwd);
  const abs = path.resolve(root, filePath);
  const realRoot = realPathOf(root);
  const real = realPathOf(abs);
  const inside = (p: string, r: string) => p === r || p.startsWith(r + path.sep);
  if (!inside(abs, root) || !inside(real, realRoot)) return 'high';
  const secret = /(^|\/)\.(env|ssh|aws|gnupg)(\/|$)|id_rsa|\.pem$|credentials/i;
  if (secret.test(abs) || secret.test(real)) return 'high';
  return 'medium';
}

/** Risk for a non-shell tool by name. */
export function toolRisk(toolName: string): Risk {
  const n = toolName.toLowerCase();
  if (/^(read|glob|grep|ls|websearch|webfetch|todowrite|todoread|notebookread|bashoutput|tasklist|taskget)$/.test(n)) return 'low';
  if (/^(killshell|killbash)$/.test(n)) return 'medium';
  return 'medium';
}
