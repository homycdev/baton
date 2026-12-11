/** Filesystem accelerators: lock-dir changes (debounced) and rollout writes in today's directory. */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { describe, it } from 'node:test';
import { sessionsDayDir } from '../../adapters/codex/rollout.js';
import { CodexWatchers } from '../../adapters/codex/watchers.js';
import { T1, tempDir, tick, waitFor } from './helpers.js';

describe('codex watchers', () => {
  it('report lock changes (debounced) and rollout writes; directories created later are picked up by refresh()', async () => {
    const { dir, cleanup } = tempDir('bcw-');
    let lockEvents = 0;
    const rollouts: string[] = [];
    const w = new CodexWatchers(dir, { onLockChange: () => lockEvents++, onRolloutChange: (id) => rollouts.push(id) });
    try {
      // Nothing exists yet: refresh() is a no-op, not an error.
      w.refresh();
      const lockDir = path.join(dir, 'thread-writer-locks');
      const day = sessionsDayDir(dir, new Date());
      fs.mkdirSync(lockDir, { recursive: true });
      fs.mkdirSync(day, { recursive: true });
      w.refresh();
      await tick(50);

      for (let i = 0; i < 5; i++) fs.writeFileSync(path.join(lockDir, `${T1}.lock`), String(i));
      await waitFor(() => lockEvents >= 1, 3000, 'lock event');
      await tick(400);
      assert.equal(lockEvents, 1, 'a burst of changes is one event');

      fs.writeFileSync(path.join(day, `rollout-2026-12-11T10-00-00-${T1}.jsonl`), '{}\n');
      fs.writeFileSync(path.join(day, 'notes.txt'), 'x');
      await waitFor(() => rollouts.includes(T1), 3000, 'rollout event');
      assert.ok(rollouts.every((id) => id === T1));
    } finally {
      w.dispose();
      cleanup();
    }
    const before = lockEvents;
    await tick(300);
    assert.equal(lockEvents, before, 'no events after dispose');
  });
});
