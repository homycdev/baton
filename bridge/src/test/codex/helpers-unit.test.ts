/** Pure helpers: modes/config/models, thread → session fields, small utilities, owned-thread store. */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { describe, it } from 'node:test';
import { collaborationMode, isKnownMode, modeOptions, parseConfig, parseModels, planSupportedFrom, policyOverrides, startPolicy } from '../../adapters/codex/modes.js';
import { modeFromPolicy } from '../../adapters/codex/rollout.js';
import { capabilitiesFor, isSubAgentThread, originFor, originFromOriginator, parseThread, projectName, resumeCommand, statusFromThreadStatus, threadTitle } from '../../adapters/codex/sessions.js';
import { compareVersions, displayCommand, parseVersion, shellJoin } from '../../adapters/codex/util.js';
import { OwnedThreads } from '../../adapters/codex/owned.js';
import { tempDir } from './helpers.js';

describe('codex modes and models', () => {
  const defaults = parseConfig({
    config: {
      model: 'gpt-5.5',
      model_reasoning_effort: 'medium',
      approval_policy: 'untrusted',
      sandbox_mode: 'workspace-write',
      sandbox_workspace_write: { writable_roots: ['/data'], network_access: true },
    },
    origins: {},
  });

  it('reads defaults from config/read without needing every key', () => {
    assert.equal(defaults.model, 'gpt-5.5');
    assert.equal(defaults.effort, 'medium');
    assert.equal(defaults.mode, 'untrusted');
    assert.deepEqual(defaults.workspaceWrite, { writableRoots: ['/data'], networkAccess: true, excludeTmpdirEnvVar: false, excludeSlashTmp: false });
    const empty = parseConfig(null);
    assert.equal(empty.model, undefined);
    assert.equal(empty.workspaceWrite.networkAccess, false);
  });

  it('maps approval policies (incl. legacy and granular) to mode ids', () => {
    assert.equal(modeFromPolicy('untrusted'), 'untrusted');
    assert.equal(modeFromPolicy('unless-trusted'), 'untrusted');
    assert.equal(modeFromPolicy('on-failure'), 'on-request');
    assert.equal(modeFromPolicy('never'), 'never');
    assert.equal(modeFromPolicy('on-request', { mode: 'plan' }), 'plan');
    assert.equal(modeFromPolicy({ granular: {} }), 'on-request');
    assert.equal(modeFromPolicy(undefined), undefined);
  });

  it('mode options mark the configured default and add plan when offered', () => {
    const opts = modeOptions(defaults, true);
    assert.deepEqual(
      opts.map((m) => [m.id, m.label, m.isDefault ?? false]),
      [
        ['untrusted', 'Ask', true],
        ['on-request', 'Auto', false],
        ['never', 'Full auto', false],
        ['plan', 'Plan', false],
      ],
    );
    assert.equal(modeOptions(parseConfig({}), false).find((m) => m.isDefault)?.id, 'on-request');
    assert.equal(isKnownMode('plan', false), false);
    assert.equal(isKnownMode('plan', true), true);
    assert.equal(planSupportedFrom({ data: [{ name: 'Plan', mode: 'plan' }] }), true);
    assert.equal(planSupportedFrom({ data: [] }), false);
  });

  it('policies for thread/start and settings updates', () => {
    assert.deepEqual(startPolicy('never'), { approvalPolicy: 'never', sandbox: 'danger-full-access' });
    assert.equal(startPolicy('plan'), undefined);
    assert.deepEqual(policyOverrides('untrusted', defaults), {
      approvalPolicy: 'untrusted',
      sandboxPolicy: { type: 'workspaceWrite', writableRoots: ['/data'], networkAccess: true, excludeTmpdirEnvVar: false, excludeSlashTmp: false },
    });
    assert.deepEqual(collaborationMode('default', 'm', undefined), { mode: 'default', settings: { model: 'm', reasoning_effort: null, developer_instructions: null } });
  });

  it('model catalog: hidden models skipped, configured model kept, efforts ordered', () => {
    const cat = parseModels(
      {
        data: [
          { id: 'a', model: 'gpt-a', displayName: 'A', description: '', hidden: false, isDefault: true, supportedReasoningEfforts: [{ reasoningEffort: 'high', description: '' }, { reasoningEffort: 'low', description: '' }], defaultReasoningEffort: 'low' },
          { id: 'h', model: 'gpt-hidden', displayName: 'H', description: '', hidden: true, isDefault: false, supportedReasoningEfforts: [{ reasoningEffort: 'xhigh', description: '' }], defaultReasoningEffort: 'xhigh' },
          { junk: true },
        ],
      },
      defaults,
    );
    assert.deepEqual(cat.models.map((m) => m.id), ['gpt-5.5', 'gpt-a']);
    assert.equal(cat.defaultModel, 'gpt-5.5');
    assert.equal(cat.models[0].isDefault, true);
    assert.deepEqual(cat.efforts, ['low', 'high']);
    assert.deepEqual(cat.byId.get('gpt-hidden')?.efforts, ['xhigh']);
  });
});

describe('codex thread → session fields', () => {
  it('parses threads defensively (seconds → ms)', () => {
    const t = parseThread({ id: 'abc', preview: 'p', cwd: '/w', createdAt: 10, updatedAt: 20, source: 'cli', status: { type: 'notLoaded' }, gitInfo: { branch: 'dev' } });
    assert.equal(t?.createdAt, 10_000);
    assert.equal(t?.updatedAt, 20_000);
    assert.equal(t?.gitBranch, 'dev');
    assert.equal(parseThread({ preview: 'no id' }), undefined);
    assert.equal(parseThread(42), undefined);
  });

  it('titles, project names and resume commands', () => {
    assert.equal(threadTitle(undefined, 'First line\nsecond'), 'First line');
    assert.equal(threadTitle('Name', 'preview'), 'Name');
    assert.equal(threadTitle(undefined, '   '), 'Codex session');
    assert.equal(projectName('/a/b/my-app'), 'my-app');
    assert.equal(projectName(''), 'unknown');
    assert.equal(resumeCommand("/w/it's here", 'id1'), `cd '/w/it'\\''s here' && codex resume id1`);
    assert.equal(resumeCommand('', 'id1'), 'codex resume id1');
  });

  it('origins from source and originator', () => {
    assert.equal(originFor('cli', { batonOwned: false }), 'cli');
    assert.equal(originFor('exec', { batonOwned: false }), 'exec');
    assert.equal(originFor('vscode', { batonOwned: false }), 'desktop');
    assert.equal(originFor('vscode', { batonOwned: false, originator: 'codex_vscode' }), 'ide');
    assert.equal(originFor('vscode', { batonOwned: true }), 'baton');
    assert.equal(originFor({ custom: 'x' }, { batonOwned: false }), 'unknown');
    assert.equal(originFor('appServer', { batonOwned: false, originator: 'baton_bridge' }), 'baton');
    assert.equal(originFromOriginator('Codex Desktop'), 'desktop');
    assert.equal(originFromOriginator('codex_cli_rs'), 'cli');
    assert.equal(originFromOriginator('codex_exec'), 'exec');
    assert.equal(originFromOriginator('something'), undefined);
  });

  it('sub-agents, capabilities and live status', () => {
    assert.equal(isSubAgentThread({ source: { subAgent: { thread_spawn: {} } } }), true);
    assert.equal(isSubAgentThread({ source: 'cli' }), false);
    assert.equal(capabilitiesFor('managed').send, true);
    assert.equal(capabilitiesFor('observed').takeover, true);
    assert.equal(capabilitiesFor('history').send, false);
    assert.deepEqual(statusFromThreadStatus({ type: 'active', activeFlags: ['waitingOnApproval'] }), { status: 'waiting', waitingFor: 'approval' });
    assert.deepEqual(statusFromThreadStatus({ type: 'active', activeFlags: [] }), { status: 'running' });
    assert.deepEqual(statusFromThreadStatus({ type: 'systemError' }), { status: 'error' });
    assert.equal(statusFromThreadStatus({ type: 'notLoaded' }), undefined);
  });
});

describe('codex utilities', () => {
  it('versions', () => {
    assert.equal(parseVersion('codex-cli 0.146.0\n'), '0.146.0');
    assert.equal(parseVersion('codex-cli 0.147.0-alpha.2'), '0.147.0-alpha.2');
    assert.equal(parseVersion('nothing'), undefined);
    assert.ok(compareVersions('0.146.0', '0.147.0') < 0);
    assert.ok(compareVersions('1.0.0', '0.200.0') > 0);
    assert.equal(compareVersions('0.146.0', '0.146.0'), 0);
  });

  it('command display', () => {
    assert.equal(displayCommand(['/bin/zsh', '-lc', 'npm test && echo ok']), 'npm test && echo ok');
    assert.equal(displayCommand(['git', 'commit', '-m', 'a b']), "git commit -m 'a b'");
    assert.equal(shellJoin(['echo', "it's"]), `echo 'it'\\''s'`);
  });

  it('owned-thread store survives restarts and is private', () => {
    const { dir, cleanup } = tempDir('bco-');
    try {
      const file = path.join(dir, 'b', 'codex-threads.json');
      const a = new OwnedThreads(file);
      a.add('t1');
      a.add('t2');
      const b = new OwnedThreads(file);
      assert.equal(b.has('t1'), true);
      assert.equal(b.has('t3'), false);
      assert.equal(fs.statSync(file).mode & 0o777, 0o600);
      fs.writeFileSync(file, '{broken');
      const c = new OwnedThreads(file);
      assert.equal(c.has('t1'), false);
      c.add('t9');
      assert.equal(new OwnedThreads(file).has('t9'), true);
    } finally {
      cleanup();
    }
  });
});
