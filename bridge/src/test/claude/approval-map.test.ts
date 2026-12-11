import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, describe, it } from 'node:test';
import type { PermissionUpdate } from '@anthropic-ai/claude-agent-sdk';
import {
  answersFor,
  buildApprovalRequest,
  describeSuggestions,
  hookDecision,
  isSecretPath,
  managedResult,
  questionsFrom,
  sanitizeSuggestions,
} from '../../adapters/claude/approval-map.js';
import { tempDir } from './helpers.js';

const SESSION = 'claude:eeeeeeee-0000-4000-8000-000000000005';
const rule = (destination: string, content = 'npm test:*'): PermissionUpdate =>
  ({ type: 'addRules', rules: [{ toolName: 'Bash', ruleContent: content }], behavior: 'allow', destination }) as PermissionUpdate;

describe('approval requests', () => {
  const t = tempDir();
  after(t.cleanup);

  it('commands carry the full command, the reason and a risk', async () => {
    const r = await buildApprovalRequest({
      sessionId: SESSION,
      toolName: 'Bash',
      input: { command: 'rm -rf node_modules && npm ci', description: 'Reinstall dependencies' },
      cwd: t.dir,
      suggestions: [rule('localSettings', 'npm ci:*')],
      source: 'managed',
      decisionReason: 'Not in the allow list',
    });
    assert.equal(r.kind, 'command');
    assert.equal(r.title, 'Run command');
    assert.equal(r.summary, 'rm -rf node_modules && npm ci');
    assert.equal(r.detail, 'rm -rf node_modules && npm ci');
    assert.equal(r.reason, 'Reinstall dependencies — Not in the allow list');
    assert.ok(['low', 'medium', 'high'].includes(r.risk));
    assert.deepEqual(r.decisions, ['allow', 'allowAlways', 'deny']);
    assert.equal(r.alwaysLabel, 'Always allow Bash(npm ci:*) in this project');
  });

  it('offers "always" only when Claude Code offers suggestions', async () => {
    const none = await buildApprovalRequest({ sessionId: SESSION, toolName: 'Bash', input: { command: 'ls' }, suggestions: [], source: 'hook' });
    assert.deepEqual(none.decisions, ['allow', 'deny']);
    assert.equal(none.alwaysLabel, undefined);
    const suppressed = await buildApprovalRequest({ sessionId: SESSION, toolName: 'Bash', input: { command: 'ls' }, suggestions: [rule('session')], suppressAlways: true, source: 'managed' });
    assert.deepEqual(suppressed.decisions, ['allow', 'deny']);
  });

  it('edits show a diff; writes diff against the file on disk', async () => {
    const edit = await buildApprovalRequest({
      sessionId: SESSION,
      toolName: 'Edit',
      input: { file_path: path.join(t.dir, 'src', 'a.ts'), old_string: 'let x = 1;', new_string: 'let x = 2;' },
      cwd: t.dir,
      suggestions: [],
      source: 'managed',
    });
    assert.equal(edit.kind, 'edit');
    assert.equal(edit.summary, 'src/a.ts');
    assert.match(edit.diff ?? '', /-let x = 1;\n\+let x = 2;/);

    const file = path.join(t.dir, 'notes.md');
    fs.writeFileSync(file, 'line one\nline two\n');
    const write = await buildApprovalRequest({ sessionId: SESSION, toolName: 'Write', input: { file_path: file, content: 'line one\nline 2\n' }, cwd: t.dir, suggestions: [], source: 'hook' });
    assert.equal(write.title, 'Write file');
    assert.match(write.diff ?? '', /^--- a\/notes\.md\n\+\+\+ b\/notes\.md\n@@ -1,2 \+1,2 @@\n line one\n-line two\n\+line 2\n$/);

    const created = await buildApprovalRequest({ sessionId: SESSION, toolName: 'Write', input: { file_path: path.join(t.dir, 'new.txt'), content: 'hi\n' }, cwd: t.dir, suggestions: [], source: 'hook' });
    assert.match(created.diff ?? '', /^--- \/dev\/null/);

    // The current content of secret-looking files is never read into a phone diff.
    const secret = path.join(t.dir, '.env');
    fs.writeFileSync(secret, 'TOKEN=old-value\n');
    const env = await buildApprovalRequest({ sessionId: SESSION, toolName: 'Write', input: { file_path: secret, content: 'TOKEN=new-value\n' }, cwd: t.dir, suggestions: [], source: 'hook' });
    assert.ok(!(env.diff ?? '').includes('old-value'));
    assert.match(env.diff ?? '', /\+TOKEN=new-value/);
  });

  it('recognises secret-looking paths', () => {
    for (const p of ['/p/.env', '/p/.env.local', '/h/.ssh/config', '/h/.aws/credentials', '/p/server.key', '/p/cert.pem', '/h/.codex/auth.json', '/h/.claude/.credentials.json', '/h/.ssh/id_ed25519.pub']) {
      assert.equal(isSecretPath(p), true, p);
    }
    for (const p of ['/p/src/env.ts', '/p/README.md', '/p/keys.ts', '/p/environment.yml']) assert.equal(isSecretPath(p), false, p);
  });

  it('questions get stable ids; plans get the plan text and the auto-edit option', async () => {
    const q = await buildApprovalRequest({
      sessionId: SESSION,
      toolName: 'AskUserQuestion',
      input: { questions: [{ question: 'Ship it?', header: 'Ship', multiSelect: false, options: [{ label: 'Yes' }, { label: 'No', description: 'Wait' }] }] },
      suggestions: [],
      source: 'managed',
    });
    assert.equal(q.kind, 'question');
    assert.equal(q.summary, 'Ship it?');
    assert.deepEqual(q.questions, [{ id: 'q0', question: 'Ship it?', header: 'Ship', multiSelect: false, options: [{ label: 'Yes' }, { label: 'No', description: 'Wait' }] }]);

    const p = await buildApprovalRequest({ sessionId: SESSION, toolName: 'ExitPlanMode', input: { plan: '## Plan\nAdd caching' }, suggestions: [], source: 'managed' });
    assert.equal(p.kind, 'plan');
    assert.equal(p.detail, '## Plan\nAdd caching');
    assert.equal(p.summary, 'Plan');
    assert.deepEqual(p.decisions, ['allow', 'allowAlways', 'deny']);
  });

  it('other tools name the tool (MCP by server)', async () => {
    const r = await buildApprovalRequest({ sessionId: SESSION, toolName: 'mcp__linear__create_issue', input: { title: 'Bug' }, suggestions: [], source: 'hook' });
    assert.equal(r.kind, 'tool');
    assert.equal(r.title, 'Use linear: create_issue');
    assert.match(r.detail ?? '', /"title": "Bug"/);
  });
});

describe('suggestion labels', () => {
  it('describes rules, modes and directories by destination', () => {
    assert.equal(describeSuggestions([rule('userSettings')]), 'Always allow Bash(npm test:*) everywhere');
    assert.equal(describeSuggestions([rule('session')]), 'Always allow Bash(npm test:*) for this session');
    assert.equal(describeSuggestions([{ type: 'setMode', mode: 'acceptEdits', destination: 'session' }]), 'Switch to Auto-edit for this session');
    assert.equal(describeSuggestions([{ type: 'addDirectories', directories: ['/srv/data'], destination: 'session' }]), 'Allow access to /srv/data for this session');
    assert.equal(describeSuggestions([]), undefined);
  });

  it('drops malformed suggestions from hook payloads', () => {
    assert.deepEqual(sanitizeSuggestions([{ type: 'addRules' }, 'x', null, rule('localSettings')]), [rule('localSettings')]);
    assert.deepEqual(sanitizeSuggestions('nope'), []);
  });
});

describe('decision mapping', () => {
  const input = { command: 'npm test' };

  it('managed: allow, always, deny, cancel', () => {
    assert.deepEqual(managedResult('command', { decision: 'allow' }, input, [rule('localSettings')]), { behavior: 'allow', updatedInput: input, decisionClassification: 'user_temporary' });
    assert.deepEqual(managedResult('command', { decision: 'allowAlways' }, input, [rule('localSettings')]), {
      behavior: 'allow',
      updatedInput: input,
      updatedPermissions: [rule('localSettings')],
      decisionClassification: 'user_permanent',
    });
    assert.deepEqual(managedResult('command', { decision: 'deny', message: '  use pnpm  ' }, input, []), { behavior: 'deny', message: 'use pnpm', decisionClassification: 'user_reject' });
    assert.equal(managedResult('command', { decision: 'timeout' }, input, []).behavior, 'deny');
    assert.equal(managedResult('command', { decision: 'cancelled' }, input, []).behavior, 'deny');
  });

  it('managed: questions answer by question text; no answer is a dismissal', () => {
    const qInput = { questions: [{ question: 'Color?', multiSelect: true, options: [{ label: 'Red' }, { label: 'Blue' }] }] };
    assert.deepEqual(questionsFrom(qInput).map((q) => q.id), ['q0']);
    assert.deepEqual(answersFor(qInput, { q0: 'Red, Blue' }), { 'Color?': 'Red, Blue' });
    assert.deepEqual(managedResult('question', { decision: 'allow', answers: { q0: 'Red, Blue' } }, qInput, []), {
      behavior: 'allow',
      updatedInput: { ...qInput, answers: { 'Color?': 'Red, Blue' } },
      decisionClassification: 'user_temporary',
    });
    assert.equal(managedResult('question', { decision: 'allow', answers: {} }, qInput, []).behavior, 'deny');
  });

  it('managed: plan approval can switch to auto-edit; rejection carries feedback', () => {
    const plan = { plan: 'do it' };
    assert.deepEqual(managedResult('plan', { decision: 'allowAlways' }, plan, []), {
      behavior: 'allow',
      updatedInput: plan,
      updatedPermissions: [{ type: 'setMode', mode: 'acceptEdits', destination: 'session' }],
      decisionClassification: 'user_temporary',
    });
    const denied = managedResult('plan', { decision: 'deny', message: 'smaller steps' }, plan, []);
    assert.equal(denied.behavior, 'deny');
    assert.match(denied.behavior === 'deny' ? denied.message : '', /smaller steps/);
  });

  it('hook: ordinary tools never rewrite input; cancel means no decision', () => {
    assert.deepEqual(hookDecision('command', { decision: 'allow' }, input, []), { hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: { behavior: 'allow' } } });
    assert.equal(hookDecision('command', { decision: 'cancelled' }, input, []), null);
    assert.equal(hookDecision('command', { decision: 'timeout' }, input, []), null);
    assert.deepEqual(hookDecision('plan', { decision: 'allow' }, { plan: 'p' }, []), {
      hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: { behavior: 'allow', updatedInput: { plan: 'p' } } },
    });
  });
});
