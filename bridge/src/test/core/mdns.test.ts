import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { MdnsAdvertiser, instanceName, txtRecord, type BonjourLike } from '../../mdns.js';

const FP = '0123456789abcdef'.repeat(4);

class FakeBonjour implements BonjourLike {
  published: Parameters<BonjourLike['publish']>[0][] = [];
  unpublished = 0;
  destroyed = 0;
  publish(opts: Parameters<BonjourLike['publish']>[0]) {
    this.published.push(opts);
    return {};
  }
  unpublishAll(cb?: () => void) {
    this.unpublished++;
    cb?.();
  }
  destroy(cb?: () => void) {
    this.destroyed++;
    cb?.();
  }
}

describe('mDNS', () => {
  it('builds the TXT record of docs/PROTOCOL.md §1.1', () => {
    assert.deepEqual(txtRecord({ machineId: 'm_abc', name: 'Studio', fingerprint: FP.toUpperCase() }), {
      id: 'm_abc',
      name: 'Studio',
      fp: '0123456789abcdef',
      v: '1',
    });
  });

  it('makes unique instance names of at most 63 bytes', () => {
    assert.equal(instanceName('Studio', 'm_0011aabb'), 'Studio (aabb)');
    assert.equal(instanceName('my.host', 'm_00112233'), 'my-host (2233)');
    const long = instanceName('ü'.repeat(80), 'm_00112233');
    assert.ok(Buffer.byteLength(long) <= 63);
    assert.ok(long.endsWith(' (2233)'));
  });

  it('publishes _baton._tcp and tears down on stop', async () => {
    const fake = new FakeBonjour();
    const ad = new MdnsAdvertiser({
      machineId: 'm_00112233',
      name: 'Studio',
      port: 22866,
      fingerprint: FP,
      hostname: 'Studio.local',
      createBonjour: () => fake,
      interfaces: () => ({}),
    });
    ad.start();
    assert.equal(fake.published.length, 1);
    const p = fake.published[0]!;
    assert.equal(p.type, 'baton');
    assert.equal(p.protocol, 'tcp');
    assert.equal(p.port, 22866);
    assert.equal(p.host, 'Studio.local');
    assert.equal(p.txt?.fp, '0123456789abcdef');
    await ad.stop();
    assert.equal(fake.unpublished, 1);
    assert.equal(fake.destroyed, 1);
  });

  it('never throws when multicast is unavailable', async () => {
    const ad = new MdnsAdvertiser({
      machineId: 'm_1',
      name: 'x',
      port: 1,
      fingerprint: FP,
      createBonjour: (onError) => {
        onError(new Error('EADDRINUSE'));
        throw new Error('no multicast here');
      },
      interfaces: () => ({}),
    });
    assert.doesNotThrow(() => ad.start());
    await ad.stop();
  });

  it('re-announces when the IPv4 addresses change', async () => {
    const created: FakeBonjour[] = [];
    let ip = '192.168.1.2';
    const ad = new MdnsAdvertiser({
      machineId: 'm_1',
      name: 'x',
      port: 1,
      fingerprint: FP,
      watchIntervalMs: 15,
      createBonjour: () => {
        const b = new FakeBonjour();
        created.push(b);
        return b;
      },
      interfaces: () => ({ en0: [{ address: ip, family: 'IPv4', internal: false, netmask: '', mac: '', cidr: null }] }),
    });
    ad.start();
    await new Promise((r) => setTimeout(r, 40));
    assert.equal(created.length, 1);
    ip = '192.168.1.3';
    for (let i = 0; i < 50 && created.length < 2; i++) await new Promise((r) => setTimeout(r, 10));
    assert.equal(created.length, 2);
    assert.equal(created[0]!.destroyed, 1);
    await ad.stop();
  });
});
