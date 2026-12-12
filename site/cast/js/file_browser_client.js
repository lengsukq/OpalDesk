/**
 * OpalDesk Remote File Browser, 3-Tab Storage Analyzer & Wireless APK Installer Client.
 * Pure OPD1 v1.2/v1.3 RPC & streaming transfer state machine (`0x33/0x1B/0x1C/0x34/0x1D/0x28/0x13`).
 * Zero DOM or Tauri dependencies — works identically on Windows Tauri Desktop & Web Cast.
 */

import {
  TYPE_FILE_OP_REQUEST,
  TYPE_FILE_OP_RESPONSE,
  TYPE_FILE_PULL_CHUNK,
  TYPE_APK_INSTALL_REQUEST,
  TYPE_APK_INSTALL_STATUS,
  TYPE_FILE_TRANSFER_CHUNK,
  TYPE_FILE_TRANSFER_ACK,
  FILE_FLAG_START,
  FILE_FLAG_DATA,
  FILE_FLAG_END,
  FILE_FLAG_ABORT,
  encodeFileOpRequest,
  decodeFileOpResponse,
  decodeFilePullChunk,
  encodeApkInstallRequest,
  decodeApkInstallStatus,
  encodeFileTransferChunk,
  decodeFileTransferAck,
  inferApkFormat,
} from './protocol.js';

export const DEFAULT_REMOTE_ROOT = '/sdcard';
export const DEFAULT_DIRECT_OPEN_MAX_MB = 10;
export const MAX_DIRECT_OPEN_MAX_MB = 200;
export const DIRECT_OPEN_MAX_MB_OPTIONS = Object.freeze([0, 5, 10, 25, 50, 100]);

const UNSAFE_DIRECT_OPEN_EXTS = new Set([
  'app', 'command', 'tool', 'pkg', 'dmg', 'sh', 'zsh', 'bash', 'csh', 'ksh',
  'exe', 'msi', 'msp', 'mst', 'bat', 'cmd', 'com', 'scr', 'pif', 'vbs', 'vbe', 'vb',
  'js', 'jse', 'wsf', 'wsh', 'ps1', 'psm1', 'psd1', 'hta', 'cpl', 'reg',
  'lnk', 'url', 'inf', 'msc', 'jar', 'jnlp', 'appref-ms', 'gadget', 'chm',
  'scf', 'settingcontent-ms', 'library-ms', 'diagcab', 'iso', 'img', 'vhd', 'vhdx',
  'dll', 'ocx', 'sys', 'drv',
]);

export function sanitizeDirectOpenMaxMb(raw, fallback = DEFAULT_DIRECT_OPEN_MAX_MB) {
  if (raw === null || raw === undefined || raw === '') return fallback;
  const num = Number(raw);
  if (!Number.isFinite(num)) return fallback;
  return Math.max(0, Math.min(MAX_DIRECT_OPEN_MAX_MB, Math.round(num)));
}

export function shouldDirectOpenEntry(entry, maxSizeMb = DEFAULT_DIRECT_OPEN_MAX_MB) {
  if (!entry || entry.isDir) return false;
  const limitMb = sanitizeDirectOpenMaxMb(maxSizeMb, DEFAULT_DIRECT_OPEN_MAX_MB);
  if (limitMb <= 0) return false;
  const name = String(entry.name || '');
  const dotIdx = name.lastIndexOf('.');
  const ext = dotIdx >= 0 ? name.slice(dotIdx + 1).toLowerCase() : '';
  if (ext === 'apk' || ext === 'apks' || ext === 'apkm' || ext === 'xapk') return false;
  if (UNSAFE_DIRECT_OPEN_EXTS.has(ext)) return false;
  const sizeBytes = Number(entry.size);
  if (!Number.isFinite(sizeBytes) || sizeBytes < 0) return false;
  return sizeBytes <= limitMb * 1024 * 1024;
}
export const QUICK_NAV_SHORTCUTS = Object.freeze([
  { label: '内部存储', path: '/sdcard', icon: 'home' },
  { label: '下载', path: '/sdcard/Download', icon: 'download' },
  { label: '相册 DCIM', path: '/sdcard/DCIM', icon: 'photo' },
  { label: '图片 Pictures', path: '/sdcard/Pictures', icon: 'image' },
  { label: '文档 Documents', path: '/sdcard/Documents', icon: 'doc' },
  { label: '微信文件', path: '/sdcard/Android/data/com.tencent.mm/MicroMsg/Download', icon: 'chat' },
]);

export const STORAGE_CATEGORY_META = Object.freeze({
  photos: { label: '图片与相册', color: '#0071e3' },
  images: { label: '图片与相册', color: '#0071e3' },
  videos: { label: '视频录像', color: '#8b5cf6' },
  audio: { label: '音频音乐', color: '#ec4899' },
  documents: { label: '文档资料', color: '#17964b' },
  apks: { label: '安装包 APK', color: '#f59e0b' },
  archives: { label: '压缩归档', color: '#06b6d4' },
  downloads: { label: '下载目录', color: '#6366f1' },
  other: { label: '其他文件', color: '#64748b' },
});

const UPLOAD_CHUNK_BYTES = 240 * 1024;
const UPLOAD_BACKPRESSURE_BYTES = 2 * 1024 * 1024;
const UPLOAD_BACKPRESSURE_POLL_MS = 25;
const DEFAULT_RPC_TIMEOUT_MS = 20_000;
const STORAGE_SCAN_TIMEOUT_MS = 90_000;
const APK_INSTALL_TIMEOUT_MS = 180_000;

export function normalizeRemotePath(rawPath, fallback = DEFAULT_REMOTE_ROOT) {
  const raw = String(rawPath || '').trim().replace(/\\/g, '/');
  if (!raw) return fallback;
  const parts = raw.split('/').filter(Boolean);
  const stack = [];
  for (const part of parts) {
    if (part === '.') continue;
    if (part === '..') {
      if (stack.length > 0) stack.pop();
      continue;
    }
    stack.push(part);
  }

  const joined = '/' + stack.join('/');
  return joined || '/';
}

export function joinRemotePath(dirPath, name) {
  const cleanDir = normalizeRemotePath(dirPath);
  const cleanName = String(name || '').replace(/[/\\]+/g, '').trim();
  if (!cleanName) return cleanDir;
  return cleanDir === '/' ? `/${cleanName}` : `${cleanDir}/${cleanName}`;
}

export function getParentRemotePath(rawPath) {
  const norm = normalizeRemotePath(rawPath);
  if (norm === '/' || norm === DEFAULT_REMOTE_ROOT) return DEFAULT_REMOTE_ROOT;
  const idx = norm.lastIndexOf('/');
  if (idx <= 0) return DEFAULT_REMOTE_ROOT;
  const parent = norm.slice(0, idx);
  return parent.startsWith(DEFAULT_REMOTE_ROOT) ? parent : DEFAULT_REMOTE_ROOT;
}

export function buildPathBreadcrumbs(rawPath) {
  const norm = normalizeRemotePath(rawPath);
  const parts = norm.split('/').filter(Boolean);
  const crumbs = [];
  let acc = '';
  for (const part of parts) {
    acc += '/' + part;
    crumbs.push({
      label: acc === '/sdcard' ? '手机存储' : part,
      path: acc,
    });
  }
  return crumbs.length > 0 ? crumbs : [{ label: '手机存储', path: DEFAULT_REMOTE_ROOT }];
}

export function formatBytes(bytes) {
  const val = Number(bytes);
  if (!Number.isFinite(val) || val <= 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let idx = 0;
  let num = val;
  while (num >= 1024 && idx < units.length - 1) {
    num /= 1024;
    idx++;
  }
  return idx === 0 ? `${Math.round(num)} B` : `${num.toFixed(num >= 100 ? 0 : num >= 10 ? 1 : 2)} ${units[idx]}`;
}

export function formatFileTimestamp(ms) {
  const num = Number(ms || 0);
  if (!Number.isFinite(num) || num <= 0) return '—';
  const d = new Date(num);
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  return `${y}-${m}-${day} ${hh}:${mm}`;
}

export function classifyEntryKind(entry) {
  if (!entry) return 'file';
  if (entry.isDir) return 'dir';
  const name = String(entry.name || entry.path || '').toLowerCase();
  const mime = String(entry.mime || '').toLowerCase();
  if (inferApkFormat(name)) return 'apk';
  if (mime.startsWith('image/') || /\.(png|jpe?g|webp|gif|bmp|heic|heif|avif)$/.test(name)) return 'image';
  if (mime.startsWith('video/') || /\.(mp4|mkv|mov|webm|avi|3gp|m4v)$/.test(name)) return 'video';
  if (mime.startsWith('audio/') || /\.(mp3|flac|aac|m4a|wav|ogg|opus)$/.test(name)) return 'audio';
  if (/\.(zip|rar|7z|tar|gz|tgz|bz2|xz)$/.test(name)) return 'archive';
  if (mime.startsWith('text/') || mime.includes('pdf') || /\.(pdf|docx?|xlsx?|pptx?|txt|md|json|xml|csv|log)$/.test(name)) return 'doc';
  return 'file';
}

export function isPreviewableImageEntry(entry) {
  return classifyEntryKind(entry) === 'image';
}

export function sortRemoteEntries(entries, sortBy = 'name', sortDir = 'asc') {
  if (!Array.isArray(entries)) return [];
  const dir = sortDir === 'desc' ? -1 : 1;
  return [...entries].sort((a, b) => {
    if (Boolean(a.isDir) !== Boolean(b.isDir)) return a.isDir ? -1 : 1;
    if (sortBy === 'size') {
      return ((Number(a.size || 0) - Number(b.size || 0)) * dir) || a.name.localeCompare(b.name);
    }
    if (sortBy === 'modified') {
      return ((Number(a.modifiedMs || 0) - Number(b.modifiedMs || 0)) * dir) || a.name.localeCompare(b.name);
    }
    return a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: 'base' }) * dir;
  });
}

export function getStorageCategoryMeta(name) {
  const key = String(name || 'other').trim().toLowerCase();
  return STORAGE_CATEGORY_META[key] || { label: name || '其他', color: '#64748b' };
}

/**
 * Pure protocol RPC + streaming pull/upload/APK install client.
 */
export class OpalFileBrowserClient {
  constructor({ sendFrame, getBufferedAmount = null, timeoutMs = DEFAULT_RPC_TIMEOUT_MS, uploadIdleMs = 60000 } = {}) {
    this.sendFrame = sendFrame;
    this.getBufferedAmount = typeof getBufferedAmount === 'function' ? getBufferedAmount : null;
    this.timeoutMs = timeoutMs;
    this.uploadIdleMs = uploadIdleMs;
    this.nextRequestId = 1;
    this.nextTransferId = 10_000;
    this.nextInstallId = 1;
    this.pendingRpc = new Map();
    this.activePulls = new Map();
    this.activeUploads = new Map();
    this.activeInstalls = new Map();
  }

  setSendFrame(sendFrame) {
    this.sendFrame = sendFrame;
  }

  _requireSender() {
    if (typeof this.sendFrame !== 'function') {
      throw new Error('未连接到手机端会话');
    }
  }

  _sendFileOp(payloadObj, timeoutMs = this.timeoutMs) {
    this._requireSender();
    const requestId = this.nextRequestId++;
    const payload = encodeFileOpRequest({ ...payloadObj, requestId });
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pendingRpc.delete(requestId);
        reject(new Error(`文件操作超时 (${payloadObj.op})`));
      }, timeoutMs);
      this.pendingRpc.set(requestId, { resolve, reject, timer, op: payloadObj.op, transferId: payloadObj.transferId });
      const sent = this.sendFrame(TYPE_FILE_OP_REQUEST, 0, payload);
      if (sent === false) {
        clearTimeout(timer);
        this.pendingRpc.delete(requestId);
        reject(new Error('当前连接不可用，无法发送文件请求'));
      }
    });
  }

  async list(path = DEFAULT_REMOTE_ROOT) {
    const resp = await this._sendFileOp({ op: 'list', path: normalizeRemotePath(path) });
    if (!resp.ok) throw new Error(resp.error || '读取目录失败');
    return resp;
  }

  async stat(path) {
    const resp = await this._sendFileOp({ op: 'stat', path: normalizeRemotePath(path) });
    if (!resp.ok) throw new Error(resp.error || '读取文件信息失败');
    return resp;
  }

  async mkdir(path) {
    const resp = await this._sendFileOp({ op: 'mkdir', path: normalizeRemotePath(path) });
    if (!resp.ok) throw new Error(resp.error || '新建文件夹失败');
    return resp;
  }

  async rename(path, newPath) {
    const resp = await this._sendFileOp({
      op: 'rename',
      path: normalizeRemotePath(path),
      newPath: normalizeRemotePath(newPath),
    });
    if (!resp.ok) throw new Error(resp.error || '重命名失败');
    return resp;
  }

  async deletePath(path) {
    const resp = await this._sendFileOp({ op: 'delete', path: normalizeRemotePath(path) });
    if (!resp.ok) throw new Error(resp.error || '删除失败');
    return resp;
  }

  async scanStorage(path = DEFAULT_REMOTE_ROOT, maxDepth = 4) {
    const resp = await this._sendFileOp(
      { op: 'storage_scan', path: normalizeRemotePath(path), maxDepth },
      STORAGE_SCAN_TIMEOUT_MS
    );
    if (!resp.ok || !resp.storage) throw new Error(resp.error || '存储分析失败');
    return resp.storage;
  }

  async getThumbnail(path) {
    const resp = await this._sendFileOp({ op: 'thumbnail', path: normalizeRemotePath(path) }, 12_000);
    if (!resp.ok) throw new Error(resp.error || '缩略图加载失败');
    return resp.thumbnailBase64 || '';
  }

  /**
   * Pulls a remote Android file via `0x33 op:"pull"` + streaming `0x1C` binary chunks.
   * Callers can supply `onChunk(uint8Array, meta)` to stream straight to disk (Windows Tauri),
   * or omit `onChunk` to collect chunks in memory and receive `{ name, totalSize, bytes }`.
   */
  async pullFile(remotePath, { onStart, onChunk, onProgress, onFinish, resume = null, requiredTotal = null } = {}) {
    this._requireSender();
    const normPath = normalizeRemotePath(remotePath);
    const transferId = this.nextTransferId++;
    if (resume && (!onChunk || !Number.isSafeInteger(resume.offset) || resume.offset <= 0 ||
        !Number.isSafeInteger(resume.total) || resume.total < resume.offset ||
        resume.total > 4 * 1024 ** 3 || !/^[a-f0-9]{64}$/.test(resume.prefix || ''))) {
      throw new Error('Invalid download checkpoint');
    }

    const pullPromise = new Promise((resolve, reject) => {
      const state = {
        transferId,
        remotePath: normPath,
        fileName: normPath.split('/').pop() || 'download.bin',
        totalSize: resume?.total || 0,
        receivedBytes: resume?.offset || 0,
        resume,
        requiredTotal,
        pendingSinkBytes: 0, sender: this.sendFrame,
        confirmed: false,
        timer: null,
        chunks: onChunk ? null : [],
        started: false,
        onStart,
        onChunk,
        onProgress,
        onFinish,
        resolve,
        reject,
        // Serialize async sink callbacks (e.g. Tauri IPC chunk writes)
        sinkChain: Promise.resolve(),
      };
      this.activePulls.set(transferId, state);
      this._touchPull(state);
    });
    // Prevent unhandledRejection if reset() rejects pullPromise while awaiting _sendFileOp.
    pullPromise.catch(() => {});

    try {
      const resp = await this._sendFileOp({
        op: resume ? 'pull_resume' : 'pull', path: normPath, transferId,
        ...(resume ? { newPath: `${resume.offset}:${resume.total}:${resume.prefix}` } : {}),
      }, resume ? Math.max(this.timeoutMs, 120000) : this.timeoutMs);
      if (!resp.ok) throw new Error(resp.error || '发起文件下载失败');
    } catch (err) {
      const state = this.activePulls.get(transferId);
      if (state) {
        this._failPull(state, err);
      }
      await pullPromise.catch(() => {});
      throw err;
    }

    return pullPromise;
  }

  _touchPull(state) {
    clearTimeout(state.timer);
    state.timer = setTimeout(() => this._failPull(state, new Error('Download interrupted (timeout)')),
      state.resume && !state.confirmed ? Math.max(this.timeoutMs, 120000) : this.timeoutMs);
  }

  _failPull(state, error) {
    if (this.activePulls.get(state.transferId) !== state) return;
    this.activePulls.delete(state.transferId);
    clearTimeout(state.timer);
    this._pullControl(state, 'pull_cancel');
    // Do not let the retry race disk writes already enqueued by the old socket.
    state.sinkChain.then(() => state.reject(error), () => state.reject(error));
  }

  _pullControl(state, op, bytes = 0) {
    return state.sender?.(TYPE_FILE_OP_REQUEST, 0, encodeFileOpRequest({requestId:0, op, path:'', transferId:state.transferId, newPath:String(bytes)}));
  }

  _observePullSink(state) {
    state.sinkChain.catch(error => {
      error.resumeRejected = true;
      this._failPull(state, error);
    });
  }

  async _waitForUploadBackpressure(transferId) {
    if (!this.getBufferedAmount) return;
    while (this.activeUploads.has(transferId) && this.getBufferedAmount() > UPLOAD_BACKPRESSURE_BYTES) {
      await new Promise((r) => setTimeout(r, UPLOAD_BACKPRESSURE_POLL_MS));
    }
  }

  /**
   * Uploads a browser `File` (or `{ name, size, arrayBuffer }`) via `0x28` chunk frames,
   * streaming slices from disk when `file.slice` is available and applying socket backpressure.
   */
  async uploadFile(file, { remoteName = '', onProgress, resume = null } = {}) {
    this._requireSender();
    const transferId = this.nextTransferId++;
    const fileName = String(remoteName || file.name || `upload_${transferId}.bin`);
    if (!resume && !fileName.startsWith('@apk_stage/')) throw new Error('Resumable upload preparation required');
    const canSlice = typeof file.slice === 'function' && Number.isFinite(Number(file.size));
    const fallbackBuf = canSlice ? null : new Uint8Array(await file.arrayBuffer());
    const totalSize = canSlice ? Math.max(0, Math.round(Number(file.size))) : fallbackBuf.byteLength;

    let offset = 0;
    let prepared = false;
    if (resume) {
      if (!/^[a-f0-9]{64}$/.test(resume.token || '') || !/^[a-f0-9]{64}$/.test(resume.hash || '')) {
        throw new Error('Invalid upload checkpoint');
      }
      try {
        const response = await this._sendFileOp({
          op: 'upload_prepare', path: fileName, transferId,
          newPath: `${resume.token}:${totalSize}:${resume.hash}`,
        }, 120000);
        if (!response.ok) throw new Error(response.error || 'Upload preparation failed');
        if (response.op === 'upload_complete' && response.totalSize === totalSize) {
          onProgress?.(totalSize, totalSize);
          return { transferId, remotePath: response.path, fileName };
        }
        if (response.op !== 'upload_prepare' || !Number.isSafeInteger(response.totalSize) ||
            response.totalSize < 0 || response.totalSize > totalSize) throw new Error('Invalid upload offset');
        offset = response.totalSize;
        prepared = true;
      } catch (error) { throw error; }
    }
    const touchUpload = () => {
      const entry = this.activeUploads.get(transferId);
      if (!entry) return;
      clearTimeout(entry.timer);
      entry.timer = setTimeout(() => {
        this.activeUploads.delete(transferId);
        const error = new Error(`文件上传确认超时 (${fileName})`);
        error.uploadOutcomeUnknown = true;
        entry.reject(error);
      }, this.uploadIdleMs);
    };
    const ackPromise = new Promise((resolve, reject) => {
      this.activeUploads.set(transferId, { resolve, reject, timer: null, fileName });
      touchUpload();
    });
    // Prevent unhandledRejection if reset() or send failure aborts before returning ackPromise.
    ackPromise.catch(() => {});

    const cancelUpload = (msg) => {
      const entry = this.activeUploads.get(transferId);
      if (entry) {
        clearTimeout(entry.timer);
        this.activeUploads.delete(transferId);
      }
      const error = new Error(msg);
      error.uploadOutcomeUnknown = true;
      throw error;
    };

    if (!prepared) {
      const sentStart = this.sendFrame(
        TYPE_FILE_TRANSFER_CHUNK,
        0,
        encodeFileTransferChunk(transferId, FILE_FLAG_START, { fileName, totalSize })
      );
      if (sentStart === false) cancelUpload('当前连接不可用，无法上传文件');
    }
    onProgress?.(offset, totalSize);

    try {
      for (; offset < totalSize; offset += UPLOAD_CHUNK_BYTES) {
        if (!this.activeUploads.has(transferId)) {
          return ackPromise;
        }
        const end = Math.min(offset + UPLOAD_CHUNK_BYTES, totalSize);
        const chunkBytes = canSlice
          ? new Uint8Array(await file.slice(offset, end).arrayBuffer())
          : fallbackBuf.subarray(offset, end);
        if (!this.activeUploads.has(transferId)) {
          return ackPromise;
        }
        const sentData = this.sendFrame(
          TYPE_FILE_TRANSFER_CHUNK,
          0,
          encodeFileTransferChunk(transferId, FILE_FLAG_DATA, { data: chunkBytes })
        );
        if (sentData === false) {
          cancelUpload(`连接已中断，上传 ${fileName} 失败`);
        }
        touchUpload();
        if (onProgress) onProgress(end, totalSize);
        await this._waitForUploadBackpressure(transferId);
        if (offset % (UPLOAD_CHUNK_BYTES * 4) === 0) {
          await new Promise((r) => setTimeout(r, 0));
        }
      }

      if (!this.activeUploads.has(transferId)) {
        return ackPromise;
      }
      touchUpload();
      const sentEnd = this.sendFrame(TYPE_FILE_TRANSFER_CHUNK, 0, encodeFileTransferChunk(transferId, FILE_FLAG_END));
      if (sentEnd === false) {
        cancelUpload(`连接已中断，无法完成上传 ${fileName}`);
      }
    } catch (err) {
      const entry = this.activeUploads.get(transferId);
      if (entry) {
        clearTimeout(entry.timer);
        this.activeUploads.delete(transferId);
      }
      throw err;
    }

    return ackPromise;
  }

  /**
   * Requests Android silent/guided APK installation via `0x34 APK_INSTALL_REQUEST`
   * and monitors `0x1D APK_INSTALL_STATUS` until terminal stage.
   */
  async installApk(remotePath, { format = null, replaceExisting = true, allowDowngrade = false, onStatus } = {}) {
    this._requireSender();
    const normPath = normalizeRemotePath(remotePath);
    const resolvedFormat = format || inferApkFormat(normPath);
    if (!resolvedFormat) {
      throw new Error('仅支持 .apk / .apks / .apkm / .xapk 安装包格式');
    }
    const installId = this.nextInstallId++;
    const payload = encodeApkInstallRequest({
      installId,
      filePath: normPath,
      format: resolvedFormat,
      replaceExisting,
      allowDowngrade,
    });

    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.activeInstalls.delete(installId);
        reject(new Error('APK 安装超时，请检查手机端状态'));
      }, APK_INSTALL_TIMEOUT_MS);
      this.activeInstalls.set(installId, { resolve, reject, timer, onStatus });
      const sent = this.sendFrame(TYPE_APK_INSTALL_REQUEST, 0, payload);
      if (sent === false) {
        clearTimeout(timer);
        this.activeInstalls.delete(installId);
        reject(new Error('当前连接不可用，无法发送安装请求'));
      }
    });
  }

  /**
   * Handles downlink OPD1 frames related to files & APK install.
   * Returns `true` if handled.
   */
  handleFrame(frame) {
    if (!frame) return false;
    switch (frame.type) {
      case TYPE_FILE_OP_RESPONSE:
        this._handleFileOpResponse(frame.payload);
        return true;
      case TYPE_FILE_PULL_CHUNK:
        this._handleFilePullChunk(frame.payload);
        return true;
      case TYPE_APK_INSTALL_STATUS:
        this._handleApkInstallStatus(frame.payload);
        return true;
      case TYPE_FILE_TRANSFER_ACK:
        return this._handleUploadAck(frame.payload);
      default:
        return false;
    }
  }

  _handleFileOpResponse(payload) {
    let resp;
    try {
      resp = decodeFileOpResponse(payload);
    } catch {
      return;
    }
    const pending = this.pendingRpc.get(resp.requestId);
    if (!pending) return;
    clearTimeout(pending.timer);
    this.pendingRpc.delete(resp.requestId);
    const pull = this.activePulls.get(pending.transferId);
    if (pull && (pending.op === 'pull' || pending.op === 'pull_resume')) {
      if (pull.requiredTotal !== null && (resp.totalSize !== pull.requiredTotal || resp.op !== (pull.resume ? 'pull_resume' : 'pull'))) {
        const error = new Error('File invitation size changed');
        this._failPull(pull, error); pending.reject(error); return;
      }
      if (!resp.ok || (pull.resume && (resp.op !== 'pull_resume' || resp.totalSize !== pull.resume.total))) {
        const error = new Error(resp.error || 'Resume not confirmed; restart download');
        error.resumeRejected = Boolean(pull.resume);
        this._failPull(pull, error);
        pending.reject(error);
        return;
      }
      pull.confirmed = true;
      if (!Number.isSafeInteger(resp.totalSize) || resp.totalSize < 0 || resp.totalSize > 4 * 1024 ** 3 ||
          (!pull.onChunk && resp.totalSize > 64 * 1024 ** 2)) {
        const error = new Error('Download exceeds receiver storage budget');
        this._failPull(pull, error); pending.reject(error); return;
      }
      pull.totalSize = resp.totalSize;
      this._touchPull(pull);
    }
    pending.resolve(resp);
  }

  _handleFilePullChunk(payload) {
    let chunk;
    try {
      chunk = decodeFilePullChunk(payload);
    } catch {
      return;
    }
    const state = this.activePulls.get(chunk.transferId);
    if (!state) return;
    this._touchPull(state);

    const flags = chunk.chunkFlags;
    if ((flags & FILE_FLAG_ABORT) !== 0) {
      const err = new Error(chunk.abortErrorMessage || '手机端中断了文件下载');
      err.resumeRejected = true;
      this._failPull(state, err);
      return;
    }

    if (!state.confirmed || chunk.totalSize !== state.totalSize ||
        (!state.started && (flags & FILE_FLAG_START) === 0) ||
        (state.started && (flags & FILE_FLAG_START) !== 0) ||
        state.receivedBytes + (chunk.data?.byteLength || 0) > state.totalSize) {
      const error = new Error('Invalid download chunk or missing confirmation');
      error.resumeRejected = true;
      this._failPull(state, error);
      return;
    }

    if ((flags & FILE_FLAG_START) !== 0 && !state.started) {
      state.started = true;
      if (chunk.totalSize > 0) state.totalSize = chunk.totalSize;
      if (chunk.nameOrPath) {
        const parts = chunk.nameOrPath.split('/');
        state.fileName = parts[parts.length - 1] || state.fileName;
      }
      if (state.onStart) {
        state.sinkChain = state.sinkChain.then(() =>
          state.onStart({ fileName: state.fileName, totalSize: state.totalSize, remotePath: state.remotePath })
        );
      }
    }

    if (chunk.data && chunk.data.byteLength > 0) {
      const dataCopy = chunk.data;
      state.receivedBytes += dataCopy.byteLength;
      const receivedSnapshot = state.receivedBytes;
      const totalSnapshot = state.totalSize;
      if (state.onChunk) {
        if (state.pendingSinkBytes + dataCopy.byteLength > 8 * 1024 ** 2) {
          this._failPull(state, new Error('File sink backlog limit exceeded')); return;
        }
        state.pendingSinkBytes += dataCopy.byteLength;
        state.sinkChain = state.sinkChain.then(async () => {
          await state.onChunk(dataCopy, { receivedBytes: receivedSnapshot, totalSize: totalSnapshot });
          state.pendingSinkBytes -= dataCopy.byteLength;
          if (this.activePulls.get(state.transferId) === state)
            this._pullControl(state, 'pull_credit', dataCopy.byteLength);
        });
      } else if (state.chunks) {
        state.chunks.push(dataCopy);
        if (!(flags & FILE_FLAG_END)) this._pullControl(state, 'pull_credit', dataCopy.byteLength);
      }
      if (state.onProgress) {
        state.sinkChain = state.sinkChain.then(() => state.onProgress(receivedSnapshot, totalSnapshot));
      }
    }

    this._observePullSink(state);
    if ((flags & FILE_FLAG_END) !== 0) {
      if (state.receivedBytes !== state.totalSize) {
        const error = new Error('Download size mismatch');
        error.resumeRejected = true;
        this._failPull(state, error);
        return;
      }
      this.activePulls.delete(chunk.transferId);
      clearTimeout(state.timer);
      state.sinkChain
        .then(async () => {
          let bytes = null;
          if (state.chunks) {
            const total = state.chunks.reduce((acc, c) => acc + c.byteLength, 0);
            bytes = new Uint8Array(total);
            let off = 0;
            for (const c of state.chunks) {
              bytes.set(c, off);
              off += c.byteLength;
            }
          }
          const result = {
            transferId: state.transferId,
            fileName: state.fileName,
            remotePath: state.remotePath,
            totalSize: state.totalSize || state.receivedBytes,
            receivedBytes: state.receivedBytes,
            bytes,
          };
          await state.onFinish?.(result);
          this._pullControl(state, 'pull_complete');
          state.resolve(result);
        })
        .catch((err) => { this._pullControl(state, 'pull_cancel'); state.reject(err); });
    }
  }

  _handleUploadAck(payload) {
    let ack;
    try {
      ack = decodeFileTransferAck(payload);
    } catch {
      return false;
    }
    const pending = this.activeUploads.get(ack.transferId);
    if (!pending) return false;
    clearTimeout(pending.timer);
    this.activeUploads.delete(ack.transferId);
    if (ack.status === 0) {
      pending.resolve({
        transferId: ack.transferId,
        remotePath: ack.pathOrError || `/sdcard/Download/${pending.fileName}`,
        fileName: pending.fileName,
      });
    } else {
      pending.reject(new Error(ack.pathOrError || `上传 ${pending.fileName} 失败`));
    }
    return true;
  }

  _handleApkInstallStatus(payload) {
    let status;
    try {
      status = decodeApkInstallStatus(payload);
    } catch {
      return;
    }
    const pending = this.activeInstalls.get(status.installId);
    if (!pending) return;
    if (pending.onStatus) {
      try {
        pending.onStatus(status);
      } catch {
        // Ignore observer errors
      }
    }
    if (status.isTerminal) {
      clearTimeout(pending.timer);
      this.activeInstalls.delete(status.installId);
      if (status.stage === 'succeeded') {
        pending.resolve(status);
      } else {
        pending.reject(new Error(status.message || 'APK 安装失败'));
      }
    }
  }

  reset(reason = '会话已断开') {
    const err = new Error(reason);
    for (const [, p] of this.pendingRpc) {
      clearTimeout(p.timer);
      p.reject(err);
    }
    this.pendingRpc.clear();
    for (const p of this.activePulls.values()) this._failPull(p, err);
    for (const [, p] of this.activeUploads) {
      clearTimeout(p.timer);
      p.reject(err);
    }
    this.activeUploads.clear();
    for (const [, p] of this.activeInstalls) {
      clearTimeout(p.timer);
      p.reject(err);
    }
    this.activeInstalls.clear();
  }
}
