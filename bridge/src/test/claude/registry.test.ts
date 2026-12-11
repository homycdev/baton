import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, describe, it } from 'node:test';
import {
  RegistryScanner,
  isHeadlessEntrypoint,
  originFromEntrypoint,
  parseRegistryEntry,
  registryStatus,
} from '../../adapters/claude/registry.js';
import { fakeProbe, tempDir } from './helpers.js';

const SID_A = '11111111-1111-4111-8111-111111111111';
const SID_B = '22222222-2222-4222-8222-222222222222';
const START = 'Tue Dec  1 10:00:00 2026';

function entry(sessionId: string, extra: Record<string, unknown> = {}): string {
  return JSON.stringify({
    pid: 0,
    sessionId,
    cwd: '/work/app',
    startedAt: 1_796_000_000_000,
    procStart: START,
    version: '2.1.345',
    kind: 'interactive',
    entrypoint: 'cli',
    status: 'busy',
    updatedAt: 1_796_000_000_500,
    ...extra,
  });
}

describe('registry parsing', () => {
  it('parses a registry file and takes the pid from the file name', () => {
    const e = parseRegistryEntry('4242.json', entry(SID_A, { waitingFor: 'permission prompt', messagingSocketPath: '/tmp/s.sock' }));
    assert.ok(e);
    assert.equal(e.pid, 4242);
    assert.equal(e.sessionId, SID_A);
    assert.equal(e.cwd, '/work/app');
    assert.equal(e.waitingFor, 'permission prompt');
    assert.equal(e.messagingSocketPath, '/tmp/s.sock');
  });

  it('rejects other file names, invalid JSON and entries without a session id', () => {
    assert.equal(parseRegistryEntry('4242.abcdef.key', entry(SID_A)), undefined);
    assert.equal(parseRegistryEntry('notes.json', entry(SID_A)), undefined);
    assert.equal(parseRegistryEntry('4242.json', '{"sessionId": "x'), undefined);
    assert.equal(parseRegistryEntry('4242.json', JSON.stringify({ cwd: '/x' })), undefined);
    assert.equal(parseRegistryEntry('4242.json', '[]'), undefined);
  });

  it('maps status, origin and headless entrypoints', () => {
    assert.equal(registryStatus('busy'), 'running');
    assert.equal(registryStatus('waiting'), 'waiting');
    assert.equal(registryStatus('idle'), 'idle');
    assert.equal(registryStatus(undefined), undefined);
    assert.equal(registryStatus('something-new'), undefined);
    assert.equal(originFromEntrypoint('cli'), 'cli');
    assert.equal(originFromEntrypoint('claude-desktop'), 'desktop');
    assert.equal(originFromEntrypoint('sdk-ts'), 'exec');
    assert.equal(originFromEntrypoint('claude-vscode'), 'ide');
    assert.equal(originFromEntrypoint(undefined), 'unknown');
    assert.equal(isHeadlessEntrypoint('sdk-cli'), true);
    assert.equal(isHeadlessEntrypoint('cli'), false);
    assert.equal(isHeadlessEntrypoint(undefined), false);
  });
});

describe('RegistryScanner', () => {
  const t = tempDir();
  after(t.cleanup);

  function writeEntry(name: string, body: string): void {
    fs.writeFileSync(path.join(t.dir, name), body);
  }

  it('returns live entries only and verifies procStart once per process', async () => {
    writeEntry('100.json', entry(SID_A));
    writeEntry('200.json', entry(SID_B));
    writeEntry('100.0123456789abcdef.key', 'secret material that must never be read');
    const probe = fakeProbe(new Set([100]), new Map([[100, START]]));
    const scanner = new RegistryScanner(t.dir, probe);
    const live = await scanner.scan();
    assert.deepEqual([...live.keys()], [SID_A]);
    assert.equal(live.get(SID_A)?.pid, 100);
    await scanner.scan();
    assert.equal(probe.psCalls, 1, 'ps result is cached for a verified (pid, procStart)');
  });

  it('skips a reused pid whose start time differs, and is lenient when ps fails', async () => {
    const reused = new RegistryScanner(t.dir, fakeProbe(new Set([100]), new Map([[100, 'Wed Dec  2 11:00:00 2026']])));
    assert.equal((await reused.scan()).size, 0);
    const psFails = new RegistryScanner(t.dir, fakeProbe(new Set([100])));
    assert.deepEqual([...(await psFails.scan()).keys()], [SID_A]);
  });

  it('keeps the last good content when a file is caught mid-write', async () => {
    const probe = fakeProbe(new Set([100]), new Map([[100, START]]));
    const scanner = new RegistryScanner(t.dir, probe);
    assert.equal((await scanner.scan()).get(SID_A)?.status, 'busy');
    writeEntry('100.json', entry(SID_A).slice(0, 40));
    assert.equal((await scanner.scan()).get(SID_A)?.status, 'busy');
    writeEntry('100.json', entry(SID_A, { status: 'waiting' }));
    assert.equal((await scanner.scan()).get(SID_A)?.status, 'waiting');
  });

  it('ignores the background daemon and keeps the newest process per session', async () => {
    writeEntry('300.json', entry(SID_A, { startedAt: 1_796_000_100_000, status: 'idle' }));
    writeEntry('400.json', JSON.stringify({ pid: 400, sessionId: 'daemon-session-0000', kind: 'daemon' }));
    const probe = fakeProbe(new Set([100, 300, 400]), new Map([[100, START], [300, START]]));
    const live = await new RegistryScanner(t.dir, probe).scan();
    assert.equal(live.size, 1);
    assert.equal(live.get(SID_A)?.pid, 300);
    assert.equal(live.get(SID_A)?.status, 'idle');
  });

  it('returns nothing when the registry directory does not exist', async () => {
    const live = await new RegistryScanner(path.join(t.dir, 'missing'), fakeProbe(new Set())).scan();
    assert.equal(live.size, 0);
  });
});
