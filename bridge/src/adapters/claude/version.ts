/**
 * Claude Code version helpers: parsing/comparison, the CLI on PATH, the CLI bundled with the
 * Agent SDK, and every locally installed CLI (for version-gating hook events, research E.7).
 * Everything here is read-only.
 */
import { execFile } from 'node:child_process';
import { existsSync, promises as fs, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import os from 'node:os';
import path from 'node:path';
import { isRecord, str } from './util.js';

export type VersionTuple = [number, number, number];

export function parseVersion(s: string | undefined): VersionTuple | undefined {
  if (!s) return undefined;
  const m = /(\d+)\.(\d+)\.(\d+)/.exec(s);
  return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : undefined;
}

/** Negative when a < b, 0 when equal, positive when a > b. Unparsable versions sort first. */
export function compareVersions(a: string | undefined, b: string | undefined): number {
  const x = parseVersion(a);
  const y = parseVersion(b);
  if (!x || !y) return (x ? 1 : 0) - (y ? 1 : 0);
  for (let i = 0; i < 3; i++) if (x[i] !== y[i]) return x[i] - y[i];
  return 0;
}

export function versionAtLeast(v: string | undefined, min: string): boolean {
  return parseVersion(v) !== undefined && compareVersions(v, min) >= 0;
}

/** Normalised "x.y.z" form, or undefined. */
export function normalizeVersion(v: string | undefined): string | undefined {
  const t = parseVersion(v);
  return t ? t.join('.') : undefined;
}

export function oldestVersion(versions: (string | undefined)[]): string | undefined {
  let oldest: string | undefined;
  for (const v of versions) {
    const n = normalizeVersion(v);
    if (n && (oldest === undefined || compareVersions(n, oldest) < 0)) oldest = n;
  }
  return oldest;
}

/** `claude --version` on PATH (read-only probe). Undefined when not installed. */
export function probeCliVersion(pathEnv?: string, timeoutMs = 4000): Promise<string | undefined> {
  return new Promise((resolve) => {
    try {
      execFile(
        'claude',
        ['--version'],
        {
          timeout: timeoutMs,
          windowsHide: true,
          env: { ...process.env, ...(pathEnv ? { PATH: pathEnv } : {}) },
          maxBuffer: 64 * 1024,
        },
        (err, stdout) => resolve(err ? undefined : normalizeVersion(String(stdout))),
      );
    } catch {
      resolve(undefined);
    }
  });
}

export interface SdkBundleInfo {
  /** Agent SDK package version, e.g. 0.3.341. */
  sdkVersion?: string;
  /** Claude Code version bundled with the SDK, e.g. 2.1.341. */
  cliVersion?: string;
  /** Absolute path of the platform's bundled native binary when installed. */
  binaryPath?: string;
}

let bundleCache: SdkBundleInfo | undefined;

/** Locate the SDK and its bundled native Claude Code binary the same way the SDK does. */
export function sdkBundleInfo(): SdkBundleInfo {
  if (bundleCache) return bundleCache;
  const info: SdkBundleInfo = {};
  try {
    const req = createRequire(import.meta.url);
    const main = req.resolve('@anthropic-ai/claude-agent-sdk');
    const pkg: unknown = JSON.parse(readFileSync(path.join(path.dirname(main), 'package.json'), 'utf8'));
    if (isRecord(pkg)) {
      info.sdkVersion = str(pkg.version);
      info.cliVersion = normalizeVersion(str(pkg.claudeCodeVersion));
    }
    const ext = process.platform === 'win32' ? '.exe' : '';
    const base = '@anthropic-ai/claude-agent-sdk';
    const candidates =
      process.platform === 'linux'
        ? [`${base}-linux-${process.arch}`, `${base}-linux-${process.arch}-musl`]
        : [`${base}-${process.platform}-${process.arch}`];
    for (const c of candidates) {
      try {
        const p = req.resolve(`${c}/claude${ext}`);
        if (existsSync(p)) {
          info.binaryPath = p;
          break;
        }
      } catch {
        /* not installed for this platform */
      }
    }
  } catch {
    /* SDK not resolvable */
  }
  bundleCache = info;
  return info;
}

/**
 * Versions of every Claude Code that may read ~/.claude/settings.json on this machine: the CLI on
 * PATH, the one bundled with the Agent SDK, versions recorded in the live-session registry, and the
 * Claude Desktop bundles (macOS).
 */
export async function installedCliVersions(claudeHome: string, pathEnv?: string): Promise<string[]> {
  const found = new Set<string>();
  const cli = await probeCliVersion(pathEnv);
  if (cli) found.add(cli);
  const bundled = sdkBundleInfo().cliVersion; // Baton's own sessions read the same settings
  if (bundled) found.add(bundled);
  try {
    const dir = path.join(claudeHome, 'sessions');
    for (const f of await fs.readdir(dir)) {
      if (!/^\d+\.json$/.test(f)) continue;
      try {
        const raw: unknown = JSON.parse(await fs.readFile(path.join(dir, f), 'utf8'));
        const v = isRecord(raw) ? normalizeVersion(str(raw.version)) : undefined;
        if (v) found.add(v);
      } catch {
        /* partial write or unreadable: skip */
      }
    }
  } catch {
    /* no registry */
  }
  if (process.platform === 'darwin') {
    try {
      const dir = path.join(os.homedir(), 'Library', 'Application Support', 'Claude', 'claude-code');
      for (const d of await fs.readdir(dir)) {
        const v = normalizeVersion(d);
        if (v) found.add(v);
      }
    } catch {
      /* no desktop app */
    }
  }
  return [...found];
}
