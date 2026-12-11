import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import {
  SERVICE_LABEL,
  ensureInPath,
  launchdPlist,
  loginShellPath,
  parseLaunchctlPrint,
  parseMarkedPath,
  parseSystemctlShow,
  systemdUnit,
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

  it('parses launchctl print and systemctl show', () => {
    assert.deepEqual(parseLaunchctlPrint('gui/501/dev.baton.bridge = {\n\tstate = running\n\tpid = 4242\n}'), { running: true, pid: 4242 });
    assert.deepEqual(parseLaunchctlPrint('\tstate = not running\n'), { running: false, pid: undefined });
    assert.deepEqual(parseSystemctlShow('ActiveState=active\nMainPID=99\nLoadState=loaded\n'), { loaded: true, running: true, pid: 99 });
    assert.deepEqual(parseSystemctlShow('ActiveState=inactive\nMainPID=0\nLoadState=not-found\n'), { loaded: false, running: false, pid: undefined });
  });
});
