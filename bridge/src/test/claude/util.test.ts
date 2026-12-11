import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { toolResultInfo } from '../../adapters/claude/tools.js';
import { stripAnsi } from '../../adapters/claude/util.js';

describe('stripAnsi', () => {
  it('removes colour and title sequences', () => {
    assert.equal(stripAnsi('a\u001b[31mred\u001b[0m b\u001b]0;title\u0007c\u001b]8;;http://x\u001b\\d'), 'ared bcd');
  });

  it('is linear on unterminated OSC sequences (agent-controlled output)', () => {
    const hostile = '\u001b]'.repeat(100_000);
    const started = Date.now();
    stripAnsi(hostile);
    toolResultInfo('Bash', { command: 'x' }, { content: hostile }, { stdout: hostile, stderr: '' });
    assert.ok(Date.now() - started < 500, `took ${Date.now() - started} ms`);
  });
});
