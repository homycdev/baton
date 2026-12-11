/**
 * Reasoning effort and ultracode (Codex's "ultra" effort = multi-agent delegation) against the fake
 * app-server: the catalog from model/list (+ config), Session.effort / ultracode / capabilities,
 * setEffort idle vs mid-turn, plan mode, setUltracode on/off, start options and validation.
 */
import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import { BatonError, type Session } from '../../protocol.js';
import { startHarness, tick, waitFor, type FakeProcess, type Harness } from './helpers.js';

type Json = Record<string, unknown>;

const effort = (e: string): Json => ({ reasoningEffort: e, description: '' });
const SOL = { id: 'sol', model: 'gpt-sol', displayName: 'Sol', description: 'Frontier', hidden: false, isDefault: true, supportedReasoningEfforts: ['low', 'medium', 'high', 'xhigh', 'max', 'ultra'].map(effort), defaultReasoningEffort: 'medium' };
const LUNA = { id: 'luna', model: 'gpt-luna', displayName: 'Luna', description: '', hidden: false, isDefault: false, supportedReasoningEfforts: ['low', 'medium', 'high'].map(effort), defaultReasoningEffort: 'medium' };
// The model config.toml names, hidden from the picker: only model/list {includeHidden} describes it.
const CFG = { id: 'cfg', model: 'gpt-cfg', displayName: 'Cfg', description: '', hidden: true, isDefault: false, supportedReasoningEfforts: ['low', 'xhigh'].map(effort), defaultReasoningEffort: 'low' };

function code(e: unknown): string | undefined {
  return e instanceof BatonError ? e.code : (e as { code?: string }).code;
}

describe('codex adapter: effort and ultracode', () => {
  let h: Harness;
  let fake: FakeProcess;
  let sid = '';
  let tid = '';
  const session = (): Session | undefined => h.hub.getSession(sid);
  const settingsUpdates = (): Json[] => fake.calls('thread/settings/update').map((m) => m.params as Json).filter((p) => p.threadId === tid);
  const turnStarts = (): Json[] => fake.calls('turn/start').map((m) => m.params as Json).filter((p) => p.threadId === tid);
  const completeTurn = async (): Promise<void> => {
    const turnId = (h.adapter as unknown as { threads: Map<string, { activeTurnId?: string }> }).threads.get(tid)?.activeTurnId;
    assert.ok(turnId, 'a turn is running');
    fake.notify('turn/completed', { threadId: tid, turn: { id: turnId, items: [], itemsView: 'notLoaded', status: 'completed', error: null, startedAt: 1, completedAt: 2, durationMs: 1 } });
    await waitFor(() => session()?.status === 'idle', 3000, 'idle');
  };

  before(async () => {
    h = await startHarness({ threads: [], turns: {}, models: [SOL, LUNA, CFG], modelPageSize: 1, config: { model: 'gpt-cfg', model_reasoning_effort: 'xhigh' } });
    fake = await h.env.control.waitProcess(1, 'stdio');
    await waitFor(() => h.adapter.info().available && h.adapter.info().models.length === 3, 8000, 'catalog');
  });

  after(async () => {
    await h.dispose();
  });

  it('catalog: every model/list page with hidden models; efforts, default effort and ultracode', async () => {
    const calls = fake.calls('model/list').map((m) => m.params as Json);
    assert.ok(calls.every((p) => p.includeHidden === true));
    assert.deepEqual(calls.map((p) => p.cursor ?? null), [null, '1', '2'], 'all three pages');
    const info = h.adapter.info();
    assert.deepEqual(info.models.map((m) => [m.id, m.isDefault ?? false]), [['gpt-sol', false], ['gpt-luna', false], ['gpt-cfg', true]]);
    assert.deepEqual(info.efforts, ['low', 'medium', 'high', 'xhigh', 'max', 'ultra']);
    assert.equal(info.defaultEffort, 'xhigh', 'the configured effort');
    assert.equal(info.ultracode, true);
  });

  it('start with ultracode: the "ultra" effort on thread/start and the first turn; the asked effort is kept for later', async () => {
    const s = await h.adapter.start({ cwd: '/work/multi', prompt: 'Split the work', model: 'gpt-sol', effort: 'high', ultracode: true });
    sid = s.id;
    tid = s.nativeId;
    h.hub.subscribe(h.conn, sid);
    const start = (await fake.waitCall('thread/start')).params as Json;
    assert.deepEqual(start.config, { model_reasoning_effort: 'ultra' });
    assert.equal(start.model, 'gpt-sol');
    await waitFor(() => turnStarts().length === 1, 3000, 'turn/start');
    assert.equal(turnStarts()[0].effort, 'ultra');
    assert.equal(s.effort, 'ultra');
    assert.equal(s.ultracode, true);
    assert.equal(s.capabilities.setEffort, true);
    assert.equal(s.capabilities.ultracode, true);
    await waitFor(() => session()?.status === 'running', 3000, 'running');
  });

  it('mid-turn: ultracode off applies from the next turn (no settings update yet), then at turn end', async () => {
    await h.adapter.setUltracode(tid, false);
    await tick(100);
    assert.equal(settingsUpdates().length, 0, 'nothing sent while the turn runs');
    assert.equal(session()?.effort, 'high', 'back to the effort asked for at start');
    assert.equal(session()?.ultracode, false);
    await completeTurn();
    await waitFor(() => settingsUpdates().length === 1, 3000, 'settings at turn end');
    assert.equal(settingsUpdates()[0].effort, 'high');
    assert.equal(settingsUpdates()[0].collaborationMode, undefined);
    // The server's thread/settings/updated confirms it.
    await waitFor(() => session()?.effort === 'high', 3000, 'confirmed');
    // Nothing is left over for the next turn/start.
    await h.adapter.send(tid, 'next');
    await waitFor(() => turnStarts().length === 2, 3000, 'turn/start #2');
    assert.equal(turnStarts()[1].effort, undefined);
    await completeTurn();
  });

  it('idle: setEffort and setUltracode go out as thread/settings/update right away', async () => {
    const n0 = settingsUpdates().length;
    await h.adapter.setEffort(tid, 'max');
    await waitFor(() => settingsUpdates().length === n0 + 1, 3000, 'update #1');
    assert.deepEqual(settingsUpdates().at(-1), { threadId: tid, effort: 'max' });
    await waitFor(() => session()?.effort === 'max', 3000, 'max');
    await h.adapter.setUltracode(tid, true);
    await waitFor(() => settingsUpdates().length === n0 + 2, 3000, 'update #2');
    assert.deepEqual(settingsUpdates().at(-1), { threadId: tid, effort: 'ultra' });
    await waitFor(() => session()?.ultracode === true, 3000, 'ultracode on');
    await h.adapter.setUltracode(tid, true); // already on: nothing to do
    await h.adapter.setUltracode(tid, false);
    await waitFor(() => settingsUpdates().length === n0 + 3, 3000, 'update #3');
    assert.equal(settingsUpdates().at(-1)?.effort, 'max', 'the effort before ultracode');
    await waitFor(() => session()?.effort === 'max' && session()?.ultracode === false, 3000, 'off');
    await h.adapter.setUltracode(tid, false); // already off
    await tick(100);
    assert.equal(settingsUpdates().length, n0 + 3, 'the no-op calls sent nothing');
  });

  it('plan mode: the plan collaboration mode carries the effort too', async () => {
    const n0 = settingsUpdates().length;
    await h.adapter.setMode(tid, 'plan');
    await h.adapter.setEffort(tid, 'low');
    await waitFor(() => settingsUpdates().length === n0 + 2, 3000, 'mode + effort');
    const last = settingsUpdates().at(-1) as Json;
    assert.equal(last.effort, 'low');
    assert.deepEqual(last.collaborationMode, { mode: 'plan', settings: { model: 'gpt-sol', reasoning_effort: 'low', developer_instructions: null } });
    await h.adapter.setMode(tid, 'on-request');
  });

  it('an effort set elsewhere (terminal, another client) shows up through thread/settings/updated', async () => {
    fake.notify('thread/settings/updated', { threadId: tid, threadSettings: { cwd: '/work/multi', model: 'gpt-sol', effort: 'ultra', approvalPolicy: 'on-request', collaborationMode: { mode: 'default', settings: { model: 'gpt-sol', reasoning_effort: 'ultra', developer_instructions: null } } } });
    await waitFor(() => session()?.ultracode === true, 3000, 'ultracode from elsewhere');
    assert.equal(session()?.effort, 'ultra');
    // Switching it off goes back to the last other effort Baton saw.
    const n0 = settingsUpdates().length;
    await h.adapter.setUltracode(tid, false);
    await waitFor(() => settingsUpdates().length === n0 + 1, 3000, 'off');
    assert.equal(settingsUpdates().at(-1)?.effort, 'low');
  });

  it('validation: unknown efforts are bad requests; models without "ultra" cannot run ultracode', async () => {
    await assert.rejects(h.adapter.setEffort(tid, 'turbo'), (e: unknown) => code(e) === 'bad_request');
    await assert.rejects(h.adapter.setEffort(tid, '  '), (e: unknown) => code(e) === 'bad_request');
    // The default model (gpt-cfg, from config.toml) has no "ultra".
    const starts = fake.calls('thread/start').length;
    await assert.rejects(h.adapter.start({ cwd: '/work/x', prompt: 'p', ultracode: true }), (e: unknown) => code(e) === 'unsupported');
    await assert.rejects(h.adapter.start({ cwd: '/work/x', prompt: 'p', model: 'gpt-luna', effort: 'xhigh' }), (e: unknown) => code(e) === 'bad_request');
    await tick(100);
    assert.equal(fake.calls('thread/start').length, starts, 'nothing started');

    const luna = await h.adapter.start({ cwd: '/work/luna', prompt: 'hi', model: 'gpt-luna' });
    assert.equal(luna.capabilities.setEffort, true);
    assert.equal(luna.capabilities.ultracode, false);
    assert.equal(luna.ultracode, undefined);
    await assert.rejects(h.adapter.setUltracode(luna.nativeId, true), (e: unknown) => code(e) === 'unsupported');
    await assert.rejects(h.adapter.setEffort(luna.nativeId, 'ultra'), (e: unknown) => code(e) === 'bad_request');
    await assert.rejects(h.adapter.setEffort('019b9999-0000-7000-8000-000000000999', 'low'), (e: unknown) => code(e) === 'not_found');
  });

  it('start with effort "ultra" alone is ultracode too; a plain effort is just the effort', async () => {
    const u = await h.adapter.start({ cwd: '/work/u', prompt: 'go', model: 'gpt-sol', effort: 'ultra' });
    assert.equal(u.effort, 'ultra');
    assert.equal(u.ultracode, true);
    const p = await h.adapter.start({ cwd: '/work/p', prompt: 'go', model: 'gpt-sol', effort: 'medium' });
    assert.equal(p.effort, 'medium');
    assert.equal(p.ultracode, false);
    await waitFor(() => fake.calls('thread/start').some((m) => (m.params as Json).cwd === '/work/p'), 3000, 'thread/start');
    const call = fake.calls('thread/start').map((m) => m.params as Json).find((x) => x.cwd === '/work/p');
    assert.deepEqual(call?.config, { model_reasoning_effort: 'medium' });
  });

  it('an older server without model/list includeHidden: the visible catalog still loads', async () => {
    const old = await startHarness({ threads: [], models: [SOL, LUNA, CFG], rejectIncludeHidden: true });
    try {
      const f = await old.env.control.waitProcess(1, 'stdio');
      await waitFor(() => old.adapter.info().available && old.adapter.info().models.length > 0, 8000, 'catalog');
      const calls = f.calls('model/list').map((m) => m.params as Json);
      assert.equal(calls[0].includeHidden, true);
      assert.equal(calls[1].includeHidden, undefined, 'asked again without it');
      assert.deepEqual(old.adapter.info().models.map((m) => m.id), ['gpt-test', 'gpt-sol', 'gpt-luna'], 'config model first, hidden one left out');
      assert.equal(old.adapter.info().ultracode, true);
    } finally {
      await old.dispose();
    }
  });

  it('threads Baton does not run cannot change effort', async () => {
    await h.adapter.stop(tid);
    assert.equal(session()?.capabilities.setEffort, false);
    assert.equal(session()?.capabilities.ultracode, false);
    await assert.rejects(h.adapter.setEffort(tid, 'low'), (e: unknown) => code(e) === 'not_controllable');
    await assert.rejects(h.adapter.setUltracode(tid, true), (e: unknown) => code(e) === 'not_controllable');
  });
});
