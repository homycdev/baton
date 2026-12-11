/**
 * Streaming input for one managed `query()` (research A.3): an async iterable of user messages
 * that stays open until closed, so the SDK keeps the session alive between turns.
 */
import { randomUUID } from 'node:crypto';
import type { SDKUserMessage } from '@anthropic-ai/claude-agent-sdk';

type Content = SDKUserMessage['message']['content'];

export class InputQueue implements AsyncIterable<SDKUserMessage> {
  private buf: SDKUserMessage[] = [];
  private wake: (() => void) | null = null;
  private closed = false;

  get isClosed(): boolean {
    return this.closed;
  }

  /** Queue a user message; returns its uuid (match it against result.user_message_uuids). */
  push(content: Content, opts: { uuid?: string; priority?: 'now' | 'next' | 'later' } = {}): string {
    if (this.closed) throw new Error('input closed');
    const uuid = opts.uuid ?? randomUUID();
    this.buf.push({
      type: 'user',
      message: { role: 'user', content },
      parent_tool_use_id: null,
      uuid: uuid as SDKUserMessage['uuid'],
      ...(opts.priority ? { priority: opts.priority } : {}),
    });
    this.notify();
    return uuid;
  }

  close(): void {
    this.closed = true;
    this.notify();
  }

  private notify(): void {
    const w = this.wake;
    this.wake = null;
    w?.();
  }

  async *[Symbol.asyncIterator](): AsyncIterator<SDKUserMessage> {
    for (;;) {
      const next = this.buf.shift();
      if (next) {
        yield next;
        continue;
      }
      if (this.closed) return;
      await new Promise<void>((resolve) => (this.wake = resolve));
    }
  }
}
