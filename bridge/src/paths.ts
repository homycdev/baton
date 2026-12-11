import os from 'node:os';
import path from 'node:path';

/** Every file and socket the bridge owns, all under one home directory (`~/.baton` by default). */
export interface BatonPaths {
  home: string;
  configFile: string;
  tlsDir: string;
  certFile: string;
  keyFile: string;
  runDir: string;
  hookSocket: string;
  controlSocket: string;
  binDir: string;
  hookScript: string;
  logsDir: string;
  logFile: string;
  /** Fan-out membership and worktrees per session (PROTOCOL §6), 0600. */
  sessionMetaFile: string;
  /** Git worktrees of isolated fan-out runs (`<repo>-<group8>-<index>`). */
  worktreesDir: string;
}

function expandHome(p: string): string {
  if (p === '~') return os.homedir();
  if (p.startsWith('~/')) return path.join(os.homedir(), p.slice(2));
  return p;
}

/** `$BATON_HOME` (tests, multiple bridges) or `~/.baton`. */
export function resolveBatonHome(env: NodeJS.ProcessEnv = process.env): string {
  const override = env.BATON_HOME?.trim();
  if (override) return path.resolve(expandHome(override));
  return path.join(os.homedir(), '.baton');
}

export function batonPaths(home: string = resolveBatonHome()): BatonPaths {
  const tlsDir = path.join(home, 'tls');
  const runDir = path.join(home, 'run');
  const binDir = path.join(home, 'bin');
  const logsDir = path.join(home, 'logs');
  return {
    home,
    configFile: path.join(home, 'config.json'),
    tlsDir,
    certFile: path.join(tlsDir, 'cert.pem'),
    keyFile: path.join(tlsDir, 'key.pem'),
    runDir,
    hookSocket: path.join(runDir, 'hook.sock'),
    controlSocket: path.join(runDir, 'control.sock'),
    binDir,
    hookScript: path.join(binDir, 'baton-hook'),
    logsDir,
    logFile: path.join(logsDir, 'bridge.log'),
    sessionMetaFile: path.join(home, 'session-meta.json'),
    worktreesDir: path.join(home, 'worktrees'),
  };
}

/** Replace the home directory prefix with `~` for display. */
export function tildify(p: string): string {
  const home = os.homedir();
  if (p === home) return '~';
  return p.startsWith(home + path.sep) ? '~' + p.slice(home.length) : p;
}
