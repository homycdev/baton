/**
 * Workflow / Agent cards: the script's meta block, the run folder's journal and agent transcripts,
 * Agent-tool sub-agents, and what may leave an agent's transcript. Synthetic fixtures only.
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, describe, it } from 'node:test';
import {
  ACTIVITY_MAX,
  JsonlTail,
  OrchestrationTracker,
  finishOrchestration,
  initialOrchestration,
  newRef,
  trimAgents,
  withNotification,
  withToolResult,
  type OrchRef,
} from '../../adapters/claude/orchestration.js';
import { workflowMeta } from '../../adapters/claude/workflow-meta.js';
import type { Orchestration, OrchestrationAgent, TranscriptItem } from '../../protocol.js';
import { assistantLine, atMs, journalLine, tempDir, userLine, workflowScript, type Ctx } from './helpers.js';

const t = tempDir('bto-');
after(t.cleanup);
let n = 0;

const SECRET = 'SYNTHETIC-AGENT-PROMPT-must-not-leave-the-computer';

function sessionDirFor(): { dir: string; ctx: Ctx } {
  const sid = `bbbbbbbb-0000-4000-8000-${String(++n).padStart(12, '0')}`;
  const dir = path.join(t.dir, `proj${n}`, sid);
  fs.mkdirSync(dir, { recursive: true });
  return { dir, ctx: { sessionId: sid, cwd: '/work/app' } };
}

function workflowCard(id: string, script: string, ts = atMs(0)): { item: TranscriptItem; ref: OrchRef } {
  const input = { script };
  const ref = newRef('workflow', id, input, ts);
  const item: TranscriptItem = {
    id,
    kind: 'tool',
    ts,
    tool: { name: 'Workflow', kind: 'workflow', title: 'Workflow', status: 'ok', orchestration: initialOrchestration('workflow', id, input, ts) },
  };
  return { item, ref };
}

function card(item: TranscriptItem): Orchestration {
  const o = item.tool?.orchestration;
  assert.ok(o, 'card');
  return o;
}

function withCard(item: TranscriptItem, o: Orchestration): TranscriptItem {
  return { ...item, tool: { ...item.tool!, orchestration: o } };
}

/** An agent transcript: its prompt (never shown), then the given assistant blocks. */
function agentTranscript(ctx: Ctx, file: string, blocks: Record<string, unknown>[], startSec: number, usage = { input_tokens: 1200, output_tokens: 300 }): void {
  const lines = [userLine({ ...ctx }, `ag-u-${startSec}`, SECRET, startSec, { isSidechain: true, agentId: 'x' })];
  blocks.forEach((b, i) => {
    const l = JSON.parse(assistantLine(ctx, `ag-a-${startSec}-${i}`, `msg_ag_${startSec}_${i}`, b, 0, startSec + 1 + i)) as Record<string, unknown>;
    l.isSidechain = true;
    (l.message as Record<string, unknown>).usage = usage;
    lines.push(JSON.stringify(l));
  });
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, lines.map((l) => `${l}\n`).join(''));
}

describe('workflow script meta', () => {
  it('reads name, description and phase titles from the literal', () => {
    assert.deepEqual(workflowMeta(workflowScript('audit', ['Scan', 'Report'])), {
      name: 'audit',
      description: 'A synthetic workflow',
      phases: ['Scan', 'Report'],
    });
    const fancy = `// leading comment
export const meta = {
  name: "deps \\"check\\"", /* inline */ description: \`multi
line\`,
  phases: [
    { title: 'Find \\u0041ll', detail: 'x' },
    'Bare title',
    { detail: 'no title' },
  ],
  extra: [1, 2.5, -3, 0x10, true, null, undefined],
};
export default async function main() {}`;
    assert.deepEqual(workflowMeta(fancy), { name: 'deps "check"', description: 'multi line', phases: ['Find All', 'Bare title'] });
  });

  it('never evaluates anything and gives up on non-literals', () => {
    const marker = path.join(t.dir, 'evaluated');
    const evil = `export const meta = { name: (() => { require('fs').writeFileSync(${JSON.stringify(marker)}, 'x') })(), phases: [] }`;
    assert.equal(workflowMeta(evil), undefined);
    assert.equal(fs.existsSync(marker), false);
    assert.equal(workflowMeta('export const meta = { name: someVariable, phases: [] }'), undefined);
    assert.equal(workflowMeta('export const meta = { name: `a${b}`, phases: [] }'), undefined);
    assert.equal(workflowMeta('const x = 1'), undefined);
    assert.equal(workflowMeta(42), undefined);
    assert.equal(workflowMeta('export const meta = { name: "unterminated'), undefined);
  });
});

describe('cards from the conversation', () => {
  it('follows a workflow launch, an error and a refusal', () => {
    const { item, ref } = workflowCard('toolu_w', workflowScript('audit', ['Scan', 'Report']));
    const o = card(item);
    assert.equal(o.name, 'audit');
    assert.deepEqual(o.phases, [
      { title: 'Scan', status: 'pending', done: 0, total: 0 },
      { title: 'Report', status: 'pending', done: 0, total: 0 },
    ]);
    const launched = withToolResult(o, ref, 'ok', { status: 'async_launched', taskId: 'wabc', runId: 'wf_1234abcd-567', workflowName: 'audit' }, atMs(1));
    assert.equal(launched.status, 'running', 'a launched workflow keeps running in the background');
    assert.equal(ref.runId, 'wf_1234abcd-567');
    const bad = newRef('workflow', 'toolu_w2', {}, atMs(0));
    withToolResult(o, bad, 'ok', { status: 'async_launched', runId: '../../etc' }, atMs(1));
    assert.equal(bad.runId, undefined, 'only well-formed run ids reach a path');
    assert.equal(withToolResult(o, { ...ref }, 'error', 'syntax error', atMs(1)).status, 'failed');
    assert.equal(withToolResult(o, { ...ref }, 'ok', { status: 'async_launched', error: 'Syntax check failed' }, atMs(1)).status, 'failed');
    assert.equal(withToolResult(o, { ...ref }, 'denied', undefined, atMs(1)).status, 'cancelled');
    const done = withNotification(launched, 'completed', atMs(30));
    assert.equal(done.status, 'completed');
    assert.equal(done.endedAt, atMs(30));
    assert.equal(withNotification(launched, 'killed', atMs(30)).status, 'cancelled');
    assert.equal(withNotification(launched, 'whatever', atMs(30)), launched);
  });

  it('follows one sub-agent of an Agent call', () => {
    const input = { description: 'Explore the repo', prompt: SECRET, subagent_type: 'Explore' };
    const ref = newRef('task', 'toolu_a', input, atMs(0));
    const o = initialOrchestration('task', 'toolu_a', input, atMs(0));
    assert.deepEqual(o, {
      name: 'Explore the repo',
      status: 'running',
      phases: [],
      agents: [{ id: 'toolu_a', label: 'Explore the repo', status: 'running', startedAt: atMs(0) }],
      agentsDone: 0,
      agentsTotal: 1,
      startedAt: atMs(0),
    });
    assert.ok(!JSON.stringify(o).includes(SECRET), 'the prompt is not on the card');
    const bg = withToolResult(o, ref, 'ok', { status: 'async_launched', agentId: 'a0123456789abcdef', description: 'Explore the repo', prompt: SECRET, outputFile: '/tmp/x' }, atMs(1));
    assert.equal(bg.status, 'running');
    assert.equal(ref.agentId, 'a0123456789abcdef');
    const fg = withToolResult(o, { ...ref }, 'ok', { status: 'completed', agentId: 'a1', totalTokens: 45210, totalDurationMs: 61000, totalToolUseCount: 12, content: [] }, atMs(60));
    assert.equal(fg.status, 'completed');
    assert.deepEqual(fg.agents[0], { id: 'toolu_a', label: 'Explore the repo', status: 'done', startedAt: atMs(0), endedAt: atMs(60), tokens: 45210 });
    assert.equal(fg.agentsDone, 1);
    assert.equal(withToolResult(o, { ...ref }, 'ok', 'a plain report from an older version', atMs(60)).status, 'completed');
    const stopped = finishOrchestration(o, 'cancelled', atMs(5));
    assert.equal(stopped.agents[0]?.status, 'failed');
  });
});

describe('workflow run folders', () => {
  it('reads agents, phases and counts from the journal and agent transcripts, a partial line at a time', async () => {
    const { dir, ctx } = sessionDirFor();
    const runId = 'wf_0a1b2c3d-4e5';
    const run = path.join(dir, 'subagents', 'workflows', runId);
    fs.mkdirSync(run, { recursive: true });
    const journal = path.join(run, 'journal.jsonl');
    const third = journalLine({ type: 'started', agentId: 'a3333333333333333', key: 'v1:c', label: 'Write the summary', phase: 'Report' });
    fs.writeFileSync(
      journal,
      [
        journalLine({ type: 'launched' }),
        journalLine({ type: 'started', agentId: 'a1111111111111111', key: 'v1:a', label: 'Scan the API', phase: 'Scan' }),
        journalLine({ type: 'started', agentId: 'a2222222222222222', key: 'v1:b', label: 'Scan the UI', phase: 'Scan' }),
        journalLine({ type: 'result', agentId: 'a1111111111111111', key: 'v1:a', result: { summary: SECRET }, sessionId: ctx.sessionId, toolsUsed: ['Bash'] }),
      ].join('\n') + `\n${third.slice(0, 25)}`,
    );
    agentTranscript(ctx, path.join(run, 'agent-a1111111111111111.jsonl'), [{ type: 'tool_use', id: 'toolu_s1', name: 'Bash', input: { command: 'npm test -- api' } }], 2);
    agentTranscript(ctx, path.join(run, 'agent-a2222222222222222.jsonl'), [{ type: 'text', text: `Checking every screen ${'very '.repeat(60)}carefully` }], 3, { input_tokens: 100, output_tokens: 50 });

    const { item, ref } = workflowCard('toolu_wf', workflowScript('audit', ['Scan', 'Report']));
    ref.runId = runId;
    const tracker = new OrchestrationTracker();
    assert.deepEqual(await tracker.refresh(dir, [ref]), ['toolu_wf']);
    let o = card(tracker.decorate(dir, item, { live: true }));
    assert.equal(o.status, 'running');
    assert.equal(o.agentsTotal, 2, 'the half-written line is not read yet');
    assert.equal(o.agentsDone, 1);
    assert.deepEqual(o.phases, [
      { title: 'Scan', status: 'running', done: 1, total: 2 },
      { title: 'Report', status: 'pending', done: 0, total: 0 },
    ]);
    const [api, ui] = o.agents as [OrchestrationAgent, OrchestrationAgent];
    assert.deepEqual(api, { id: 'a1111111111111111', label: 'Scan the API', status: 'done', phase: 'Scan', startedAt: atMs(2), endedAt: atMs(3), activity: 'npm test -- api', tokens: 1500 });
    assert.equal(ui.status, 'running');
    assert.equal(ui.endedAt, undefined);
    assert.ok((ui.activity ?? '').length <= ACTIVITY_MAX && ui.activity!.startsWith('Checking every screen'));
    assert.equal(ui.tokens, 150);

    // The rest of the line, the second agent's result and more of its transcript arrive.
    fs.appendFileSync(journal, `${third.slice(25)}\n${journalLine({ type: 'result', agentId: 'a2222222222222222', key: 'v1:b', result: null })}\n`);
    fs.appendFileSync(
      path.join(run, 'agent-a2222222222222222.jsonl'),
      `${assistantLine(ctx, 'ag-x', 'msg_ag_x', { type: 'tool_use', id: 'toolu_s2', name: 'Read', input: { file_path: '/work/app/ui.ts' } }, 0, 9)}\n`,
    );
    assert.deepEqual(await tracker.refresh(dir, [ref]), ['toolu_wf']);
    o = card(tracker.decorate(dir, item, { live: true }));
    assert.equal(o.agentsTotal, 3);
    assert.equal(o.agentsDone, 2);
    assert.deepEqual(o.phases.map((p) => [p.title, p.status, p.done, p.total]), [
      ['Scan', 'done', 2, 2],
      ['Report', 'running', 0, 1],
    ]);
    assert.equal(o.agents[1]?.activity, 'Read ui.ts');
    assert.equal(o.agents[2]?.label, 'Write the summary');
    assert.deepEqual(await tracker.refresh(dir, [ref]), [], 'nothing new, nothing changed');

    // The notification ends the run: the agent whose result the journal does not have yet ended with it, and the
    // run completed (as finishOrchestration has it).
    const ended = tracker.decorate(dir, withCard(item, withNotification(card(item), 'completed', atMs(40))), { live: true });
    o = card(ended);
    assert.equal(o.status, 'completed');
    assert.equal(o.endedAt, atMs(40));
    assert.equal(o.agents[2]?.status, 'done');
    assert.equal(o.agentsDone, 3);
    assert.deepEqual(o.phases.map((p) => p.status), ['done', 'done']);
    for (const a of o.agents) {
      for (const v of [a.startedAt, a.endedAt, a.tokens]) if (v !== undefined) assert.ok(Number.isSafeInteger(v), 'whole numbers only');
    }
    assert.ok(!JSON.stringify(ended).includes(SECRET), "no agent's prompt or result leaves its files");
    // Decorating an already decorated card changes nothing.
    assert.deepEqual(tracker.decorate(dir, ended, { live: true }), ended);
  });

  it('a completed run ends the agents its journal has not finished as done; a failed or stopped run as failed', async () => {
    const { dir } = sessionDirFor();
    const runId = 'wf_lagging0-001';
    const run = path.join(dir, 'subagents', 'workflows', runId);
    fs.mkdirSync(run, { recursive: true });
    fs.writeFileSync(
      path.join(run, 'journal.jsonl'),
      [
        journalLine({ type: 'launched' }),
        journalLine({ type: 'started', agentId: 'a5555555555555551', label: 'Draft', phase: 'Draft' }),
        journalLine({ type: 'result', agentId: 'a5555555555555551', result: {} }),
        // Its result line is written after the notification arrives.
        journalLine({ type: 'started', agentId: 'a5555555555555552', label: 'Synthesize', phase: 'Synthesize' }),
      ].join('\n') + '\n',
    );
    const { item, ref } = workflowCard('toolu_lag', workflowScript('report', ['Draft', 'Synthesize']));
    ref.runId = runId;
    const tracker = new OrchestrationTracker();
    await tracker.refresh(dir, [ref]);
    const ended = (status: string) => card(tracker.decorate(dir, withCard(item, withNotification(card(item), status, atMs(50))), { live: true }));
    const done = ended('completed');
    assert.equal(done.status, 'completed');
    assert.deepEqual(done.agents.map((a) => a.status), ['done', 'done']);
    assert.equal(done.agentsDone, 2);
    assert.deepEqual(ended('failed').agents.map((a) => a.status), ['done', 'failed']);
    assert.deepEqual(ended('killed').agents.map((a) => a.status), ['done', 'failed']);
  });

  it('ends an unfinished run of a session that no longer runs, once its files went quiet', async () => {
    const { dir } = sessionDirFor();
    const runId = 'wf_quiet000-001';
    const run = path.join(dir, 'subagents', 'workflows', runId);
    fs.mkdirSync(run, { recursive: true });
    fs.writeFileSync(path.join(run, 'journal.jsonl'), `${journalLine({ type: 'launched' })}\n${journalLine({ type: 'started', agentId: 'a4444444444444444', label: 'Only agent', phase: 'Scan' })}\n`);
    const old = new Date(atMs(0));
    fs.utimesSync(path.join(run, 'journal.jsonl'), old, old);
    const { item, ref } = workflowCard('toolu_q', workflowScript('quiet', ['Scan']));
    ref.runId = runId;
    const tracker = new OrchestrationTracker();
    await tracker.refresh(dir, [ref]);
    assert.equal(card(tracker.decorate(dir, item, { live: true })).status, 'running', 'its session still runs');
    const gone = card(tracker.decorate(dir, item, { live: false, now: atMs(3600) }));
    assert.equal(gone.status, 'cancelled');
    assert.equal(gone.agents[0]?.status, 'failed');
    assert.equal(card(tracker.decorate(dir, item, { live: false, now: atMs(30) })).status, 'running', 'recent activity: not yet');
    // A remote run lives in the cloud: never ended for that.
    const remote = { ...ref, id: 'toolu_r', remote: true };
    await tracker.refresh(dir, [remote]);
    assert.equal(card(tracker.decorate(dir, { ...item, id: 'toolu_r' }, { live: false, now: atMs(3600) })).status, 'running');
  });

  it('keeps at most 100 agents, the most recently active, newest first', () => {
    const agents: OrchestrationAgent[] = Array.from({ length: 130 }, (_, i) => ({
      id: `a${i}`,
      label: `agent ${i}`,
      status: i === 3 ? 'running' : 'done',
      startedAt: atMs(i),
      endedAt: atMs(i + 1),
    }));
    const kept = trimAgents(agents);
    assert.equal(kept.length, 100);
    assert.ok(kept.some((a) => a.id === 'a3'), 'a running agent is kept');
    assert.ok(!kept.some((a) => a.id === 'a10'), 'an old finished one is not');
    assert.equal(kept[0]?.id, 'a129');
    assert.deepEqual(trimAgents(agents.slice(0, 5)), agents.slice(0, 5), 'short lists keep their order');
  });

  it('reads only new complete lines of a file', async () => {
    const file = path.join(t.dir, 'tail.jsonl');
    fs.writeFileSync(file, '{"type":"launched"}\n{"type":"sta');
    const tail = new JsonlTail(file);
    assert.deepEqual((await tail.read())?.records, [{ type: 'launched' }]);
    assert.deepEqual((await tail.read())?.records, []);
    fs.appendFileSync(file, 'rted","agentId":"a1"}\n');
    assert.deepEqual((await tail.read())?.records, [{ type: 'started', agentId: 'a1' }]);
    fs.writeFileSync(file, '{"type":"launched"}\n'); // rewritten shorter: start over
    const again = await tail.read();
    assert.equal(again?.reset, true);
    assert.deepEqual(again?.records, [{ type: 'launched' }]);
    assert.equal(await new JsonlTail(path.join(t.dir, 'missing.jsonl')).read(), undefined);
  });
});

describe('Agent-tool sub-agents', () => {
  it('finds a running sub-agent by its description and reads its activity', async () => {
    const { dir, ctx } = sessionDirFor();
    const subagents = path.join(dir, 'subagents');
    fs.mkdirSync(subagents, { recursive: true });
    const meta = (id: string, description: string, extra: Record<string, unknown> = {}) =>
      fs.writeFileSync(path.join(subagents, `agent-${id}.meta.json`), JSON.stringify({ agentType: 'general-purpose', isBuiltIn: true, description, spawnDepth: 1, ...extra }));
    meta('a5555555555555555', 'Explore the repo');
    meta('a6666666666666666', 'Explore the repo');
    meta('a7777777777777777', 'Something else');
    meta('a8888888888888888', 'Explore the repo', { agentType: 'workflow-subagent', inWorkflowRun: true });
    agentTranscript(ctx, path.join(subagents, 'agent-a5555555555555555.jsonl'), [{ type: 'tool_use', id: 't1', name: 'Grep', input: { pattern: 'TODO' } }], 1);
    agentTranscript(ctx, path.join(subagents, 'agent-a6666666666666666.jsonl'), [{ type: 'tool_use', id: 't2', name: 'Glob', input: { pattern: '**/*.ts' } }], 1);

    const input = { description: 'Explore the repo', prompt: SECRET };
    const one = newRef('task', 'toolu_t1', input, Date.now() - 1000);
    const two = newRef('task', 'toolu_t2', input, Date.now() - 1000);
    const tracker = new OrchestrationTracker();
    assert.deepEqual((await tracker.refresh(dir, [one, two])).sort(), ['toolu_t1', 'toolu_t2']);
    const itemOf = (id: string): TranscriptItem => ({
      id,
      kind: 'tool',
      ts: one.startedAt,
      tool: { name: 'Agent', kind: 'task', title: 'Agent: Explore the repo', status: 'running', orchestration: initialOrchestration('task', id, input, one.startedAt) },
    });
    const a1 = card(tracker.decorate(dir, itemOf('toolu_t1'), { live: true })).agents[0]!;
    const a2 = card(tracker.decorate(dir, itemOf('toolu_t2'), { live: true })).agents[0]!;
    assert.deepEqual(new Set([a1.activity, a2.activity]), new Set(['Search "TODO"', 'Find **/*.ts']), 'parallel calls read different transcripts');
    assert.equal(a1.tokens, 1500);
    assert.equal(a1.startedAt, one.startedAt, 'the call time stays the start');
    assert.ok(!JSON.stringify(tracker.decorate(dir, itemOf('toolu_t1'), { live: true })).includes(SECRET));
  });

  it('follows the sub-agent the result names', async () => {
    const { dir, ctx } = sessionDirFor();
    const subagents = path.join(dir, 'subagents');
    agentTranscript(ctx, path.join(subagents, 'agent-a9999999999999999.jsonl'), [{ type: 'text', text: 'Background research going well' }], 4);
    const input = { description: 'Research in the background', run_in_background: true };
    const ref = newRef('task', 'toolu_bg', input, atMs(0));
    let o = initialOrchestration('task', 'toolu_bg', input, atMs(0));
    o = withToolResult(o, ref, 'ok', { status: 'async_launched', agentId: 'a9999999999999999', outputFile: '/tmp/out' }, atMs(1));
    const item: TranscriptItem = { id: 'toolu_bg', kind: 'tool', ts: atMs(0), tool: { name: 'Agent', kind: 'task', title: 'Agent', status: 'ok', orchestration: o } };
    const tracker = new OrchestrationTracker();
    await tracker.refresh(dir, [ref]);
    let decorated = card(tracker.decorate(dir, item, { live: true }));
    assert.equal(decorated.status, 'running');
    assert.equal(decorated.agents[0]?.activity, 'Background research going well');
    // Its notification arrives: done, and its end time comes from its transcript.
    decorated = card(tracker.decorate(dir, withCard(item, withNotification(o, 'completed', atMs(20))), { live: true }));
    assert.equal(decorated.status, 'completed');
    assert.equal(decorated.agents[0]?.status, 'done');
    assert.equal(decorated.agents[0]?.endedAt, atMs(20));
  });

  it('only reads what still changes', async () => {
    const { dir } = sessionDirFor();
    const tracker = new OrchestrationTracker();
    const { item, ref } = workflowCard('toolu_n', workflowScript('n', ['A']));
    assert.equal(tracker.needsRefresh(dir, ref, card(item)), true, 'running');
    const done = withNotification(card(item), 'completed', Date.now() - 10 * 60_000);
    assert.equal(tracker.needsRefresh(dir, ref, done), true, 'never read');
    await tracker.refresh(dir, [ref]);
    assert.equal(tracker.needsRefresh(dir, ref, done), false, 'finished long ago and read');
    assert.equal(tracker.needsRefresh(dir, ref, withNotification(card(item), 'completed', Date.now())), true, 'just finished: read once more');
  });
});
