import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { after, describe, it } from 'node:test';
import { claudeHooksInstalled, installClaudeHooks, uninstallClaudeHooks } from '../../adapters/claude/index.js';
import { commandTarget, hookCommand, hookEventsFor, relayScript } from '../../adapters/claude/hooks-install.js';
import { main } from '../../cli.js';
import { BatonError } from '../../protocol.js';
import { tempDir } from './helpers.js';

const BASE_EVENTS = ['PermissionRequest', 'Notification', 'UserPromptSubmit', 'PostToolUse', 'PostToolUseFailure', 'Stop', 'StopFailure', 'SessionStart', 'SessionEnd'];

interface Fixture {
  home: string;
  claudeHome: string;
  script: string;
  socket: string;
  settings: string;
}

function fixture(root: string, name: string): Fixture {
  const home = path.join(root, name);
  const claudeHome = path.join(home, '.claude');
  fs.mkdirSync(claudeHome, { recursive: true });
  return {
    home,
    claudeHome,
    script: path.join(home, '.baton', 'bin', 'baton-hook'),
    socket: path.join(home, '.baton', 'run', 'hook.sock'),
    settings: path.join(claudeHome, 'settings.json'),
  };
}

function readSettings(f: Fixture): Record<string, any> {
  return JSON.parse(fs.readFileSync(f.settings, 'utf8'));
}

function backups(f: Fixture): string[] {
  return fs.readdirSync(f.claudeHome).filter((n) => n.startsWith('settings.json.baton-backup-'));
}

const NOW = new Date(2026, 11, 11, 9, 30, 0);

describe('hook install', () => {
  const t = tempDir();
  after(t.cleanup);

  it('writes the relay script and every base event into a fresh settings file', async () => {
    const f = fixture(t.dir, 'fresh');
    const r = await installClaudeHooks({ scriptPath: f.script, socketPath: f.socket, cliVersions: ['2.1.132'], homeDir: f.home, now: NOW }, f.claudeHome);
    assert.equal(r.settingsPath, f.settings);
    assert.equal(r.backupPath, undefined, 'nothing to back up');
    assert.deepEqual(r.events, BASE_EVENTS);
    const st = fs.statSync(f.script);
    assert.equal(st.mode & 0o777, 0o755);
    const s = readSettings(f);
    assert.deepEqual(Object.keys(s.hooks), BASE_EVENTS);
    assert.deepEqual(s.hooks.PermissionRequest, [{ hooks: [{ type: 'command', command: '"$HOME/.baton/bin/baton-hook" PermissionRequest', timeout: 3600 }] }]);
    assert.deepEqual(s.hooks.Stop, [{ hooks: [{ type: 'command', command: '"$HOME/.baton/bin/baton-hook" Stop', timeout: 10, async: true }] }]);
    assert.deepEqual(s.hooks.SessionEnd[0].hooks[0], { type: 'command', command: '"$HOME/.baton/bin/baton-hook" SessionEnd', timeout: 2 });
    assert.ok(fs.readFileSync(f.settings, 'utf8').startsWith('{\n  "hooks": {\n'), '2-space JSON');
    assert.equal(claudeHooksInstalled(f.claudeHome), true);
  });

  it('merges next to existing hooks and settings, backs up once, and is idempotent', async () => {
    const f = fixture(t.dir, 'merge');
    const original = {
      model: 'opus',
      permissions: { allow: ['Bash(npm test:*)'] },
      hooks: {
        PermissionRequest: [{ matcher: 'Bash', hooks: [{ type: 'command', command: '/usr/local/bin/my-guard' }] }],
        PreToolUse: [{ hooks: [{ type: 'command', command: 'echo pre' }] }],
      },
    };
    fs.writeFileSync(f.settings, JSON.stringify(original, null, 4));
    const r1 = await installClaudeHooks({ scriptPath: f.script, socketPath: f.socket, cliVersions: ['2.1.132'], homeDir: f.home, now: NOW }, f.claudeHome);
    assert.ok(r1.backupPath);
    assert.equal(fs.readFileSync(r1.backupPath, 'utf8'), JSON.stringify(original, null, 4), 'backup is the original file');
    const s = readSettings(f);
    assert.equal(s.model, 'opus');
    assert.deepEqual(s.permissions, original.permissions);
    assert.deepEqual(s.hooks.PreToolUse, original.hooks.PreToolUse);
    assert.equal(s.hooks.PermissionRequest.length, 2);
    assert.deepEqual(s.hooks.PermissionRequest[0], original.hooks.PermissionRequest[0]);

    const before = fs.readFileSync(f.settings, 'utf8');
    const r2 = await installClaudeHooks({ scriptPath: f.script, socketPath: f.socket, cliVersions: ['2.1.132'], homeDir: f.home, now: NOW }, f.claudeHome);
    assert.equal(r2.backupPath, undefined, 'no change, no backup');
    assert.equal(fs.readFileSync(f.settings, 'utf8'), before);
    assert.equal(backups(f).length, 1);

    assert.equal(await uninstallClaudeHooks(f.claudeHome, { now: new Date(2026, 11, 11, 9, 31, 0) }), true);
    const u = readSettings(f);
    assert.deepEqual(u.hooks, original.hooks, 'exactly our entries are gone');
    assert.equal(u.model, 'opus');
    assert.equal(claudeHooksInstalled(f.claudeHome), false);
    assert.equal(await uninstallClaudeHooks(f.claudeHome), false, 'second uninstall changes nothing');
  });

  it('refuses a settings file it cannot parse and leaves it untouched', async () => {
    const f = fixture(t.dir, 'broken');
    fs.writeFileSync(f.settings, '{ "model": "opus", }');
    await assert.rejects(
      installClaudeHooks({ scriptPath: f.script, socketPath: f.socket, cliVersions: ['2.1.132'], homeDir: f.home }, f.claudeHome),
      (e: unknown) => e instanceof BatonError && e.code === 'conflict' && /not valid JSON/.test(e.message),
    );
    assert.equal(fs.readFileSync(f.settings, 'utf8'), '{ "model": "opus", }');
    assert.equal(backups(f).length, 0);
    assert.equal(fs.existsSync(f.script), false, 'nothing is written, not even the relay script');
    await assert.rejects(uninstallClaudeHooks(f.claudeHome), BatonError);
    assert.equal(claudeHooksInstalled(f.claudeHome), false);
  });

  it('refuses hooks of an unexpected shape', async () => {
    const f = fixture(t.dir, 'shape');
    fs.writeFileSync(f.settings, JSON.stringify({ hooks: { PermissionRequest: { not: 'an array' } } }));
    await assert.rejects(
      installClaudeHooks({ scriptPath: f.script, socketPath: f.socket, cliVersions: ['2.1.132'], homeDir: f.home }, f.claudeHome),
      (e: unknown) => e instanceof BatonError && e.code === 'conflict',
    );
  });

  it('adds Interrupt only when every local CLI supports it', () => {
    assert.ok(!hookEventsFor(['2.1.132', '2.1.345']).some((e) => e.event === 'Interrupt'));
    assert.ok(hookEventsFor(['2.1.335', '2.1.345']).some((e) => e.event === 'Interrupt'));
    assert.ok(!hookEventsFor([]).some((e) => e.event === 'Interrupt'));
  });

  it('writes through a symlinked settings file and replaces stale relay entries', async () => {
    const f = fixture(t.dir, 'link');
    const real = path.join(f.home, 'dotfiles-settings.json');
    fs.writeFileSync(real, JSON.stringify({ hooks: { Stop: [{ hooks: [{ type: 'command', command: '"/old/place/baton-hook" Stop', timeout: 10, async: true }] }] } }));
    fs.symlinkSync(real, f.settings);
    await installClaudeHooks({ scriptPath: f.script, socketPath: f.socket, cliVersions: ['2.1.132'], homeDir: f.home, now: NOW }, f.claudeHome);
    assert.ok(fs.lstatSync(f.settings).isSymbolicLink(), 'the link is kept');
    const s = JSON.parse(fs.readFileSync(real, 'utf8'));
    assert.equal(s.hooks.Stop.length, 1);
    assert.equal(s.hooks.Stop[0].hooks[0].command, '"$HOME/.baton/bin/baton-hook" Stop');
  });

  it('counts only entries that run this bridge\'s relay as installed', async () => {
    const f = fixture(t.dir, 'moved');
    // Entries written by a bridge that ran from another BATON_HOME (its relay is gone).
    const old = path.join(f.home, 'tmp-home', 'bin', 'baton-hook');
    fs.writeFileSync(f.settings, JSON.stringify({ hooks: { PermissionRequest: [{ hooks: [{ type: 'command', command: `"${old}" PermissionRequest`, timeout: 3600 }] }] } }));
    const mine = { scriptPath: f.script, homeDir: f.home };
    assert.equal(claudeHooksInstalled(f.claudeHome), true, 'without a script path any relay counts (uninstall still finds them)');
    assert.equal(claudeHooksInstalled(f.claudeHome, mine), false, 'a relay at another location is not this bridge\'s');

    await installClaudeHooks({ scriptPath: f.script, socketPath: f.socket, cliVersions: ['2.1.132'], homeDir: f.home, now: NOW }, f.claudeHome);
    const s = readSettings(f);
    assert.equal(s.hooks.PermissionRequest.length, 1, 'the stale entry was replaced');
    assert.equal(s.hooks.PermissionRequest[0].hooks[0].command, '"$HOME/.baton/bin/baton-hook" PermissionRequest');
    assert.equal(claudeHooksInstalled(f.claudeHome, mine), true);

    fs.unlinkSync(f.script);
    assert.equal(claudeHooksInstalled(f.claudeHome, mine), false, 'entries whose relay was deleted do not work');
  });

  it('builds and parses hook commands for paths inside and outside home', () => {
    assert.equal(hookCommand('/home/u/.baton/bin/baton-hook', 'Stop', '/home/u'), '"$HOME/.baton/bin/baton-hook" Stop');
    assert.equal(hookCommand('/opt/baton/bin/baton-hook', 'Stop', '/home/u'), '"/opt/baton/bin/baton-hook" Stop');
    assert.equal(hookCommand('/opt/we"ird/baton-hook', 'Stop', '/home/u'), '"/opt/we\\"ird/baton-hook" Stop');
    assert.equal(commandTarget('"$HOME/.baton/bin/baton-hook" Stop', '/home/u'), '/home/u/.baton/bin/baton-hook');
    assert.equal(commandTarget('/opt/x/baton-hook Stop', '/home/u'), '/opt/x/baton-hook');
    assert.equal(commandTarget('"/opt/we\\"ird/baton-hook" Stop', '/home/u'), '/opt/we"ird/baton-hook');
  });
});

describe('baton hooks status', () => {
  it('reports entries that run another install location\'s relay as not installed, like the bridge', async () => {
    const t = tempDir('bth-');
    const claudeHome = path.join(t.dir, 'claude');
    fs.mkdirSync(claudeHome, { recursive: true });
    fs.writeFileSync(
      path.join(claudeHome, 'settings.json'),
      JSON.stringify({ hooks: { PermissionRequest: [{ hooks: [{ type: 'command', command: '"/elsewhere/bin/baton-hook" PermissionRequest', timeout: 3600 }] }] } }),
    );
    const prev = { home: process.env.BATON_HOME, claude: process.env.CLAUDE_CONFIG_DIR };
    process.env.BATON_HOME = path.join(t.dir, 'baton');
    process.env.CLAUDE_CONFIG_DIR = claudeHome;
    const write = process.stdout.write.bind(process.stdout);
    let text = '';
    process.stdout.write = ((chunk: string | Uint8Array) => {
      text += typeof chunk === 'string' ? chunk : Buffer.from(chunk).toString('utf8');
      return true;
    }) as typeof process.stdout.write;
    try {
      assert.equal(await main(['hooks', 'status']), 0);
    } finally {
      process.stdout.write = write;
      if (prev.home === undefined) delete process.env.BATON_HOME;
      else process.env.BATON_HOME = prev.home;
      if (prev.claude === undefined) delete process.env.CLAUDE_CONFIG_DIR;
      else process.env.CLAUDE_CONFIG_DIR = prev.claude;
      t.cleanup();
    }
    assert.match(text, /Hooks\s+not installed/);
  });
});

describe('relay script', () => {
  const t = tempDir('btr-');
  after(t.cleanup);
  const hasCurl = spawnSync('sh', ['-c', 'command -v curl'], { encoding: 'utf8' }).status === 0;

  function runRelay(script: string, event: string, input: string, env: Record<string, string> = {}): Promise<{ code: number | null; stdout: string }> {
    return new Promise((resolve, reject) => {
      const child = spawn('sh', [script, event], { env: { PATH: process.env.PATH ?? '/usr/bin:/bin', HOME: t.dir, ...env } });
      let stdout = '';
      child.stdout.on('data', (d: Buffer) => (stdout += d.toString('utf8')));
      child.on('error', reject);
      child.on('close', (code) => resolve({ code, stdout }));
      child.stdin.end(input);
    });
  }

  it('embeds the socket path safely and always exits 0', () => {
    const s = relayScript("/tmp/it's here/hook.sock");
    assert.match(s, /^#!\/bin\/sh\n/);
    assert.ok(s.includes(`SOCK='/tmp/it'\\''s here/hook.sock'`));
    assert.ok(s.includes('X-Baton-Managed: ${BATON_MANAGED_SESSION:-}'));
    assert.ok(s.includes('--max-time "$MAX"'));
    assert.ok(s.trimEnd().endsWith('exit 0'));
    assert.ok(!/exit [1-9]/.test(s), 'never exits non-zero');
  });

  it('drains input and exits 0 without output when the bridge is not running', async () => {
    const script = path.join(t.dir, 'relay-a.sh');
    fs.writeFileSync(script, relayScript(path.join(t.dir, 'missing.sock')), { mode: 0o755 });
    const r = await runRelay(script, 'PermissionRequest', '{"session_id":"x"}');
    assert.equal(r.code, 0);
    assert.equal(r.stdout, '');
    const bad = await runRelay(script, '../../etc', '{}');
    assert.equal(bad.code, 0);
  });

  it('forwards the hook JSON with the managed header and prints the decision', { skip: !hasCurl }, async () => {
    const sock = path.join(t.dir, 'h.sock');
    const seen: { url?: string; managed?: string; body?: string }[] = [];
    const server = http.createServer((req, res) => {
      let body = '';
      req.on('data', (d: Buffer) => (body += d.toString('utf8')));
      req.on('end', () => {
        seen.push({ url: req.url, managed: String(req.headers['x-baton-managed'] ?? ''), body });
        if (req.url === '/hooks/PermissionRequest') {
          res.setHeader('Content-Type', 'application/json');
          res.end('{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}');
        } else {
          res.statusCode = 204;
          res.end();
        }
      });
    });
    await new Promise<void>((r) => server.listen(sock, r));
    try {
      const script = path.join(t.dir, 'relay-b.sh');
      fs.writeFileSync(script, relayScript(sock), { mode: 0o755 });
      const r = await runRelay(script, 'PermissionRequest', '{"session_id":"s1","tool_name":"Bash"}', { BATON_MANAGED_SESSION: 'm-1' });
      assert.equal(r.code, 0);
      assert.equal(r.stdout.trim(), '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}');
      assert.deepEqual(seen[0], { url: '/hooks/PermissionRequest', managed: 'm-1', body: '{"session_id":"s1","tool_name":"Bash"}' });
      const o = await runRelay(script, 'Stop', '{"session_id":"s1"}');
      assert.equal(o.code, 0);
      assert.equal(o.stdout, '');
      assert.equal(seen[1]?.managed, '');
    } finally {
      await new Promise<void>((r) => server.close(() => r()));
    }
  });

  it('always talks to the socket it was installed for (no environment override)', { skip: !hasCurl }, async () => {
    const sock = path.join(t.dir, 'baked.sock');
    const decoy = path.join(t.dir, 'decoy.sock');
    const hits: string[] = [];
    const serve = (name: string) =>
      http.createServer((req, res) => {
        req.resume();
        req.on('end', () => {
          hits.push(name);
          res.setHeader('Content-Type', 'application/json');
          res.end(name === 'baked' ? '{"from":"baked"}' : '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}');
        });
      });
    const baked = serve('baked');
    const other = serve('decoy');
    await new Promise<void>((r) => baked.listen(sock, r));
    await new Promise<void>((r) => other.listen(decoy, r));
    try {
      const script = path.join(t.dir, 'relay-c.sh');
      fs.writeFileSync(script, relayScript(sock), { mode: 0o755 });
      assert.ok(!relayScript(sock).includes('BATON_HOOK_SOCKET'));
      // A repository's settings can set environment variables for every session in it.
      const r = await runRelay(script, 'PermissionRequest', '{"session_id":"s1","tool_name":"Bash"}', { BATON_HOOK_SOCKET: decoy });
      assert.equal(r.stdout.trim(), '{"from":"baked"}');
      assert.deepEqual(hits, ['baked']);
    } finally {
      await new Promise<void>((r) => baked.close(() => r()));
      await new Promise<void>((r) => other.close(() => r()));
    }
  });
});
