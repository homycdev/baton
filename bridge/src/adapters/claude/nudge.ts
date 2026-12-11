/**
 * Nudges: a short message delivered to a live, observed Claude Code session through its
 * cross-session inbox socket (research C.7, CLI ≥ 2.1.224). Claude sees it as a message from
 * "Baton", not from the user: it cannot approve anything and slash commands do not run.
 */
import net from 'node:net';
import { BatonError } from '../../protocol.js';
import { errorCode, errorMessage } from './util.js';

const MAX_TEXT = 8000;

/** `from-name` sanitising as Claude Code does it: strip `"`, CR, LF, `<`, `>`. */
export function sanitizeFromName(name: string): string {
  const s = name.replace(/["\r\n<>]/g, '').trim().slice(0, 64);
  return s || 'Baton';
}

/** The NDJSON line for one inbox message. */
export function inboxLine(textIn: string, fromName = 'Baton'): string {
  // Keep the text inside its envelope: drop anything that looks like the envelope tags.
  const body = textIn
    .replace(/\r\n?/g, '\n')
    .replace(/<\/?\s*cross-session-message\b[^>]*>/gi, '')
    .trim()
    .slice(0, MAX_TEXT);
  const content = `<cross-session-message from-name="${sanitizeFromName(fromName)}">\n${body}\n</cross-session-message>`;
  return `${JSON.stringify({ type: 'user', message: { role: 'user', content }, priority: 'next' })}\n`;
}

/** Connect, write one line, end. Resolves once the line is flushed to the socket. */
export function sendNudge(socketPath: string, textIn: string, opts: { timeoutMs?: number; fromName?: string } = {}): Promise<void> {
  if (process.platform === 'win32') {
    return Promise.reject(new BatonError('unsupported', 'Nudges are not supported on Windows'));
  }
  if (!textIn.trim()) return Promise.reject(new BatonError('bad_request', 'The message is empty'));
  const line = inboxLine(textIn, opts.fromName);
  const timeoutMs = opts.timeoutMs ?? 3000;
  return new Promise((resolve, reject) => {
    let done = false;
    const socket = net.createConnection({ path: socketPath });
    const finish = (err?: Error) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      socket.removeAllListeners('error');
      socket.on('error', () => undefined);
      if (err) {
        socket.destroy();
        reject(err);
      } else {
        resolve();
      }
    };
    const timer = setTimeout(() => finish(new BatonError('timeout', 'The session did not accept the message in time')), timeoutMs);
    timer.unref?.();
    socket.on('error', (e) => {
      const code = errorCode(e);
      if (code === 'ENOENT' || code === 'ECONNREFUSED') {
        finish(new BatonError('not_controllable', 'The session is not accepting messages (it may have ended)'));
      } else if (code === 'EACCES' || code === 'EPERM') {
        finish(new BatonError('not_controllable', 'Permission denied on the session inbox socket'));
      } else {
        finish(new BatonError('internal', `Could not message the session: ${errorMessage(e)}`));
      }
    });
    socket.on('connect', () => {
      socket.end(line, () => finish());
    });
  });
}
