import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { ensureDirSync, errnoCode } from './fsutil.js';

/** sun_path is 104 bytes on macOS/BSD and 108 on Linux, including the terminating NUL. */
const MAX_SOCKET_PATH = process.platform === 'linux' ? 107 : 103;

export class SocketInUseError extends Error {
  constructor(readonly socketPath: string) {
    super(`Another Baton bridge is already running (${socketPath} is in use)`);
    this.name = 'SocketInUseError';
  }
}

/** Resolve true when something accepts connections on `socketPath`. */
export function isSocketLive(socketPath: string, timeoutMs = 1000): Promise<boolean> {
  return new Promise((resolve) => {
    const sock = net.connect(socketPath);
    const done = (live: boolean): void => {
      clearTimeout(timer);
      sock.removeAllListeners();
      sock.on('error', () => undefined);
      sock.destroy();
      resolve(live);
    };
    const timer = setTimeout(() => done(true), timeoutMs); // accepted but silent: assume live
    sock.once('connect', () => done(true));
    sock.once('error', () => done(false));
  });
}

/**
 * Prepare `socketPath` for listening: private parent directory (0700), clear a stale socket left by a
 * crashed bridge, and refuse when a live process still owns it.
 */
export async function prepareSocketPath(socketPath: string): Promise<void> {
  if (Buffer.byteLength(socketPath) > MAX_SOCKET_PATH) {
    throw new Error(
      `Socket path is too long (${Buffer.byteLength(socketPath)} bytes, max ${MAX_SOCKET_PATH}): ${socketPath}. Point BATON_HOME at a shorter directory.`,
    );
  }
  ensureDirSync(path.dirname(socketPath), 0o700);
  let st: fs.Stats;
  try {
    st = fs.lstatSync(socketPath);
  } catch (e) {
    if (errnoCode(e) === 'ENOENT') return;
    throw e;
  }
  if (!st.isSocket()) throw new Error(`${socketPath} exists and is not a socket; remove it and try again`);
  if (await isSocketLive(socketPath)) throw new SocketInUseError(socketPath);
  try {
    fs.unlinkSync(socketPath);
  } catch (e) {
    if (errnoCode(e) !== 'ENOENT') throw e;
  }
}

/** Identity of a listening socket file, to avoid deleting a socket another process created later. */
export interface SocketHandle {
  path: string;
  dev: number;
  ino: number;
}

/** Listen on a Unix socket with mode 0600 inside a 0700 directory. */
export async function listenUnix(server: net.Server, socketPath: string): Promise<SocketHandle> {
  await prepareSocketPath(socketPath);
  await new Promise<void>((resolve, reject) => {
    const onError = (e: Error): void => {
      server.off('listening', onListening);
      reject(errnoCode(e) === 'EADDRINUSE' ? new SocketInUseError(socketPath) : e);
    };
    const onListening = (): void => {
      server.off('error', onError);
      resolve();
    };
    server.once('error', onError);
    server.once('listening', onListening);
    server.listen(socketPath);
  });
  fs.chmodSync(socketPath, 0o600);
  const st = fs.statSync(socketPath);
  return { path: socketPath, dev: st.dev, ino: st.ino };
}

/** Remove the socket file if it is still the one we created. */
export function removeSocket(handle: SocketHandle | undefined): void {
  if (!handle) return;
  try {
    const st = fs.lstatSync(handle.path);
    if (st.isSocket() && st.dev === handle.dev && st.ino === handle.ino) fs.unlinkSync(handle.path);
  } catch {
    /* already gone */
  }
}

/** Close a server, resolving even if it was not listening. */
export function closeServer(server: net.Server): Promise<void> {
  return new Promise((resolve) => {
    if (!server.listening) {
      resolve();
      return;
    }
    server.close(() => resolve());
  });
}
