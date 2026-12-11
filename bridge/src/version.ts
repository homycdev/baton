import { readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const FALLBACK_VERSION = '0.1.0';

/** Version from this package's package.json (found by walking up from the compiled file). */
function readPackageVersion(): string {
  try {
    let dir = path.dirname(fileURLToPath(import.meta.url));
    for (let i = 0; i < 4; i++) {
      try {
        const pkg = JSON.parse(readFileSync(path.join(dir, 'package.json'), 'utf8')) as {
          name?: unknown;
          version?: unknown;
        };
        if (pkg.name === 'baton-bridge' && typeof pkg.version === 'string') return pkg.version;
      } catch {
        /* keep walking */
      }
      const parent = path.dirname(dir);
      if (parent === dir) break;
      dir = parent;
    }
  } catch {
    /* fall through */
  }
  return FALLBACK_VERSION;
}

export const BRIDGE_VERSION: string = readPackageVersion();
