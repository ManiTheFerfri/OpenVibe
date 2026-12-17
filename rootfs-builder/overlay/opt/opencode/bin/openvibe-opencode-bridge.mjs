#!/usr/local/bin/node
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { spawn } from 'node:child_process';

const BRIDGE_DIR = process.env.OPENVIBE_BRIDGE_DIR || '/run/openvibe-bridge';
const PID_FILE = path.join(BRIDGE_DIR, 'guest_root.pid');
const SOCK_PATH = path.join(BRIDGE_DIR, 'opencode.sock');
const OPENCODE_BIN = process.env.OPENVIBE_OPENCODE_BIN || '/opt/opencode/bin/opencode';
const LIFELINE_FD = Number.parseInt(process.env.OPENVIBE_LIFELINE_FD || '3', 10);

function readSelfStartTime() {
  const raw = fs.readFileSync('/proc/self/stat', 'utf8');
  const rparen = raw.lastIndexOf(')');
  if (rparen === -1) return '0';
  // Field 3 ('state') is index 0 after ') '; field 22 ('starttime') is index 19.
  const tailFields = raw.slice(rparen + 2).trim().split(/\s+/);
  return tailFields[19] || '0';
}

function writeGuestPidAtomic() {
  fs.mkdirSync(BRIDGE_DIR, { recursive: true, mode: 0o700 });
  const tmpPath = path.join(BRIDGE_DIR, `.guest_root.pid.tmp.${process.pid}`);
  const payload = JSON.stringify({
    pid: process.pid,
    starttime: readSelfStartTime(),
  }) + '\n';
  fs.writeFileSync(tmpPath, payload, { mode: 0o600 });
  fs.renameSync(tmpPath, PID_FILE);
}

function removeSocketQuietly() {
  try {
    fs.unlinkSync(SOCK_PATH);
  } catch (err) {
    if (err && err.code !== 'ENOENT') {
      process.stderr.write(`[openvibe-bridge] unlink warning: ${err.message}\n`);
    }
  }
}

writeGuestPidAtomic();
removeSocketQuietly();

const child = spawn(
  OPENCODE_BIN,
  ['serve', '--stdio', '--hostname', '127.0.0.1', '--port', '0'],
  {
    stdio: ['pipe', 'pipe', 'inherit'],
    env: process.env,
  },
);

let server = null;
let lifelineStream = null;
let shuttingDown = false;

function shutdown(code) {
  if (shuttingDown) return;
  shuttingDown = true;
  if (lifelineStream) {
    try { lifelineStream.destroy(); } catch (_) {}
  }
  if (server) {
    try { server.close(); } catch (_) {}
  }
  removeSocketQuietly();
  if (child && !child.killed) {
    try { child.kill('SIGTERM'); } catch (_) {}
    setTimeout(() => {
      try { child.kill('SIGKILL'); } catch (_) {}
      process.exit(code);
    }, 300);
    return;
  }
  process.exit(code);
}

process.on('SIGTERM', () => shutdown(0));
process.on('SIGINT', () => shutdown(0));

// Watch inherited Zone-1 lifeline pipe FD so JVM crash/kill terminates guest cleanly.
try {
  fs.fstatSync(LIFELINE_FD);
  lifelineStream = fs.createReadStream('', { fd: LIFELINE_FD, autoClose: false });
  lifelineStream.on('end', () => shutdown(0));
  lifelineStream.on('close', () => shutdown(0));
  lifelineStream.on('error', () => shutdown(0));
  lifelineStream.resume();
} catch (_) {
  // Lifeline FD not inherited (e.g., manual CLI diagnostic run).
}

function bindUnixBridge(targetPort) {
  server = net.createServer((unixClient) => {
    const tcpUpstream = net.connect({ host: '127.0.0.1', port: targetPort });
    unixClient.pipe(tcpUpstream);
    tcpUpstream.pipe(unixClient);
    const abortPair = () => {
      unixClient.destroy();
      tcpUpstream.destroy();
    };
    unixClient.on('error', abortPair);
    tcpUpstream.on('error', abortPair);
  });

  server.on('error', (err) => {
    process.stderr.write(`[openvibe-bridge] socket error: ${err.message}\n`);
    shutdown(1);
  });

  server.listen(SOCK_PATH, () => {
    try {
      fs.chmodSync(SOCK_PATH, 0o600);
    } catch (err) {
      process.stderr.write(`[openvibe-bridge] chmod 0600 failed: ${err.message}\n`);
      shutdown(1);
      return;
    }
    process.stdout.write(JSON.stringify({ bridge: 'ready', sock: SOCK_PATH, port: targetPort }) + '\n');
  });
}

let stdoutBuf = '';
let bound = false;

child.stdout.setEncoding('utf8');
child.stdout.on('data', (chunk) => {
  stdoutBuf += chunk;
  let nl;
  while ((nl = stdoutBuf.indexOf('\n')) !== -1) {
    const line = stdoutBuf.slice(0, nl).trim();
    stdoutBuf = stdoutBuf.slice(nl + 1);
    if (!line) continue;
    process.stdout.write(line + '\n');
    if (!bound) {
      try {
        const parsed = JSON.parse(line);
        if (parsed && typeof parsed.url === 'string') {
          const parsedUrl = new URL(parsed.url);
          const port = Number.parseInt(parsedUrl.port, 10);
          if (port > 0 && port <= 65535) {
            bound = true;
            bindUnixBridge(port);
          }
        }
      } catch (_) {
        // Non-JSON status output from opencode stdout; forward and continue.
      }
    }
  }
});

child.on('error', (err) => {
  process.stderr.write(`[openvibe-bridge] failed to spawn opencode: ${err.message}\n`);
  shutdown(1);
});

child.on('exit', (code, signal) => {
  if (!shuttingDown) {
    const exitCode = typeof code === 'number' ? code : (signal ? 128 : 1);
    shutdown(exitCode);
  }
});
