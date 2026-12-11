import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { afterEach, beforeEach, describe, it } from 'node:test';
import { Hub } from '../../hub.js';
import { checkGroup, cleanLabel, META_FORGET_AFTER_MS, SessionMetaStore } from '../../session-meta.js';
import { FakeAdapter, makeSession, tempDir } from './helpers.js';

const asRoot = typeof process.getuid === 'function' && process.getuid() === 0;
const GROUP = { id: '3f2a9c1e-4b5d-4c6e-8f70-1a2b3c4d5e6f', label: 'Fix the login flow', index: 1, size: 3 };
const WT = { path: '/home/u/.baton/worktrees/app-3f2a9c1e-1', branch: 'baton/3f2a9c1e-1', baseBranch: 'main', repoPath: '/home/u/app' };
const DAY = 24 * 60 * 60 * 1000;

describe('session meta store', () => {
  let dir: string;
  let cleanup: () => void;
  let file: string;

  beforeEach(() => {
    ({ dir, cleanup } = tempDir());
    file = path.join(dir, 'session-meta.json');
  });
  afterEach(() => cleanup());

  it('persists group and worktree per session (0600, atomic, no temp files)', () => {
    const store = SessionMetaStore.load(file);
    assert.equal(store.size, 0);
    assert.equal(fs.existsSync(file), false, 'nothing written until there is something to keep');
    store.set('claude:s1', { group: GROUP, worktree: WT });
    store.set('codex:t1', { group: { ...GROUP, index: 2 } });
    assert.equal(fs.statSync(file).mode & 0o777, 0o600);
    assert.deepEqual(fs.readdirSync(dir), ['session-meta.json']);
    const again = SessionMetaStore.load(file);
    assert.deepEqual(again.get('claude:s1'), { group: GROUP, worktree: WT });
    assert.deepEqual(again.get('codex:t1'), { group: { ...GROUP, index: 2 } });
    assert.equal(again.get('claude:nope'), undefined);
  });

  it('hands out copies', () => {
    const store = new SessionMetaStore();
    store.set('claude:s1', { group: GROUP, worktree: WT });
    store.get('claude:s1')!.group!.index = 99;
    assert.equal(store.get('claude:s1')!.group!.index, 1);
  });

  it('an empty record forgets the session; move hands the record to a fork', () => {
    const store = SessionMetaStore.load(file);
    store.set('claude:s1', { group: GROUP, worktree: WT });
    assert.equal(store.move('claude:s1', 'claude:s2'), true);
    assert.equal(store.get('claude:s1'), undefined);
    assert.deepEqual(store.get('claude:s2')?.worktree, WT);
    assert.equal(store.move('claude:missing', 'claude:s3'), false);
    store.set('claude:s2', {});
    assert.equal(store.has('claude:s2'), false);
    assert.equal(SessionMetaStore.load(file).size, 0);
  });

  it('refuses invalid records instead of storing them', () => {
    const store = new SessionMetaStore();
    assert.throws(() => store.set('claude:s1', { group: { ...GROUP, index: 3 } }), /index/);
    assert.throws(() => store.set('claude:s1', { worktree: { ...WT, branch: 'main' } }), /worktree/);
    assert.throws(() => store.set('weird', { group: GROUP }), /session id/);
    assert.equal(store.size, 0);
  });

  it('ignores malformed records and unknown fields when loading', () => {
    fs.writeFileSync(
      file,
      JSON.stringify({
        version: 1,
        future: true,
        sessions: {
          'claude:ok': { group: GROUP, createdAt: 1.5, lastSeen: 2.5, extra: 'x' },
          'claude:fraction': { group: { ...GROUP, index: 0.5 } },
          'claude:branch': { worktree: { ...WT, branch: 'main' } },
          'claude:relative': { worktree: { ...WT, path: 'worktrees/x' } },
          'nonsense': { group: GROUP },
          'codex:empty': {},
          'codex:wt': { worktree: { ...WT, baseBranch: 7 } },
        },
      }),
    );
    fs.chmodSync(file, 0o644);
    const store = SessionMetaStore.load(file);
    assert.deepEqual(store.ids().sort(), ['claude:ok', 'codex:wt']);
    assert.deepEqual(store.get('codex:wt')?.worktree, { path: WT.path, branch: WT.branch, repoPath: WT.repoPath });
    assert.equal(fs.statSync(file).mode & 0o777, 0o600, 'permissions are tightened');
  });

  it('moves a corrupt file aside instead of failing the bridge', () => {
    fs.writeFileSync(file, '{"version":1,"sessions":{');
    const store = SessionMetaStore.load(file);
    assert.equal(store.size, 0);
    const names = fs.readdirSync(dir);
    assert.ok(names.some((n) => n.startsWith('session-meta.json.corrupt-')), names.join(','));
    store.set('claude:s1', { group: GROUP });
    assert.equal(SessionMetaStore.load(file).size, 1);
  });

  it('keeps records in memory when the file cannot be written, and saves them later', { skip: asRoot }, () => {
    const store = SessionMetaStore.load(file);
    fs.chmodSync(dir, 0o500);
    try {
      store.set('claude:s1', { group: GROUP });
      assert.deepEqual(store.get('claude:s1')?.group, GROUP, 'still counts for this run');
    } finally {
      fs.chmodSync(dir, 0o700);
    }
    assert.equal(fs.existsSync(file), false);
    store.prune({ isListed: () => true, exists: () => false });
    assert.equal(SessionMetaStore.load(file).size, 1, 'the next prune retried the write');
  });

  it('forgets sessions gone for 30 days, except those whose worktree is still on disk', () => {
    const store = SessionMetaStore.load(file);
    const t0 = 1_800_000_000_000;
    store.set('claude:listed', { group: GROUP }, t0);
    store.set('claude:recent', { group: GROUP }, t0 + META_FORGET_AFTER_MS - DAY);
    store.set('claude:gone', { group: GROUP }, t0);
    store.set('claude:gone-wt-on-disk', { group: GROUP, worktree: WT }, t0);
    store.set('claude:gone-wt-removed', { group: GROUP, worktree: { ...WT, path: '/nowhere/x-1' } }, t0);
    const now = t0 + META_FORGET_AFTER_MS + DAY;
    const dropped = store.prune({ isListed: (id) => id === 'claude:listed', exists: (p) => p === WT.path, now });
    assert.equal(dropped, 2);
    assert.deepEqual(store.ids().sort(), ['claude:gone-wt-on-disk', 'claude:listed', 'claude:recent']);
    // The listed session was seen now: it survives another 30 days without being listed. The others go,
    // the one with a worktree as soon as that is no longer on disk.
    assert.equal(store.prune({ isListed: () => false, exists: () => false, now: now + META_FORGET_AFTER_MS - DAY }), 2);
    assert.deepEqual(store.ids().sort(), ['claude:listed']);
    assert.deepEqual(SessionMetaStore.load(file).ids(), ['claude:listed']);
  });
});

describe('group validation', () => {
  it('accepts phone-made groups and explains what is wrong otherwise', () => {
    assert.deepEqual(checkGroup(GROUP), GROUP);
    assert.deepEqual(checkGroup({ id: 'abc', index: 0, size: 1 }), { id: 'abc', index: 0, size: 1 });
    assert.match(String(checkGroup(null)), /object/);
    assert.match(String(checkGroup({ ...GROUP, id: '../../etc' })), /group\.id/);
    assert.match(String(checkGroup({ ...GROUP, id: '' })), /group\.id/);
    assert.match(String(checkGroup({ ...GROUP, index: 3 })), /group\.index/);
    assert.match(String(checkGroup({ ...GROUP, index: -1 })), /group\.index/);
    assert.match(String(checkGroup({ ...GROUP, index: 0.5 })), /group\.index/);
    assert.match(String(checkGroup({ ...GROUP, size: 0 })), /group\.size/);
    assert.match(String(checkGroup({ ...GROUP, size: 1000 })), /group\.size/);
    assert.match(String(checkGroup({ ...GROUP, label: 5 })), /group\.label/);
  });

  it('makes labels one short line', () => {
    assert.equal(cleanLabel('  Fix\nthe\tlogin   flow '), 'Fix the login flow');
    assert.equal(cleanLabel('\u202eevil'), 'evil');
    assert.equal(cleanLabel('   '), undefined);
    const long = cleanLabel('🦊'.repeat(70))!;
    assert.equal(Array.from(long).length, 60);
    assert.ok(!/[\ud800-\udbff]$/.test(long), 'no half emoji');
    assert.equal(checkGroup({ ...GROUP, label: '' }).hasOwnProperty('label'), false);
  });
});

describe('hub decoration', () => {
  const settle = () => new Promise((r) => setImmediate(r));

  it('every session the hub hands out carries its group, worktree and discard capability', async () => {
    const hub = new Hub();
    const events: { event: string; data: unknown }[] = [];
    hub.attach({ id: 'c', subscriptions: new Set(), sendEvent: (event, data) => events.push({ event, data: JSON.parse(JSON.stringify(data)) }) });
    hub.registerAdapter(new FakeAdapter('claude', []));
    hub.upsertSession(makeSession('claude', 's1', { cwd: WT.path, projectName: 'app-3f2a9c1e-1' }));
    hub.upsertSession(makeSession('claude', 's2', { group: GROUP, worktree: WT, capabilities: { ...makeSession('claude', 'x').capabilities, discardWorktree: true } }));
    await settle();
    events.length = 0;

    hub.setSessionMeta('claude:s1', { group: GROUP, worktree: WT });
    await settle();
    const s1 = hub.getSession('claude:s1')!;
    assert.deepEqual(s1.group, GROUP);
    assert.deepEqual(s1.worktree, WT);
    assert.equal(s1.capabilities.discardWorktree, true);
    assert.equal(s1.projectName, 'app', 'the repository name, not the checkout folder name');
    const updated = events.find((e) => e.event === 'session.updated')?.data as { session: { id: string; group?: unknown } };
    assert.equal(updated.session.id, 'claude:s1');
    assert.deepEqual(updated.session.group, GROUP);

    // Adapters cannot invent fan-out fields: only the core's records count.
    const s2 = hub.getSession('claude:s2')!;
    assert.equal(s2.group, undefined);
    assert.equal(s2.worktree, undefined);
    assert.equal('discardWorktree' in s2.capabilities, false);
    assert.equal(hub.listSessions().find((s) => s.id === 'claude:s1')?.worktree?.branch, WT.branch);

    // A run open elsewhere (observed) cannot be stopped from here, so its worktree cannot go.
    hub.upsertSession(makeSession('claude', 's1', { cwd: WT.path, control: 'observed', status: 'idle', capabilities: { ...s1.capabilities, stop: false, interrupt: false, send: false } }));
    assert.equal(hub.getSession('claude:s1')!.capabilities.discardWorktree, false);
    hub.upsertSession(makeSession('claude', 's1', { cwd: WT.path, control: 'history', status: 'ended', capabilities: { ...s1.capabilities, stop: false, interrupt: false } }));
    assert.equal(hub.getSession('claude:s1')!.capabilities.discardWorktree, true);

    // Forgetting the worktree keeps the group.
    hub.setSessionMeta('claude:s1', { group: GROUP });
    const after = hub.getSession('claude:s1')!;
    assert.equal(after.worktree, undefined);
    assert.equal('discardWorktree' in after.capabilities, false);
    assert.deepEqual(after.group, GROUP);
  });

  it('a persistent store attached later re-publishes the sessions it knows', async () => {
    const { dir, cleanup } = tempDir();
    try {
      const file = path.join(dir, 'm.json');
      const seed = SessionMetaStore.load(file);
      seed.set('claude:s1', { group: GROUP });
      const hub = new Hub();
      const events: string[] = [];
      hub.attach({ id: 'c', subscriptions: new Set(), sendEvent: (event, data) => events.push(`${event}:${JSON.stringify(data)}`) });
      hub.upsertSession(makeSession('claude', 's1'));
      await settle();
      assert.equal(hub.getSession('claude:s1')!.group, undefined);
      hub.useMetaStore(SessionMetaStore.load(file));
      await settle();
      assert.deepEqual(hub.getSession('claude:s1')!.group, GROUP);
      assert.ok(events.at(-1)?.includes('"group"'), 'a session.updated with the group went out');
      hub.moveSessionMeta('claude:s1', 'claude:s9');
      assert.equal(hub.getSession('claude:s1')!.group, undefined);
      assert.deepEqual(SessionMetaStore.load(file).get('claude:s9')?.group, GROUP);
    } finally {
      cleanup();
    }
  });
});

describe('session meta store: workspace trust of worktrees', () => {
  it('maps a folder inside a recorded worktree to the same folder in its repository', () => {
    const store = new SessionMetaStore();
    store.set('claude:a', {
      group: { id: 'g1', index: 0, size: 2 },
      worktree: { path: '/home/u/.baton/worktrees/shop-g1-0', branch: 'baton/g1-0', repoPath: '/home/u/code/shop' },
    });
    assert.equal(store.trustRootFor('/home/u/.baton/worktrees/shop-g1-0'), '/home/u/code/shop');
    assert.equal(store.trustRootFor('/home/u/.baton/worktrees/shop-g1-0/web/src'), '/home/u/code/shop/web/src');
    // Siblings, prefixes and unrelated folders are not mapped.
    assert.equal(store.trustRootFor('/home/u/.baton/worktrees/shop-g1-01'), undefined);
    assert.equal(store.trustRootFor('/home/u/.baton/worktrees'), undefined);
    assert.equal(store.trustRootFor('/home/u/code/other'), undefined);
  });
});

describe('session meta store: copies, discarded worktrees and checkouts being set up', () => {
  const FORMER = { path: WT.path, repoPath: WT.repoPath };

  it('a copy is part of the run in the same checkout; a discarded one keeps where it was, across restarts', () => {
    const { dir, cleanup } = tempDir();
    try {
      const file = path.join(dir, 'm.json');
      const store = SessionMetaStore.load(file);
      store.set('claude:run', { group: GROUP, worktree: WT });
      assert.equal(store.copy('claude:run', 'claude:copy'), true);
      assert.deepEqual(store.get('claude:copy'), { group: GROUP, worktree: WT });
      assert.deepEqual(store.get('claude:run'), { group: GROUP, worktree: WT });
      assert.deepEqual(store.worktreeHolders().map(([id]) => id).sort(), ['claude:copy', 'claude:run']);
      assert.equal(store.copy('claude:missing', 'claude:x'), false);
      store.set('claude:run', { group: GROUP, formerWorktree: FORMER });
      store.set('codex:solo', { formerWorktree: { ...FORMER, path: '/home/u/.baton/worktrees/app-0badc0de-0' } });
      const again = SessionMetaStore.load(file);
      assert.deepEqual(again.get('claude:run'), { group: GROUP, formerWorktree: FORMER });
      assert.deepEqual(again.get('codex:solo'), { formerWorktree: { ...FORMER, path: '/home/u/.baton/worktrees/app-0badc0de-0' } });
      assert.deepEqual(again.worktreeHolders().map(([id]) => id), ['claude:copy']);
      assert.equal(again.checkoutRepo(WT.path), WT.repoPath);
      assert.equal(again.checkoutRepo('/home/u/.baton/worktrees/app-0badc0de-0'), WT.repoPath);
      assert.equal(again.checkoutRepo(`${WT.path}/web`), undefined, 'the top folder of a checkout only');
      assert.equal(again.checkoutRepo(WT.repoPath), undefined);
      assert.throws(() => again.set('claude:bad', { formerWorktree: { path: 'relative', repoPath: '/x' } }), /former worktree/);
    } finally {
      cleanup();
    }
  });

  it('a worktree being set up counts for workspace trust and names before its run has a record', () => {
    const store = new SessionMetaStore();
    const release = store.reserve(WT);
    assert.equal(store.trustRootFor(`${WT.path}/web`), '/home/u/app/web');
    assert.equal(store.trustRootFor(`${WT.path}/..cache`), '/home/u/app/..cache', 'a folder whose name starts with two dots is inside');
    assert.equal(store.checkoutRepo(WT.path), WT.repoPath);
    assert.equal(store.size, 0, 'nothing is recorded for it');
    release();
    assert.equal(store.trustRootFor(WT.path), undefined);
    assert.equal(store.checkoutRepo(WT.path), undefined);
  });
});

describe('hub: checkouts other sessions work in', () => {
  const settle = () => new Promise((r) => setImmediate(r));
  const observedCaps = { send: false, interrupt: false, setMode: false, setModel: false, takeover: true, rename: false, stop: false, nudge: false };

  it('a run cannot be discarded while another live session works in its checkout, and phones are told when that changes', async () => {
    const hub = new Hub();
    const sent: { id: string; discard?: boolean }[] = [];
    hub.attach({
      id: 'c',
      subscriptions: new Set(),
      sendEvent: (event, data) => {
        if (event === 'session.updated') {
          const s = (data as { session: { id: string; capabilities: { discardWorktree?: boolean } } }).session;
          sent.push({ id: s.id, discard: s.capabilities.discardWorktree });
        }
      },
    });
    hub.upsertSession(makeSession('claude', 'run', { cwd: WT.path }));
    hub.setSessionMeta('claude:run', { group: GROUP, worktree: WT });
    assert.equal(hub.getSession('claude:run')!.capabilities.discardWorktree, true);
    await settle();
    sent.length = 0;

    const term = makeSession('codex', 'term', { cwd: `${WT.path}/web`, control: 'observed', origin: 'cli', capabilities: observedCaps });
    hub.upsertSession(term);
    assert.equal(hub.getSession('claude:run')!.capabilities.discardWorktree, false);
    await settle();
    assert.deepEqual(sent.find((e) => e.id === 'claude:run'), { id: 'claude:run', discard: false });
    // A folder whose name merely starts the same is another folder.
    hub.upsertSession(makeSession('codex', 'sibling', { cwd: `${WT.path}-2`, control: 'observed', origin: 'cli', capabilities: observedCaps }));
    hub.upsertSession({ ...term, control: 'history', status: 'ended' });
    assert.equal(hub.getSession('claude:run')!.capabilities.discardWorktree, true);
    sent.length = 0;
    await settle();
    assert.deepEqual(sent.find((e) => e.id === 'claude:run'), { id: 'claude:run', discard: true });
    // A session that goes away entirely frees it too.
    hub.upsertSession(makeSession('codex', 'other', { cwd: WT.path, control: 'observed', origin: 'cli', capabilities: observedCaps }));
    assert.equal(hub.getSession('claude:run')!.capabilities.discardWorktree, false);
    hub.removeSession('codex:other');
    assert.equal(hub.getSession('claude:run')!.capabilities.discardWorktree, true);
  });

  it('a session going on under a new id takes its record along; checkouts go by their repository name, also once discarded', () => {
    const hub = new Hub();
    hub.setSessionMeta('claude:old', { group: GROUP, worktree: WT });
    hub.rekeySession('claude:old', 'claude:new');
    assert.equal(hub.sessionMeta('claude:old'), undefined);
    assert.deepEqual(hub.sessionMeta('claude:new'), { group: GROUP, worktree: WT });
    assert.equal(hub.projectNameOf(WT.path), 'app');
    assert.equal(hub.projectNameOf(`${WT.path}/web`), undefined);
    assert.equal(hub.projectNameOf('/home/u/app'), undefined);
    hub.copySessionMeta('claude:new', 'claude:copy');
    hub.worktreeDiscarded(WT.path);
    for (const id of ['claude:new', 'claude:copy']) {
      assert.deepEqual(hub.sessionMeta(id), { group: GROUP, formerWorktree: { path: WT.path, repoPath: WT.repoPath } }, id);
    }
    assert.equal(hub.projectNameOf(WT.path), 'app');
    hub.upsertSession(makeSession('claude', 'new', { cwd: WT.path, projectName: 'app-3f2a9c1e-1' }));
    const s = hub.getSession('claude:new')!;
    assert.equal(s.projectName, 'app');
    assert.equal(s.worktree, undefined);
    assert.deepEqual(s.group, GROUP);
    assert.equal('discardWorktree' in s.capabilities, false);
  });
});
