import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import type { NetDeps, TailscaleInfo } from '../../net.js';
import type { EventFrame, MachineInfo } from '../../protocol.js';
import { TestClient, pairDevice, sleep, startTestBridge } from './helpers.js';

const HELLO = { protocol: 1, client: { name: 'Baton', version: '1.0.0', platform: 'android', device: 'Pixel 10 Pro' } };
const LAN = { address: '192.168.1.50', family: 'IPv4', internal: false, netmask: '255.255.255.0', mac: '00:11:22:33:44:55', cidr: '192.168.1.50/24' } as const;

function hostsOf(e: EventFrame): string[] {
  return (e.data as { machine: MachineInfo }).machine.hosts ?? [];
}

describe('machine addresses (MachineInfo.hosts)', () => {
  it('tells phones where the bridge can be reached and broadcasts when that changes', async () => {
    let tailscale: TailscaleInfo | null = null;
    const net: NetDeps = {
      interfaces: () => ({ en0: [LAN] }),
      hostname: () => 'testhost',
      tailscale: async () => tailscale,
      localHostName: async () => null,
    };
    // Bound to every interface: only then are the candidate addresses what phones get.
    const t = await startTestBridge({ host: '0.0.0.0', net });
    try {
      assert.deepEqual(t.bridge.machineInfo().hosts, ['192.168.1.50', 'testhost.local']);
      const { token, body } = await pairDevice(t.bridge);
      assert.deepEqual((body.machine as MachineInfo).hosts, ['192.168.1.50', 'testhost.local'], 'the pairing response carries them too');

      const c = await TestClient.connect(`ws://127.0.0.1:${t.bridge.port}/ws`, token);
      try {
        const hello = await c.call<{ machine: MachineInfo }>('hello', HELLO);
        assert.deepEqual(hello.machine.hosts, ['192.168.1.50', 'testhost.local']);

        // Tailscale comes up after pairing: connected phones learn the new addresses.
        tailscale = { ips: ['100.101.102.103'], dnsName: 'testhost.tail1234.ts.net' };
        await t.bridge.refreshHosts();
        const evt = await c.waitForEvent('machine.updated', (e) => hostsOf(e).includes('100.101.102.103'));
        assert.deepEqual(hostsOf(evt), ['192.168.1.50', '100.101.102.103', 'testhost.tail1234.ts.net', 'testhost.local']);

        // An unchanged list is not broadcast again.
        const before = c.events.filter((e) => e.event === 'machine.updated').length;
        await t.bridge.refreshHosts();
        await sleep(50);
        assert.equal(c.events.filter((e) => e.event === 'machine.updated').length, before);
      } finally {
        c.close();
      }
    } finally {
      await t.stop();
    }
  });

  it('runs one refresh at a time', async () => {
    let probes = 0;
    const t = await startTestBridge({
      host: '0.0.0.0',
      net: {
        interfaces: () => ({ en0: [LAN] }),
        hostname: () => 'testhost',
        tailscale: async () => {
          probes++;
          await sleep(20);
          return null;
        },
        localHostName: async () => null,
      },
    });
    try {
      const startProbes = probes;
      const a = t.bridge.refreshHosts();
      const b = t.bridge.refreshHosts();
      assert.equal(a, b, 'a refresh in flight is shared');
      await Promise.all([a, b]);
      assert.equal(probes - startProbes, 1);
    } finally {
      await t.stop();
    }
  });

  it('reports only the bound address when bound to one', async () => {
    const t = await startTestBridge();
    try {
      assert.deepEqual(t.bridge.machineInfo().hosts, ['127.0.0.1']);
    } finally {
      await t.stop();
    }
  });
});
