import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import {
  SERVICE_LABEL,
  ensureInPath,
  isEphemeralDir,
  launchdPlist,
  loginShellPath,
  parseLaunchctlPrint,
  parseMarkedPath,
  parseSystemctlShow,
  reloadLaunchAgent,
  stableNodePath,
  systemdUnit,
  type CommandResult,
  type ServiceSpec,
} from '../../service.js';

const SPEC: ServiceSpec = {
  nodePath: '/Users/me/.nvm/versions/node/v25.1.0/bin/node',
  cliPath: '/Users/me/src/baton & co/bridge/dist/cli.js',
  pathEnv: '/opt/homebrew/bin:/usr/bin:/bin',
  logFile: '/Users/me/.baton/logs/bridge.log',
  env: { BATON_HOME: '/Users/me/.baton-dev' },
};

describe('launchd plist', () => {
  const plist = launchdPlist(SPEC);

  it('runs node + cli + start at load and keeps it alive', () => {
    assert.ok(plist.startsWith('<?xml version="1.0" encoding="UTF-8"?>'));
    assert.match(plist, new RegExp(`<key>Label</key>\\s*<string>${SERVICE_LABEL.replace(/\./g, '\\.')}</string>`));
    assert.match(
      plist,
      /<key>ProgramArguments<\/key>\s*<array>\s*<string>\/Users\/me\/\.nvm\/versions\/node\/v25\.1\.0\/bin\/node<\/string>\s*<string>\/Users\/me\/src\/baton &amp; co\/bridge\/dist\/cli\.js<\/string>\s*<string>start<\/string>\s*<\/array>/,
    );
    assert.match(plist, /<key>RunAtLoad<\/key>\s*<true\/>/);
    assert.match(plist, /<key>KeepAlive<\/key>\s*<true\/>/);
  });

  it('captures PATH, BATON_HOME and log files', () => {
    assert.match(plist, /<key>PATH<\/key>\s*<string>\/opt\/homebrew\/bin:\/usr\/bin:\/bin<\/string>/);
    assert.match(plist, /<key>BATON_HOME<\/key>\s*<string>\/Users\/me\/\.baton-dev<\/string>/);
    assert.match(plist, /<key>BATON_SERVICE<\/key>\s*<string>launchd<\/string>/);
    assert.match(plist, /<key>StandardOutPath<\/key>\s*<string>\/Users\/me\/\.baton\/logs\/bridge\.log<\/string>/);
    assert.match(plist, /<key>StandardErrorPath<\/key>\s*<string>\/Users\/me\/\.baton\/logs\/bridge\.log<\/string>/);
  });

  it('is balanced XML with escaped values', () => {
    for (const tag of ['dict', 'array', 'plist']) {
      assert.equal(plist.split(`<${tag}`).length, plist.split(`</${tag}>`).length, tag);
    }
    assert.ok(!/&(?!amp;|lt;|gt;|quot;|apos;)/.test(plist));
    assert.ok(launchdPlist({ ...SPEC, pathEnv: '/a<b>' }).includes('/a&lt;b&gt;'));
  });
});

describe('systemd unit', () => {
  const unit = systemdUnit({ ...SPEC, pathEnv: '/home/me/100%/bin:/usr/bin' });

  it('quotes ExecStart, escapes specifiers and restarts on exit', () => {
    assert.match(unit, /^ExecStart="\/Users\/me\/\.nvm\/versions\/node\/v25\.1\.0\/bin\/node" "\/Users\/me\/src\/baton & co\/bridge\/dist\/cli\.js" "start"$/m);
    assert.match(unit, /^Environment="PATH=\/home\/me\/100%%\/bin:\/usr\/bin"$/m);
    assert.match(unit, /^Environment="BATON_HOME=\/Users\/me\/\.baton-dev"$/m);
    assert.match(unit, /^Environment="BATON_SERVICE=systemd"$/m);
    assert.match(unit, /^Restart=always$/m);
    assert.match(unit, /^StandardOutput=append:\/Users\/me\/\.baton\/logs\/bridge\.log$/m);
    assert.match(unit, /^WantedBy=default\.target$/m);
    assert.match(systemdUnit({ ...SPEC, cliPath: '/a "quoted" \\path' }), /"\/a \\"quoted\\" \\\\path"/);
  });
});

describe('service helpers', () => {
  it('extracts PATH printed by a chatty login shell', () => {
    assert.equal(parseMarkedPath('Welcome!\n__BATON_PATH__/a:/b__BATON_PATH__\nbye'), '/a:/b');
    assert.equal(parseMarkedPath('no markers'), null);
    assert.equal(ensureInPath('/usr/bin:/bin', '/opt/node/bin'), '/opt/node/bin:/usr/bin:/bin');
    assert.equal(ensureInPath('/opt/node/bin:/bin', '/opt/node/bin'), '/opt/node/bin:/bin');
  });

  it('asks the login shell for PATH through an injected runner', async () => {
    const calls: string[][] = [];
    const p = await loginShellPath(async (cmd, args) => {
      calls.push([cmd, ...args]);
      return { code: 0, stdout: 'motd\n__BATON_PATH__/x/bin:/usr/bin__BATON_PATH__', stderr: '' };
    });
    assert.equal(p, '/x/bin:/usr/bin');
    assert.equal(calls.length, 1);
    assert.equal(calls[0]![1], '-ilc');
  });

  it('points the service at a node path that survives upgrades', () => {
    const CELLAR = '/opt/homebrew/Cellar/node/25.1.0_1/bin/node';
    const links: Record<string, string> = {
      [CELLAR]: CELLAR,
      '/opt/homebrew/bin': '/opt/homebrew/bin',
      '/opt/homebrew/bin/node': CELLAR,
      '/usr/local/bin': '/usr/local/bin',
      '/usr/local/bin/node': '/usr/local/Cellar/node/20.0.0/bin/node',
      '/usr/bin': '/usr/bin',
      '/Users/me/.volta/bin': '/Users/me/.volta/bin',
      '/Users/me/.volta/bin/node': '/Users/me/.volta/bin/volta-shim',
    };
    const realpath = (p: string): string => {
      const r = links[p];
      if (!r) throw Object.assign(new Error(`ENOENT: ${p}`), { code: 'ENOENT' });
      return r;
    };
    // Homebrew: the versioned Cellar binary is replaced by the PATH symlink that resolves to it.
    assert.equal(stableNodePath(CELLAR, '/Users/me/.volta/bin:/usr/local/bin:relative:/opt/homebrew/bin:/usr/bin', realpath), '/opt/homebrew/bin/node');
    assert.equal(stableNodePath(CELLAR, '/opt/homebrew/bin/:/usr/bin', realpath), '/opt/homebrew/bin/node', 'a trailing slash is fine');
    // nvm and friends: the running binary is on PATH itself.
    const NVM = '/Users/me/.nvm/versions/node/v25.1.0/bin/node';
    links[NVM] = NVM;
    assert.equal(stableNodePath(NVM, '/Users/me/.nvm/versions/node/v25.1.0/bin:/opt/homebrew/bin', realpath), NVM);
    // fnm: PATH starts with a per-shell link to the version, which a reboot or cleanup removes.
    const FNM = '/home/me/.local/share/fnm/node-versions/v22.11.0/installation';
    links[`${FNM}/bin/node`] = `${FNM}/bin/node`;
    links['/run/user/1000/fnm_multishells/4242_1702400000000/bin'] = `${FNM}/bin`;
    links['/run/user/1000/fnm_multishells/4242_1702400000000/bin/node'] = `${FNM}/bin/node`;
    assert.equal(stableNodePath(`${FNM}/bin/node`, '/run/user/1000/fnm_multishells/4242_1702400000000/bin:/usr/bin', realpath, {}), `${FNM}/bin/node`);
    // Homebrew keg-only node@22: its opt link is the stable name (there is no /opt/homebrew/bin/node).
    const KEG = '/opt/homebrew/Cellar/node@22/22.21.1/bin/node';
    links[KEG] = KEG;
    links['/opt/homebrew/opt/node@22/bin'] = '/opt/homebrew/Cellar/node@22/22.21.1/bin';
    links['/opt/homebrew/opt/node@22/bin/node'] = KEG;
    assert.equal(stableNodePath(KEG, '/opt/homebrew/opt/node@22/bin:/usr/bin', realpath, {}), '/opt/homebrew/opt/node@22/bin/node');
    // A real directory wins over a linked one that reaches the same binary.
    links['/opt/homebrew/opt/node/bin'] = '/opt/homebrew/Cellar/node/25.1.0_1/bin';
    links['/opt/homebrew/opt/node/bin/node'] = CELLAR;
    assert.equal(stableNodePath(CELLAR, '/opt/homebrew/opt/node/bin:/opt/homebrew/bin', realpath, {}), '/opt/homebrew/bin/node');
    // A link under the session's runtime folder does not last either.
    links['/var/run/user/501/nodes/bin'] = '/opt/homebrew/Cellar/node@22/22.21.1/bin';
    links['/var/run/user/501/nodes/bin/node'] = KEG;
    assert.equal(stableNodePath(KEG, '/var/run/user/501/nodes/bin', realpath, { XDG_RUNTIME_DIR: '/var/run/user/501' }), KEG);
    assert.equal(isEphemeralDir('/home/me/.local/state/fnm_multishells/1_2/bin', {}), true);
    assert.equal(isEphemeralDir('/run/user/1000/x/bin', {}), true);
    assert.equal(isEphemeralDir('/opt/homebrew/opt/node@22/bin', {}), false);
    // Nothing on PATH resolves to it, or it cannot be resolved at all.
    assert.equal(stableNodePath(CELLAR, '/usr/local/bin:/usr/bin', realpath), CELLAR);
    assert.equal(stableNodePath('/gone/node', '/opt/homebrew/bin', realpath), '/gone/node');
  });

  it('reloads the LaunchAgent only after the old instance is gone, retrying a failed bootstrap', async () => {
    const calls: string[] = [];
    let printsWhileLoaded = 2;
    let bootstrapFailures = 1;
    const ok: CommandResult = { code: 0, stdout: '', stderr: '' };
    const run = async (cmd: string, args: string[]): Promise<CommandResult> => {
      calls.push(`${cmd} ${args[0]}`);
      if (args[0] === 'print') return printsWhileLoaded-- > 0 ? ok : { code: 113, stdout: '', stderr: 'Could not find service' };
      if (args[0] === 'bootstrap' && bootstrapFailures-- > 0) return { code: 5, stdout: '', stderr: 'Bootstrap failed: 5: Input/output error' };
      return ok;
    };
    await reloadLaunchAgent('/x/dev.baton.bridge.plist', run, { target: 'gui/501', pollMs: 1 });
    assert.deepEqual(calls, [
      'launchctl bootout',
      'launchctl print',
      'launchctl print',
      'launchctl print',
      'launchctl bootstrap',
      'launchctl bootstrap',
    ]);
  });

  it('reports a bootstrap that keeps failing', async () => {
    const run = async (_cmd: string, args: string[]): Promise<CommandResult> =>
      args[0] === 'bootstrap'
        ? { code: 5, stdout: '', stderr: 'Bootstrap failed: 5: Input/output error' }
        : { code: args[0] === 'print' ? 113 : 0, stdout: '', stderr: '' };
    await assert.rejects(reloadLaunchAgent('/x/dev.baton.bridge.plist', run, { target: 'gui/501', pollMs: 1 }), /Input\/output error/);
  });

  it('parses launchctl print and systemctl show', () => {
    assert.deepEqual(parseLaunchctlPrint('gui/501/dev.baton.bridge = {\n\tstate = running\n\tpid = 4242\n}'), { running: true, pid: 4242 });
    assert.deepEqual(parseLaunchctlPrint('\tstate = not running\n'), { running: false, pid: undefined });
    assert.deepEqual(parseSystemctlShow('ActiveState=active\nMainPID=99\nLoadState=loaded\n'), { loaded: true, running: true, pid: 99 });
    assert.deepEqual(parseSystemctlShow('ActiveState=inactive\nMainPID=0\nLoadState=not-found\n'), { loaded: false, running: false, pid: undefined });
  });
});
