import path from 'node:path';
import type { Risk } from './protocol.js';

/** Heuristic risk label for a shell command (see docs/PROTOCOL.md §5.3). */
export function commandRisk(command: string, cwd?: string): Risk {
  const c = ` ${command.replace(/\s+/g, ' ').trim()} `;
  const high: RegExp[] = [
    /\bsudo\b/,
    /\brm\s+(-[a-zA-Z]*[rR][a-zA-Z]*|--recursive)\b/,
    /\bgit\s+push\b.*(\s--force\b|\s-f\b|\s--force-with-lease\b)/,
    /\bgit\s+reset\s+--hard\b/,
    /\bgit\s+clean\s+-[a-zA-Z]*f/,
    /\bgit\s+branch\s+-D\b/,
    /\b(curl|wget)\b[^|]*\|\s*(sudo\s+)?(sh|bash|zsh|python3?)\b/,
    /\bchmod\s+-R\b/,
    /\bchown\s+-R\b/,
    /\bmkfs(\.\w+)?\b/,
    /\bdd\s+if=/,
    /\b(drop|truncate)\s+(table|database|schema)\b/i,
    /\bkubectl\s+(delete|drain|apply)\b/,
    /\bterraform\s+(apply|destroy)\b/,
    /\bdocker\s+(system\s+prune|rm\s+-f|volume\s+rm)\b/,
    /\bnpm\s+publish\b/,
    /:\(\)\s*\{\s*:\|:&\s*\};:/,
    />\s*\/dev\/(sd|disk|nvme)/,
    /\bshutdown\b|\breboot\b/,
  ];
  if (high.some((r) => r.test(c))) return 'high';
  if (cwd && writesOutside(command, cwd)) return 'high';

  const low: RegExp[] = [
    /^\s*(ls|ll|la|pwd|cat|head|tail|less|wc|file|stat|which|whoami|date|echo|env|printenv|tree|du|df)\b/,
    /^\s*(grep|rg|ag|fd|find|jq|yq|sort|uniq|cut|awk|sed\s+-n)\b/,
    /^\s*git\s+(status|log|diff|show|branch|remote|rev-parse|blame|ls-files|describe|tag\s*$)\b/,
    /^\s*(node|python3?|ruby|go|cargo|rustc|java|npm|pnpm|yarn)\s+(-v|--version)\b/,
    /^\s*(npm|pnpm|yarn)\s+(ls|list|view|outdated|run\s+(lint|typecheck|test))\b/,
  ];
  const segments = command.split(/&&|\|\||;|\|/).map((s) => s.trim()).filter(Boolean);
  if (segments.length > 0 && segments.every((s) => low.some((r) => r.test(s)))) return 'low';
  return 'medium';
}

function writesOutside(command: string, cwd: string): boolean {
  // Redirections or rm/mv/cp targets with absolute paths outside cwd.
  const targets = [...command.matchAll(/(?:>>?|\brm\b[^;&|]*?|\bmv\b[^;&|]*?|\bcp\b[^;&|]*?)\s+((?:\/|~\/)[^\s;&|]+)/g)].map(
    (m) => m[1],
  );
  return targets.some((t) => {
    if (t.startsWith('/dev/null') || t.startsWith('/tmp/') || t.startsWith('/private/tmp/')) return false;
    const abs = t.startsWith('~/') ? t : path.resolve(cwd, t);
    return !abs.startsWith(path.resolve(cwd) + path.sep);
  });
}

/** Risk for a file write/edit at `filePath`. */
export function editRisk(filePath: string | undefined, cwd?: string): Risk {
  if (!filePath) return 'medium';
  if (!cwd) return 'medium';
  const abs = path.resolve(cwd, filePath);
  const root = path.resolve(cwd);
  if (abs !== root && !abs.startsWith(root + path.sep)) return 'high';
  if (/(^|\/)\.(env|ssh|aws|gnupg)(\/|$)|id_rsa|\.pem$|credentials/i.test(abs)) return 'high';
  return 'medium';
}

/** Risk for a non-shell tool by name. */
export function toolRisk(toolName: string): Risk {
  const n = toolName.toLowerCase();
  if (/^(read|glob|grep|ls|websearch|webfetch|todowrite|todoread|notebookread|bashoutput|tasklist|taskget)$/.test(n)) return 'low';
  if (/^(killshell|killbash)$/.test(n)) return 'medium';
  return 'medium';
}
