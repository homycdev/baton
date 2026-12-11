import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { renderStructuredPatch, unifiedDiff } from '../../adapters/claude/diff.js';

describe('unifiedDiff', () => {
  it('returns an empty string for equal texts', () => {
    assert.equal(unifiedDiff('a\nb\n', 'a\nb\n'), '');
  });

  it('renders a hunk with context and line numbers', () => {
    const before = ['one', 'two', 'three', 'four', 'five', 'six', 'seven'].join('\n');
    const after = ['one', 'two', 'three', 'FOUR', 'five', 'six', 'seven'].join('\n');
    assert.equal(
      unifiedDiff(before, after, { path: 'src/n.txt' }),
      '--- a/src/n.txt\n+++ b/src/n.txt\n@@ -1,7 +1,7 @@\n one\n two\n three\n-four\n+FOUR\n five\n six\n seven\n',
    );
  });

  it('splits distant changes into separate hunks', () => {
    const before = Array.from({ length: 30 }, (_, i) => `line ${i}`).join('\n');
    const after = before.replace('line 2', 'LINE 2').replace('line 27', 'LINE 27');
    const d = unifiedDiff(before, after, { path: 'x' });
    assert.equal((d.match(/^@@/gm) ?? []).length, 2);
    assert.match(d, /@@ -25,6 \+25,6 @@/);
  });

  it('marks new files', () => {
    assert.equal(unifiedDiff('', 'hello\nworld', { path: 'new.md', newFile: true }), '--- /dev/null\n+++ b/new.md\n@@ -0,0 +1,2 @@\n+hello\n+world\n');
  });

  it('keeps absolute paths unprefixed', () => {
    assert.match(unifiedDiff('a', 'b', { path: '/etc/hosts' }), /^--- \/etc\/hosts\n\+\+\+ \/etc\/hosts\n/);
  });

  it('renders structured patches from tool results', () => {
    const d = renderStructuredPatch([{ oldStart: 10, oldLines: 2, newStart: 10, newLines: 1, lines: [' keep', '-gone'] }], 'a.ts');
    assert.equal(d, '--- a/a.ts\n+++ b/a.ts\n@@ -10,2 +10 @@\n keep\n-gone\n');
  });
});
