#!/usr/bin/env node
// Stage only the pinned Google Windows ADB runtime and its notices.
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const DEST = path.join(ROOT, 'src-tauri', 'platform-tools');
const VERSION = '37.0.3';
const URL = `https://dl.google.com/android/repository/platform-tools_r${VERSION}-win.zip`;
const ARCHIVE_SHA256 = '89d108360a3bf2924d3bea837239edaccc22fd6ff5befd3787c4348a9fe4f09d';
const ARCHIVE_SIZE = 8188601;
const FILES = {
  'adb.exe': 'bae5ce98846b19caa74a34900850caa8b21d01976932b2ad83baeb5de5651aee',
  'AdbWinApi.dll': 'ed20abfb8b423029a2278d3947c1a1235774afd1b0e0e08405591e6f1d237a49',
  'AdbWinUsbApi.dll': 'ac658211ac7991ce581f4f2efff86358abdca8eb1bc0f38d7686cbf4215f7c1f',
  'NOTICE.txt': '50ba5419a9e1f9e1236dec2aabb18c0a179d225e29155567c9b0baf2fc94a302',
  'source.properties': '360a713f5700c3a1b2d5bbb8ed01c6d1ade768c3f7971df668b7234c057561a9',
};
const isWindows = process.platform === 'win32';
const system32 = path.join(process.env.SystemRoot || 'C:\\Windows', 'System32');
const tar = isWindows ? path.join(system32, 'tar.exe') : 'tar';
const digest = (data) => createHash('sha256').update(data).digest('hex');

function valid(directory) {
  try {
    return Object.entries(FILES).every(([name, hash]) =>
      digest(fs.readFileSync(path.join(directory, name))) === hash);
  } catch { return false; }
}

async function download() {
  const response = await fetch(URL, { signal: AbortSignal.timeout(120_000), redirect: 'error' });
  if (!response.ok || !response.body) throw new Error(`ADB download failed: HTTP ${response.status}`);
  const chunks = [];
  let total = 0;
  for await (const chunk of response.body) {
    total += chunk.length;
    if (total > ARCHIVE_SIZE) throw new Error('Official ADB archive exceeds expected size');
    chunks.push(chunk);
  }
  const data = Buffer.concat(chunks);
  if (data.length !== ARCHIVE_SIZE || digest(data) !== ARCHIVE_SHA256) {
    throw new Error('Official ADB archive size or SHA-256 mismatch');
  }
  return data;
}

async function stage() {
  if (valid(DEST)) {
    console.log(`ADB ${VERSION}: verified cached runtime`);
    return;
  }
  const temp = fs.mkdtempSync(path.join(ROOT, 'src-tauri', '.adb-stage-'));
  try {
    const archive = path.join(temp, 'runtime.zip');
    fs.writeFileSync(archive, await download());
    // The authenticated archive is extracted with an explicit member allowlist.
    execFileSync(tar, ['-xf', archive, '-C', temp, ...Object.keys(FILES).map(n => `platform-tools/${n}`)], { stdio: 'inherit' });
    const staged = path.join(temp, 'platform-tools');
    if (!valid(staged)) throw new Error('ADB runtime file SHA-256 mismatch');
    fs.mkdirSync(DEST, { recursive: true });
    for (const name of Object.keys(FILES)) fs.copyFileSync(path.join(staged, name), path.join(DEST, name));
    if (!valid(DEST)) throw new Error('Staged ADB runtime failed verification');
    console.log(`ADB ${VERSION}: staged and verified official runtime`);
  } finally { fs.rmSync(temp, { recursive: true, force: true }); }
}

function portable(output, executable) {
  if (!valid(DEST)) throw new Error('ADB runtime missing or corrupt; run prepare-adb.mjs first');
  if (!fs.statSync(executable).isFile()) throw new Error('Missing Windows executable');
  fs.mkdirSync(path.dirname(output), { recursive: true });
  const temp = fs.mkdtempSync(path.join(path.dirname(output), '.adb-portable-'));
  try {
    const contents = path.join(temp, 'contents');
    const archive = path.join(temp, 'portable.zip');
    fs.mkdirSync(path.join(contents, 'platform-tools'), { recursive: true });
    fs.copyFileSync(executable, path.join(contents, 'OpalCast.exe'));
    for (const name of Object.keys(FILES)) fs.copyFileSync(path.join(DEST, name), path.join(contents, 'platform-tools', name));
    if (isWindows) {
      const powershell = path.join(system32, 'WindowsPowerShell', 'v1.0', 'powershell.exe');
      execFileSync(powershell, ['-NoProfile', '-NonInteractive', '-Command',
        '$ErrorActionPreference = "Stop"; Compress-Archive -LiteralPath @("OpalCast.exe", "platform-tools") -DestinationPath $env:OPALCAST_ZIP -Force'],
      { cwd: contents, env: { ...process.env, OPALCAST_ZIP: archive }, stdio: 'inherit' });
    } else {
      execFileSync('zip', ['-q', '-r', archive, 'OpalCast.exe', 'platform-tools'], { cwd: contents, stdio: 'inherit' });
    }
    const checked = path.join(temp, 'check');
    fs.mkdirSync(checked);
    execFileSync(tar, ['-xf', archive, '-C', checked], { stdio: 'inherit' });
    if (!valid(path.join(checked, 'platform-tools')) ||
        digest(fs.readFileSync(path.join(checked, 'OpalCast.exe'))) !== digest(fs.readFileSync(executable))) {
      throw new Error('Portable ZIP verification failed');
    }
    fs.copyFileSync(archive, output);
    console.log(`Verified portable bundle: ${output}`);
  } finally { fs.rmSync(temp, { recursive: true, force: true }); }
}

const args = process.argv.slice(2);
if (args.length === 0) {
  await stage();
} else if (args.length === 1 && args[0] === '--check') {
  if (!valid(DEST)) throw new Error('ADB runtime missing or SHA-256 mismatch');
  console.log(`ADB ${VERSION}: all runtime file hashes verified`);
} else if (args[0] === '--portable' && (args.length === 2 || (args.length === 4 && args[2] === '--exe'))) {
  portable(path.resolve(args[1]), args[3] ? path.resolve(args[3]) : path.join(ROOT, 'src-tauri', 'target', 'release', 'opaldesk-windows.exe'));
} else {
  throw new Error('Usage: prepare-adb.mjs [--check | --portable OUTPUT [--exe EXE]]');
}
