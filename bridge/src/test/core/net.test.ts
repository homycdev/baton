import assert from 'node:assert/strict';
import fs from 'node:fs';
import type os from 'node:os';
import path from 'node:path';
import { describe, it } from 'node:test';
import {
  candidateHosts,
  isPrivateIPv4,
  isTailscaleIPv4,
  lanAddresses,
  mdnsHostName,
  parseTailscaleStatus,
  probeEnv,
  probeTailscale,
  type InterfaceMap,
} from '../../net.js';
import { tempDir } from './helpers.js';

function v4(address: string, internal = false): os.NetworkInterfaceInfo {
  return { address, family: 'IPv4', internal, netmask: '255.255.255.0', mac: '00:00:00:00:00:01', cidr: `${address}/24` };
}

function v6(address: string): os.NetworkInterfaceInfo {
  return { address, family: 'IPv6', internal: false, netmask: 'ffff:ffff:ffff:ffff::', mac: '00:00:00:00:00:01', cidr: `${address}/64`, scopeid: 0 };
}

const IFACES: InterfaceMap = {
  lo0: [v4('127.0.0.1', true)],
  docker0: [v4('172.17.0.1')],
  'br-1a2b3c': [v4('172.18.0.1')],
  vethab12: [v4('172.19.0.1')],
  utun4: [v4('100.101.102.103'), v6('fd7a:115c:a1e0::1')],
  bridge100: [v4('192.168.64.1')],
  en5: [v4('10.0.0.7')],
  en0: [v6('fe80::1'), v4('192.168.1.23')],
  llw0: [v4('169.254.10.20')],
  en7: [v4('203.0.113.9')],
};

describe('net', () => {
  it('classifies address ranges', () => {
    assert.ok(isPrivateIPv4('10.1.2.3'));
    assert.ok(isPrivateIPv4('172.16.0.1'));
    assert.ok(isPrivateIPv4('172.31.255.255'));
    assert.ok(!isPrivateIPv4('172.32.0.1'));
    assert.ok(isPrivateIPv4('192.168.0.1'));
    assert.ok(!isPrivateIPv4('169.254.1.1'));
    assert.ok(!isPrivateIPv4('8.8.8.8'));
    assert.ok(!isPrivateIPv4('not.an.ip.addr'));
    assert.ok(!isTailscaleIPv4('100.63.255.255'));
    assert.ok(isTailscaleIPv4('100.64.0.0'));
    assert.ok(isTailscaleIPv4('100.127.255.255'));
    assert.ok(!isTailscaleIPv4('100.128.0.0'));
  });

  it('prefers physical LAN interfaces and skips container/VM bridges', () => {
    assert.deepEqual(lanAddresses(IFACES), ['192.168.1.23', '10.0.0.7']);
  });

  it('orders candidates: LAN, Tailscale IP, MagicDNS name, .local', async () => {
    const hosts = await candidateHosts({
      interfaces: () => IFACES,
      hostname: () => 'Studio.local',
      tailscale: async () => ({ dnsName: 'studio.tail-abc.ts.net', ips: ['100.101.102.103'] }),
      localHostName: async () => null,
    });
    assert.deepEqual(hosts, ['192.168.1.23', '10.0.0.7', '100.101.102.103', 'studio.tail-abc.ts.net', 'Studio.local']);
  });

  it('works without Tailscale and prefers the Bonjour name for .local', async () => {
    const hosts = await candidateHosts({
      interfaces: () => ({ eth0: [v4('192.168.0.4')] }),
      hostname: () => 'box.example.com',
      tailscale: async () => {
        throw new Error('not installed');
      },
      localHostName: async () => 'Box-2',
    });
    assert.deepEqual(hosts, ['192.168.0.4', 'Box-2.local']);
  });

  it('caps the list but keeps the remote fallbacks', async () => {
    const many: InterfaceMap = {};
    for (let i = 0; i < 8; i++) many[`en${i}`] = [v4(`192.168.${i}.2`)];
    const hosts = await candidateHosts({
      interfaces: () => many,
      hostname: () => 'm',
      tailscale: async () => ({ dnsName: 'm.ts.net', ips: ['100.64.1.1'] }),
      localHostName: async () => null,
    });
    assert.equal(hosts.length, 6);
    assert.deepEqual(hosts.slice(-3), ['100.64.1.1', 'm.ts.net', 'm.local']);
  });

  it('parses tailscale status', () => {
    const ok = parseTailscaleStatus(
      JSON.stringify({ BackendState: 'Running', Self: { DNSName: 'mac.tail-1.ts.net.', TailscaleIPs: ['100.70.1.2', 'fd7a:115c:a1e0::2'] } }),
    );
    assert.deepEqual(ok, { dnsName: 'mac.tail-1.ts.net', ips: ['100.70.1.2'] });
    assert.equal(parseTailscaleStatus(JSON.stringify({ BackendState: 'Stopped', Self: {} })), null);
    assert.equal(parseTailscaleStatus('failed to connect to local tailscaled'), null);
    assert.deepEqual(parseTailscaleStatus(JSON.stringify({ Self: { DNSName: 'bad name;rm' } })), { dnsName: undefined, ips: [] });
  });

  it('builds .local names', () => {
    assert.equal(mdnsHostName('Studio.local'), 'Studio.local');
    assert.equal(mdnsHostName('studio'), 'studio.local');
    assert.equal(mdnsHostName('x', 'Bonjour-Name'), 'Bonjour-Name.local');
    assert.equal(mdnsHostName('bad_name'), null);
  });

  it('asks Tailscale in CLI mode, so a service without a terminal never opens the app', { skip: process.platform === 'win32' }, async () => {
    assert.equal(probeEnv({ PATH: '/usr/bin' }).TAILSCALE_BE_CLI, '1');
    const { dir, cleanup } = tempDir('bts-');
    // Like the macOS executable: without TAILSCALE_BE_CLI (or a terminal) it would launch the app.
    const status = JSON.stringify({ BackendState: 'Running', Self: { DNSName: 'mac.tail1234.ts.net.', TailscaleIPs: ['100.101.102.103', 'fd7a:115c:a1e0::1'] } });
    fs.writeFileSync(path.join(dir, 'tailscale'), `#!/bin/sh\n[ "$TAILSCALE_BE_CLI" = 1 ] || exit 3\nprintf '%s\\n' '${status}'\n`, { mode: 0o755 });
    const before = process.env.PATH;
    process.env.PATH = `${dir}${path.delimiter}${before ?? ''}`;
    try {
      assert.deepEqual(await probeTailscale(5000), { dnsName: 'mac.tail1234.ts.net', ips: ['100.101.102.103'] });
    } finally {
      process.env.PATH = before;
      cleanup();
    }
  });
});
