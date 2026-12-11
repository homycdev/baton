/**
 * Classifies the text of a transcript `user` line. Claude Code stores several non-prompt things as
 * user messages (slash-command wrappers, local command output, `!` shell mode, cross-session
 * messages, interruption markers); the phone should see them for what they are.
 */
import { oneLine, stripAnsi } from './util.js';

export interface UserTextClass {
  kind: 'user' | 'system';
  text: string;
  /** Starts a turn (typed prompt, slash command, cross-session message / Baton nudge). */
  prompt: boolean;
  /** Good enough to title a session with (plain typed text only). */
  titleWorthy: boolean;
  /** Output of a local command / interruption: the session is back at the prompt. */
  endsTurn?: boolean;
  /** `nudge`: a note from another session or from Baton (cross-session inbox), not typed by the user. */
  via?: 'nudge' | 'queued';
  /** Its sender (`from-name`). */
  from?: string;
  /** A background task's `<task-notification>`. */
  task?: TaskNotice;
}

/** What a `<task-notification>` says about a background task (agent, workflow, shell…). */
export interface TaskNotice {
  taskId?: string;
  /** The tool call that launched the task (`toolu_…`). */
  toolUseId?: string;
  /** `completed` | `failed` | `killed` | `stopped` …, as written. */
  status?: string;
  summary?: string;
}

/** The first `<name …>body</name>` element of a text. */
interface Element {
  /** What stands between the name and the `>` of the opening tag (its attributes, with their leading space). */
  attrs: string;
  /** Index of the opening `<`. */
  start: number;
  /** Where the body starts (just after the opening tag). */
  bodyStart: number;
  /** Where the body ends: the first `</name>` after the opening tag. */
  bodyEnd: number;
}

/**
 * The first `<name>` or `<name attrs>` that a `</name>` follows; its body runs to the first such closing tag (what
 * `<name(?:\s[^>]*)?>([\s\S]*?)</name>` matches). Linear in the length of the text: that backtracking regex is
 * quadratic when openers come without a closer, and these run over whole transcript lines (megabytes of pasted text
 * or `!cat` output, say) on the bridge's only thread.
 */
function element(raw: string, name: string): Element | undefined {
  const open = `<${name}`;
  const close = `</${name}>`;
  for (let at = 0; ; ) {
    const start = raw.indexOf(open, at);
    if (start < 0) return undefined;
    const after = start + open.length;
    const c = raw.charAt(after);
    let bodyStart: number;
    if (c === '>') {
      bodyStart = after + 1;
    } else if (c !== '' && /\s/.test(c)) {
      const gt = raw.indexOf('>', after);
      if (gt < 0) return undefined; // and no later opening tag ends either
      bodyStart = gt + 1;
    } else {
      at = after; // another name that starts the same (`<namex`)
      continue;
    }
    // Any later opening tag ends at or after this one, so without a closer here there is none for them either.
    const bodyEnd = raw.indexOf(close, bodyStart);
    if (bodyEnd < 0) return undefined;
    return { attrs: raw.slice(after, bodyStart - 1), start, bodyStart, bodyEnd };
  }
}

function tag(raw: string, name: string): string | undefined {
  const el = element(raw, name);
  return el ? raw.slice(el.bodyStart, el.bodyEnd) : undefined;
}

const SKIP_TAGS = /^<(system-reminder|local-command-caveat|command-message|user-prompt-submit-hook|session-start-hook)[\s>]/;

/** The sender shown for a cross-session message without a usable `from-name`. */
export const UNKNOWN_SENDER = 'another session';

/** Sender name as shown: one line, ≤ 64 characters. */
export function senderName(name: unknown): string {
  return typeof name === 'string' && name.trim() ? oneLine(name, 64) : UNKNOWN_SENDER;
}

/**
 * A cross-session envelope `<cross-session-message from-name="…">body</cross-session-message>`.
 * `whole`: the text must be exactly one envelope (a typed prompt that merely mentions the tag is not
 * one); otherwise the first envelope anywhere in the text (Claude Code wraps an inbox message that
 * starts a turn in a short explanation).
 */
export function crossSessionMessage(raw: string, whole = true): { from: string; body: string } | undefined {
  const name = 'cross-session-message';
  const close = `</${name}>`;
  const t = whole ? raw.trim() : raw;
  // whole: the envelope opens the text and its closing tag ends it.
  if (whole && !t.endsWith(close)) return undefined;
  const el = element(t, name);
  if (!el || (whole && el.start !== 0)) return undefined;
  const body = t.slice(el.bodyStart, whole ? t.length - close.length : el.bodyEnd);
  // Claude Code writes other attributes (from, from-session, …) before from-name.
  const from = /(?:^|\s)from-name="([^"]*)"/.exec(el.attrs)?.[1];
  return { from: senderName(from), body: body.trim() };
}

/** The pieces of a `<task-notification>` (the text is the whole envelope), or undefined. */
export function taskNotification(raw: string): TaskNotice | undefined {
  const inner = tag(raw.trim(), 'task-notification');
  if (inner === undefined) return undefined;
  const out: TaskNotice = {};
  const id = tag(inner, 'task-id')?.trim();
  const tool = tag(inner, 'tool-use-id')?.trim();
  const status = tag(inner, 'status')?.trim();
  const summary = tag(inner, 'summary')?.trim();
  if (id) out.taskId = id;
  if (tool) out.toolUseId = tool;
  if (status) out.status = status;
  if (summary) out.summary = summary;
  return out;
}

/** A user item for a cross-session message: a nudge from Baton titles a session like a prompt. */
export function nudgeClass(from: string, body: string): UserTextClass {
  return { kind: 'user', text: body, prompt: true, titleWorthy: from === 'Baton', via: 'nudge', from };
}

export function classifyUserText(raw: string): UserTextClass | undefined {
  const t = raw.trim();
  if (!t) return undefined;

  if (/^\[Request interrupted by user[^\]]*\]$/.test(t)) {
    return { kind: 'system', text: 'Interrupted by the user', prompt: false, titleWorthy: false, endsTurn: true };
  }
  if (t.startsWith('Caveat: The messages below were generated by the user while running local commands')) {
    return undefined;
  }
  if (!t.startsWith('<')) return { kind: 'user', text: raw, prompt: true, titleWorthy: true };

  const cmd = tag(t, 'command-name');
  if (cmd !== undefined) {
    const args = (tag(t, 'command-args') ?? '').trim();
    const name = cmd.trim();
    return { kind: 'user', text: args ? `${name} ${args}` : name, prompt: true, titleWorthy: false };
  }
  const stdout = tag(t, 'local-command-stdout');
  const stderr = tag(t, 'local-command-stderr');
  if (stdout !== undefined || stderr !== undefined) {
    const out = stripAnsi([stdout ?? '', stderr ?? ''].filter((s) => s.trim()).join('\n')).trim();
    return out ? { kind: 'system', text: out, prompt: false, titleWorthy: false, endsTurn: true } : undefined;
  }
  const bashIn = tag(t, 'bash-input');
  if (bashIn !== undefined) return { kind: 'user', text: `! ${bashIn.trim()}`, prompt: false, titleWorthy: false };
  const bashOut = tag(t, 'bash-stdout');
  const bashErr = tag(t, 'bash-stderr');
  if (bashOut !== undefined || bashErr !== undefined) {
    const out = stripAnsi([bashOut ?? '', bashErr ?? ''].filter((s) => s.trim()).join('\n')).trim();
    return out ? { kind: 'system', text: out, prompt: false, titleWorthy: false, endsTurn: true } : undefined;
  }
  const xs = crossSessionMessage(t);
  if (xs) return nudgeClass(xs.from, xs.body);
  const task = taskNotification(t);
  if (task) {
    const summary = task.summary ?? task.status ?? '';
    return { kind: 'system', text: summary ? `Background task: ${summary}` : 'Background task update', prompt: false, titleWorthy: false, task };
  }
  if (SKIP_TAGS.test(t)) return undefined;
  return { kind: 'user', text: raw, prompt: true, titleWorthy: true };
}
