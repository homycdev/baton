import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, before, describe, it } from 'node:test';
import { WorkspaceTrust } from '../../adapters/claude/trust.js';
import type { FsEntry, Project } from '../../protocol.js';
import { FakeAdapter, FakeTrust, TestClient, pairDevice, startTestBridge, tempDir, type TestBridge } from './helpers.js';

const HELLO = { protocol: 1, client: { name: 'Baton', version: '1.0.0', platform: 'android', device: 'Pixel 10 Pro' } };

function project(p: string, lastUsed: number): Project {
  return { path: p, name: path.basename(p), lastUsed, agents: ['claude'], sessionCount: 1 };
}

describe('workspace trust in projects.list and fs.list', () => {
  let t: TestBridge;
  let c: TestClient;
  let root: string;
  let cleanup: () => void;
  let trusted: string;
  let untrusted: string;
  let plain: string;
  let trust: FakeTrust;

  before(async () => {
    ({ dir: root, cleanup } = tempDir());
    root = fs.realpathSync(root);
    trusted = path.join(root, 'trusted-app');
    untrusted = path.join(root, 'cloned-app');
    plain = path.join(root, 'notes');
    for (const d of [trusted, untrusted, plain]) fs.mkdirSync(d);
    fs.mkdirSync(path.join(trusted, '.git'));
    fs.writeFileSync(path.join(untrusted, 'package.json'), '{}');
    trust = new FakeTrust([trusted]);
    const claude = new FakeAdapter('claude');
    t = await startTestBridge({ claude, workspaceTrust: trust });
    const worktree = path.join(t.home, 'worktrees', 'app-3f2a9c1e-0');
    claude.projects = async () => [project(trusted, 3), project(untrusted, 2), project(worktree, 4)];
    const { token } = await pairDevice(t.bridge);
    c = await TestClient.connect(`ws://127.0.0.1:${t.bridge.port}/ws`, token);
    await c.call('hello', HELLO);
  });
  after(async () => {
    c.close();
    await t.stop();
    cleanup();
  });

  it('projects carry Claude Code trust; fan-out checkouts are not offered as projects', async () => {
    const { projects } = await c.call<{ projects: Project[] }>('projects.list');
    assert.deepEqual(
      projects.map((p) => [p.path, p.trusted]),
      [
        [trusted, true],
        [untrusted, false],
      ],
    );
  });

  it('fs.list marks trust on project folders only', async () => {
    const res = await c.call<{ entries: FsEntry[] }>('fs.list', { path: root });
    const byName = Object.fromEntries(res.entries.map((e) => [e.name, e]));
    assert.equal(byName['trusted-app']?.trusted, true);
    assert.equal(byName['cloned-app']?.trusted, false);
    assert.equal(byName['notes']?.isProject, false);
    assert.equal('trusted' in byName['notes']!, false);
  });

  it('is not reported while Claude Code is not available on the computer', async () => {
    t.claude.infoPatch = { available: false };
    try {
      const { projects } = await c.call<{ projects: Project[] }>('projects.list');
      assert.ok(projects.every((p) => !('trusted' in p)));
    } finally {
      t.claude.infoPatch = {};
    }
  });
});

describe("Claude Code's own trust file", () => {
  it('the bridge reads trust the way the Claude adapter does', async () => {
    const { dir, cleanup } = tempDir();
    try {
      const real = fs.realpathSync(dir);
      const repo = path.join(real, 'work', 'app');
      const other = path.join(real, 'other');
      fs.mkdirSync(path.join(repo, 'src'), { recursive: true });
      fs.mkdirSync(other);
      const config = path.join(real, 'claude.json');
      fs.writeFileSync(config, JSON.stringify({ projects: { [path.join(real, 'work')]: { hasTrustDialogAccepted: true }, [other]: { hasTrustDialogAccepted: false } } }));
      const claude = new FakeAdapter('claude');
      claude.projects = async () => [project(path.join(repo, 'src'), 2), project(other, 1)];
      const t = await startTestBridge({ claude, workspaceTrust: new WorkspaceTrust([config]) });
      try {
        const { token } = await pairDevice(t.bridge);
        const c = await TestClient.connect(`ws://127.0.0.1:${t.bridge.port}/ws`, token);
        await c.call('hello', HELLO);
        const { projects } = await c.call<{ projects: Project[] }>('projects.list');
        assert.deepEqual(
          projects.map((p) => p.trusted),
          [true, false],
          'a trusted parent folder counts',
        );
        c.close();
      } finally {
        await t.stop();
      }
    } finally {
      cleanup();
    }
  });
});
