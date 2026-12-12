/**
 * OpalDesk Remote File Manager, 3-Tab Storage Analyzer & Wireless APK Installer UI Controller.
 * Shared across Windows Tauri Desktop (streaming disk writes + Explorer reveal + local quick preview)
 * and Web browsers (Blob download + inline image preview).
 */

import {
  DEFAULT_REMOTE_ROOT,
  DEFAULT_DIRECT_OPEN_MAX_MB,
  normalizeRemotePath,
  joinRemotePath,
  getParentRemotePath,
  formatBytes,
  isPreviewableImageEntry,
  sanitizeDirectOpenMaxMb,
  sortRemoteEntries,
} from './file_browser_client.js';
import { inferApkFormat } from './protocol.js';
import { hashBlob, hexBytes } from './stream_sha256.js';
import { TransferTaskStore, taskRoute } from './transfer_task_store.js';
import { TransferConcurrency } from './transfer_concurrency.js';
import { NativeFileWorkspaceHub } from './native_file_workspace.js';
import { openBrowserDownload, supportsBrowserDownloadStore } from './browser_download_store.js';
import { t } from './i18n.js';
import {
  APK_STAGE_KEYS,
  triggerBrowserBlobDownload,
  renderDirectOpenSelect,
  renderStatusBanner,
  renderQuickNavList,
  renderBreadcrumbsBar,
  renderEntriesList,
  renderStorageOverview,
  renderStorageCategories,
  renderStorageFolders,
  renderStorageApps,
  renderApkProgressCard,
} from './file_browser_view.js';

const STORAGE_DIRECT_OPEN_MAX_MB = 'opaldesk-direct-open-max-mb-v1';
const MAX_THUMBNAIL_CACHE_ENTRIES = 100;
const MAX_TEMP_OPEN_CACHE_ENTRIES = 48;
const UPLOAD_JOBS_KEY = 'opalcast-upload-jobs-v2';
const UPLOAD_TTL = 30 * 60 * 1000;

const $ = (id) => document.getElementById(id);

export class OpalFileBrowserController {
  constructor({ app, client, scope = null, shared = null }) {
    this.scope = scope;
    this.el = id => scope ? scope.querySelector(`[data-file-control="${id}"]`) : $(id);
    this.deviceWindows = scope ? null : new Map();
    this.windowOwner = shared;
    this.app = app;
    this.client = client;

    this.activeTab = 'files'; // 'files' | 'storage' | 'apk'
    this.storageSubTab = 'categories'; // 'categories' | 'folders' | 'apps'
    this.currentPath = DEFAULT_REMOTE_ROOT;
    this.entries = [];
    this.selectedPaths = new Set();
    this.sortBy = 'name';
    this.sortDir = 'asc';
    this.viewMode = 'list'; // 'list' | 'grid'
    this.searchQuery = '';
    this.loading = false;

    this.storageSummary = null;
    this.storageLoading = false;
    this.thumbnailCache = new Map();
    this.tempOpenCache = new Map(); // cacheKey -> local temp path (desktop)
    this.directOpenMaxMb = this._loadLocalDirectOpenMaxMb();
    this.activeTransferNote = '';
    this.apkInstallBusy = false;
    this.route = null;
    this.activeOperations = 0;
    this.downloadCheckpoints = shared?.downloadCheckpoints ?? new Map();
    this.uploadCheckpoints = shared?.uploadCheckpoints ?? this.loadUploadCheckpoints();
    this.directoryGeneration = 0;
    this.transferTasks = shared?.transferTasks ?? new TransferTaskStore({ onChange: () => this.renderTransferTasks() });
    this.transferConcurrency = shared?.transferConcurrency ?? new TransferConcurrency();
    this.nativeFileHub = scope ? null : new NativeFileWorkspaceHub({
      app,
      tasks: fingerprint => this.transferTasks.list().filter(row => row.fingerprint === fingerprint),
      transfer: (method, route, value, directory, status, retryTask) =>
        this.runNativeFileOperation(method, route, value, directory, status, retryTask),
    });
    // A multi-step operation (e.g. upload then install) keeps its client for
    // the entire lifetime, including native file dialogs and batch gaps.
    for (const name of [
      'refreshCurrentDir', '_populateGridThumbnail', 'previewImage', 'openEntryDirectly',
      'downloadEntry', 'downloadSelectedEntries', 'deleteSelectedEntries', 'uploadFiles',
      'promptMkdir', 'promptRename', 'confirmDelete', 'scanStorage', 'uploadAndInstallApk',
      'installRemoteApk',
    ]) {
      const operation = this[name].bind(this);
      this[name] = async (...args) => {
        if (this.scope && name !== 'refreshCurrentDir' && !this.route?.isOnline()) {
          this.setStatusBanner(t('fm.notConnectedBanner'), 'warn');
          return;
        }
        const bulk = ['downloadEntry', 'uploadFiles', 'uploadAndInstallApk'].includes(name) ||
          (name === 'openEntryDirectly' && this.app.desktop?.enabled);
        const device = this.route?.fingerprint || this.client;
        const release = bulk ? this.transferConcurrency.acquire(device) : null;
        if (bulk && !release) {
          this.setStatusBanner(t('fm.transferConcurrencyBusy'), 'warn');
          this.app.showToast(t('fm.transferConcurrencyBusy'));
          return;
        }
        this.activeOperations++;
        try { return await operation(...args); }
        finally {
          release?.();
          this.activeOperations--;
          if (!this.activeOperations && this.scope && !this.route?.isOnline()) {
            const routes = this.app.companion.fileRoutes();
            this.windowOwner?.syncDeviceWindows(routes);
          }
        }
      };
    }
  }

  async openNativeDeviceWindow(route) {
    return await this.nativeFileHub?.open(route) === true;
  }

  async receiveHostInvitation(route, invitation) {
    if (!route?.isOnline()) throw new Error(t('fm.notConnectedBanner'));
    await this.runNativeFileOperation('downloadEntry', route, {
      path: invitation.path, name: invitation.name, size: invitation.size,
      modifiedMs: 0, isDir: false, invitation: true,
    }, DEFAULT_REMOTE_ROOT, () => {});
    const task = this.transferTasks.list().find(row => row.fingerprint === route.fingerprint.toLowerCase()
      && row.direction === 'download' && row.path === invitation.path && row.total === invitation.size);
    if (task?.state !== 'completed') throw new Error(task?.error || 'File invitation download not completed');
    return true;
  }

  async runNativeFileOperation(method, route, value, directory, status, retryTask = null) {
    if (!route?.isOnline()) throw new Error(t('fm.notConnectedBanner'));
    // Transfer controllers have no visible DOM. They reuse the same task
    // store and global bulk-transfer leases as in-app workspaces.
    let failure = '';
    let last = 0;
    const report = (message, tone = '') => {
      if (tone === 'error' || tone === 'warn') failure = message;
      if (tone || Date.now() - last >= 150) {
        last = Date.now();
        status({ message, tone });
      }
    };
    const worker = new OpalFileBrowserController({
      app: { desktop: this.app.desktop, companion: this.app.companion,
        showToast: (message) => report(message) },
      client: route.client, scope: {querySelector:()=>null}, shared: this,
    });
    worker.route = route;
    worker.currentPath = directory || DEFAULT_REMOTE_ROOT;
    worker.setStatusBanner = report;
    worker.refreshCurrentDir = async () => {};
    worker._renderApkProgress = opts => report(opts.stageLabel + ' · ' + (opts.detail || ''), opts.tone);
    if (method === 'uploadFiles') await worker.uploadFiles(value,retryTask);
    else await worker[method](value);
    if (failure) throw new Error(failure);
    return true;
  }

  loadUploadCheckpoints() {
    const jobs = new Map();
    try {
      for (const [key, job] of JSON.parse(globalThis.localStorage.getItem(UPLOAD_JOBS_KEY) || '[]')) {
        const [fp, path, size, hash] = JSON.parse(key);
        if (/^[a-f0-9]{64}$/.test(fp) && typeof path === 'string' &&
            path.startsWith('/') && Number.isSafeInteger(size) && size >= 0 &&
            size <= 4 * 1024 ** 3 && /^[a-f0-9]{64}$/.test(hash) &&
            job.hash === hash && /^[a-f0-9]{64}$/.test(job.token) &&
            Date.now() - job.updated < UPLOAD_TTL && job.updated <= Date.now()) {
          jobs.set(key, { ...job, busy: false });
        }
        if (jobs.size >= 8) break;
      }
    } catch { /* unavailable or corrupt storage: use session-only recovery */ }
    return jobs;
  }

  saveUploadCheckpoints() {
    try {
      globalThis.localStorage.setItem(UPLOAD_JOBS_KEY, JSON.stringify(
        [...this.uploadCheckpoints].map(([key, job]) => [key, { ...job, busy: false }])
      ));
    } catch { /* session-only fallback */ }
  }

  _loadLocalDirectOpenMaxMb() {
    try {
      const raw = window.localStorage.getItem(STORAGE_DIRECT_OPEN_MAX_MB);
      return sanitizeDirectOpenMaxMb(raw, DEFAULT_DIRECT_OPEN_MAX_MB);
    } catch {
      return DEFAULT_DIRECT_OPEN_MAX_MB;
    }
  }

  _saveLocalDirectOpenMaxMb(mb) {
    try {
      window.localStorage.setItem(STORAGE_DIRECT_OPEN_MAX_MB, String(mb));
    } catch {
      // Ignore storage restriction
    }
  }

  syncDirectOpenThresholdUi() {
    const desktopPref = this.app.desktop?.clientPrefs?.directOpenMaxMb;
    if (desktopPref !== undefined && desktopPref !== null) {
      this.directOpenMaxMb = sanitizeDirectOpenMaxMb(desktopPref, DEFAULT_DIRECT_OPEN_MAX_MB);
      this._saveLocalDirectOpenMaxMb(this.directOpenMaxMb);
    }
    renderDirectOpenSelect(this.el('fmDirectOpenSelect'), this.directOpenMaxMb);
  }

  bindEvents() {
    this.el('fmTransfersBtn')?.addEventListener('click', () => (this.windowOwner || this).showTransferTasks());
    if (!this.scope) {
      $('companionTransfersBtn')?.addEventListener('click', () => this.showTransferTasks());
      $('fmTransferDialogClose')?.addEventListener('click', () => $('fmTransferDialog')?.close());
      $('fmTransferRetryInput')?.addEventListener('change', event => {
        const file = event.target.files?.[0];
        const request = this.pendingUploadRetry;
        this.pendingUploadRetry = null;
        event.target.value = '';
        if (file && request) void this.retryTransfer(request.id, file);
      });
    }
    this.el('closeFileManagerBtn')?.addEventListener('click', () => this.close());
    this.el('fileManagerOverlay')?.addEventListener('click', (e) => {
      if (e.target === this.el('fileManagerOverlay')) this.close();
    });

    // Main tabs
    this.el('fmTabFilesBtn')?.addEventListener('click', () => this.selectTab('files'));
    this.el('fmTabStorageBtn')?.addEventListener('click', () => this.selectTab('storage'));
    this.el('fmTabApkBtn')?.addEventListener('click', () => this.selectTab('apk'));

    // File explorer controls
    this.el('fmUpBtn')?.addEventListener('click', () => this.navigate(getParentRemotePath(this.currentPath)));
    this.el('fmRefreshBtn')?.addEventListener('click', () => this.refreshCurrentDir());
    this.el('fmMkdirBtn')?.addEventListener('click', () => this.promptMkdir());
    this.el('fmUploadBtn')?.addEventListener('click', () => this.el('fmUploadInput')?.click());
    this.el('fmUploadInput')?.addEventListener('change', (e) => {
      const files = Array.from(e.target.files || []);
      e.target.value = '';
      if (files.length) void this.uploadFiles(files);
    });
    this.el('fmSearchInput')?.addEventListener('input', (e) => {
      this.searchQuery = String(e.target.value || '').trim().toLowerCase();
      this.renderEntries();
    });
    this.el('fmSortSelect')?.addEventListener('change', (e) => {
      const [by, dir] = String(e.target.value || 'name:asc').split(':');
      this.sortBy = by || 'name';
      this.sortDir = dir || 'asc';
      this.renderEntries();
    });
    this.el('fmDirectOpenSelect')?.addEventListener('change', (e) => {
      const nextMb = sanitizeDirectOpenMaxMb(e.target.value, DEFAULT_DIRECT_OPEN_MAX_MB);
      this.directOpenMaxMb = nextMb;
      this._saveLocalDirectOpenMaxMb(nextMb);
      if (this.app.desktop?.enabled) {
        void this.app.desktop.updateClientPrefs({ directOpenMaxMb: nextMb });
      }
    });
    this.syncDirectOpenThresholdUi();
    this.el('fmViewToggleBtn')?.addEventListener('click', () => {
      this.viewMode = this.viewMode === 'list' ? 'grid' : 'list';
      this.el('fmViewToggleBtn').textContent = this.viewMode === 'list' ? t('fm.viewGrid') : t('fm.viewList');
      this.renderEntries();
    });
    this.el('fmBatchDownloadBtn')?.addEventListener('click', () => void this.downloadSelectedEntries());
    this.el('fmBatchDeleteBtn')?.addEventListener('click', () => void this.deleteSelectedEntries());

    // Drag & drop upload onto file explorer
    const dropHost = this.el('fmEntriesWrap');
    if (dropHost) {
      dropHost.addEventListener('dragover', (e) => {
        e.preventDefault();
        dropHost.classList.add('drag-over');
      });
      dropHost.addEventListener('dragleave', () => dropHost.classList.remove('drag-over'));
      dropHost.addEventListener('drop', (e) => {
        e.preventDefault();
        dropHost.classList.remove('drag-over');
        const files = Array.from(e.dataTransfer?.files || []);
        if (files.length) void this.uploadFiles(files);
      });
    }

    // Quick sidebar shortcuts
    this.renderQuickNav();

    // Storage sub-tabs
    this.el('fmSubCategoriesBtn')?.addEventListener('click', () => this.selectStorageSubTab('categories'));
    this.el('fmSubFoldersBtn')?.addEventListener('click', () => this.selectStorageSubTab('folders'));
    this.el('fmSubAppsBtn')?.addEventListener('click', () => this.selectStorageSubTab('apps'));
    this.el('fmRescanStorageBtn')?.addEventListener('click', () => void this.scanStorage(true));

    // Wireless APK installer
    this.el('fmPickApkBtn')?.addEventListener('click', () => this.el('fmApkFileInput')?.click());
    this.el('fmApkFileInput')?.addEventListener('change', (e) => {
      const file = e.target.files?.[0];
      e.target.value = '';
      if (file) void this.uploadAndInstallApk(file);
    });
    const apkZone = this.el('fmApkDropzone');
    if (apkZone) {
      apkZone.addEventListener('dragover', (e) => {
        e.preventDefault();
        apkZone.classList.add('drag-over');
      });
      apkZone.addEventListener('dragleave', () => apkZone.classList.remove('drag-over'));
      apkZone.addEventListener('drop', (e) => {
        e.preventDefault();
        apkZone.classList.remove('drag-over');
        const file = e.dataTransfer?.files?.[0];
        if (file) void this.uploadAndInstallApk(file);
      });
    }

    // Image preview lightbox close
    this.el('fmPreviewCloseBtn')?.addEventListener('click', () => {
      this.el('fmPreviewOverlay').hidden = true;
    });
  }

  openDeviceWindow(tab, route) {
    const fingerprint = String(route?.fingerprint || '').toLowerCase();
    if (!route?.isOnline()) { this.app.showToast(t('fm.needConnectToast')); return; }
    if (!this.deviceWindows || !/^[a-f0-9]{64}$/.test(fingerprint)) {
      this.open(tab, '', route);
      return;
    }
    let workspace = this.deviceWindows.get(fingerprint);
    if (!workspace) {
      if (this.deviceWindows.size >= 8) {
        const removable = [...this.deviceWindows].find(([, item]) =>
          item.el('fileManagerOverlay').hidden && !item.activeOperations && !item.apkInstallBusy);
        if (!removable) { this.app.showToast(t('fm.deviceBusy')); return; }
        removable[1].clearSessionCaches();
        removable[1].scope.remove();
        this.deviceWindows.delete(removable[0]);
      }
      const scope = document.createElement('section');
      scope.className = 'fm-device-workspace';
      scope.tabIndex = -1;
      for (const id of ['fileManagerOverlay', 'fmPreviewOverlay']) {
        const clone = this.el(id).cloneNode(true);
        for (const node of [clone, ...clone.querySelectorAll('[id]')]) {
          if (node.id) { node.dataset.fileControl = node.id; node.removeAttribute('id'); }
        }
        clone.hidden = true;
        scope.appendChild(clone);
      }
      document.body.appendChild(scope);
      workspace = new OpalFileBrowserController({ app: this.app, client: route.client, scope, shared: this });
      for (const id of ['fmEntriesWrap','fmStorageBody','fmStorageOverview','fmBreadcrumbs']) workspace.el(id)?.replaceChildren();
      workspace.el('fmPreviewImg')?.removeAttribute('src');
      workspace.el('fmSearchInput').value = '';
      workspace.el('fmApkProgressCard').hidden = true;
      workspace.setStatusBanner('');
      this.deviceWindows.set(fingerprint, workspace);
      workspace.bindEvents();
      const head = workspace.el('fileManagerOverlay').querySelector('.pop-head');
      let drag = null;
      scope.addEventListener('pointerdown', event => {
        this.focusDeviceWindow(workspace);
        this.app.input?.releaseAllInputs?.();
        if (!event.target.closest('button,input,select,textarea,a')) scope.focus({ preventScroll: true });
      });
      scope.addEventListener('keydown', event => {
        event.stopPropagation();
        if (event.key === 'Escape') {
          event.preventDefault();
          if (!workspace.el('fmPreviewOverlay').hidden) workspace.el('fmPreviewOverlay').hidden = true;
          else workspace.close();
        }
      });
      scope.addEventListener('keyup', event => event.stopPropagation());
      scope.addEventListener('paste', event => {
        event.stopPropagation();
        if (event.target?.closest?.('input,textarea,[contenteditable="true"]')) return;
        if (!workspace.route?.isOnline() || workspace.activeTab !== 'files') return;
        const files = Array.from(event.clipboardData?.files || []);
        if (!files.length) return;
        event.preventDefault();
        void workspace.uploadFiles(files);
      });
      head.addEventListener('pointerdown', event => {
        if (event.button !== 0 || event.target.closest('button,input,select')) return;
        const rect = scope.getBoundingClientRect();
        drag = { x: event.clientX - rect.left, y: event.clientY - rect.top };
        head.setPointerCapture(event.pointerId);
      });
      head.addEventListener('pointermove', event => {
        if (!drag) return;
        scope.style.left = Math.max(0, Math.min(innerWidth - scope.offsetWidth, event.clientX - drag.x)) + 'px';
        scope.style.top = Math.max(0, Math.min(innerHeight - 48, event.clientY - drag.y)) + 'px';
      });
      for (const type of ['pointerup','pointercancel','lostpointercapture']) head.addEventListener(type, () => { drag = null; });
      const offset = (this.deviceWindows.size - 1) * 24;
      scope.style.left = Math.min(24 + offset, Math.max(0, innerWidth - Math.min(860, innerWidth - 16) - 8)) + 'px';
      scope.style.top = Math.min(68 + offset, Math.max(0, innerHeight - 96)) + 'px';
    }
    this.focusDeviceWindow(workspace);
    workspace.open(tab, workspace.currentPath, route);
    workspace.scope.focus({ preventScroll: true });
    return workspace;
  }

  showTransferTasks() {
    const dialog = $('fmTransferDialog');
    if (!dialog) return;
    this.app.input?.releaseAllInputs?.();
    if (!dialog.open) dialog.showModal();
    this.renderTransferTasks();
  }

  renderTransferTasks() {
    if (typeof document === 'undefined') return;
    const host = $('fmTransferList');
    if (!host || !$('fmTransferDialog')?.open) return;
    const rows = this.transferTasks.list();
    const nodes = rows.map(row => {
      const card = document.createElement('div');
      card.className = 'fm-transfer-row';
      const label = document.createElement('strong');
      label.textContent = (row.direction === 'upload' ? '↑ ' : '↓ ') + row.name;
      const detail = document.createElement('small');
      detail.textContent = row.device + ' · ' + row.path;
      const status = document.createElement('small');
      status.textContent = t('fm.task.' + row.state) + ' · ' + formatBytes(row.bytes) + ' / ' + formatBytes(row.total);
      const bar = document.createElement('progress');
      bar.max = Math.max(1,row.total);
      bar.value = row.state === 'completed' ? bar.max : row.bytes;
      const actions = document.createElement('div');
      actions.className = 'standalone-history-actions';
      if ((row.state === 'interrupted' || row.state === 'failed') &&
          (!row.path.startsWith('/__opal_offer__/') || this.app.companion.findHostInvitation(row))) {
        const retry = document.createElement('button');
        retry.type = 'button'; retry.className = 'mini-btn';
        retry.textContent = t('fm.taskRetry');
        retry.addEventListener('click', () => {
          const current = this.transferTasks.rows.get(row.id);
          if (!current || current.state === 'active' || current.state === 'completed') return;
          if (current.path.startsWith('/__opal_offer__/')) {
            void this.retryTransfer(current.id); return;
          }
          if (!taskRoute(current, this.app.companion.fileRoutes())) {
            this.app.showToast(t('fm.notConnectedBanner')); return;
          }
          if (current.direction === 'upload') {
            this.pendingUploadRetry = { id: current.id };
            $('fmTransferRetryInput')?.click();
          } else void this.retryTransfer(current.id);
        });
        actions.append(retry);
      }
      if (row.state !== 'active') {
        const remove = document.createElement('button');
        remove.type = 'button'; remove.className = 'mini-btn';
        remove.textContent = t('fm.taskForget');
        remove.addEventListener('click', () => this.transferTasks.forget(row.id));
        actions.append(remove);
      }
      card.append(label,detail,status,bar,actions);
      if (row.error) {
        const error = document.createElement('small');
        error.textContent = row.error; card.append(error);
      }
      return card;
    });
    if (!nodes.length) {
      const empty = document.createElement('p');
      empty.textContent = t('fm.taskEmpty'); nodes.push(empty);
    }
    host.replaceChildren(...nodes);
  }

  async retryTransfer(id, file = null) {
    const row = this.transferTasks.rows.get(id);
    if (!row || !['interrupted','failed'].includes(row.state)) return;
    if (row.path.startsWith('/__opal_offer__/')) {
      const found = this.app.companion.findHostInvitation(row);
      if (!found) { this.app.showToast(t('fm.notConnectedBanner')); return; }
      await this.app.companion.actOnHostOffer(found.entry, found.offer, true);
      return;
    }
    const route = taskRoute(row, this.app.companion.fileRoutes());
    if (!route) { this.app.showToast(t('fm.notConnectedBanner')); return; }
    try {
      if (row.direction === 'download') {
        const listing = await route.client.list(getParentRemotePath(row.path));
        const entry = (listing.entries || []).find(item => item.path === row.path && !item.isDir &&
          Number(item.size) === row.total && Number(item.modifiedMs || 0) === row.version);
        if (!entry || !route.isOnline() || this.transferTasks.rows.get(id) !== row ||
            !['interrupted','failed'].includes(row.state)) throw new Error(t('fm.taskFileChanged'));
        const workspace = this.openDeviceWindow('files', route);
        if (!workspace || workspace.client !== route.client) throw new Error(t('fm.deviceBusy'));
        $('fmTransferDialog')?.close();
        await workspace.downloadEntry(entry);
      } else if (file) {
        if (file.name !== row.name || file.size !== row.total) throw new Error(t('fm.taskFileChanged'));
        const workspace = this.openDeviceWindow('files', route);
        if (!workspace || workspace.client !== route.client) throw new Error(t('fm.deviceBusy'));
        $('fmTransferDialog')?.close();
        await workspace.uploadFiles([file], row);
      }
    } catch (error) { this.app.showToast(error?.message || t('fm.taskFileChanged')); }
  }

  focusDeviceWindow(workspace) {
    for (const item of this.deviceWindows.values()) item.scope.classList.remove('fm-workspace-front');
    workspace.scope.classList.add('fm-workspace-front');
  }

  syncDeviceWindows(routes) {
    if (!this.deviceWindows) return;
    for (const [fingerprint, workspace] of this.deviceWindows) {
      if (workspace.route?.isOnline()) continue;
      const replacement = routes.find(route => route.fingerprint?.toLowerCase() === fingerprint && route.isOnline());
      if (replacement && !workspace.activeOperations && !workspace.apkInstallBusy) {
        workspace.clearSessionCaches();
        workspace.client = replacement.client;
        workspace.route = replacement;
        if (!workspace.el('fileManagerOverlay').hidden) workspace.open(workspace.activeTab, workspace.currentPath, replacement);
      } else {
        if (!workspace.activeOperations && !workspace.apkInstallBusy) {
          workspace.clearSessionCaches();
          workspace.renderEntries();
        }
        workspace.setStatusBanner(t('fm.notConnectedBanner'), 'warn');
      }
    }
  }

  open(initialTab = 'files', initialPath = '', route = this.app.companion.getFileRoute()) {
    if (!route?.isOnline()) {
      this.app.showToast(t('fm.needConnectToast'));
      return;
    }
    if (this.client !== route.client) {
      if (this.activeOperations > 0 || this.apkInstallBusy) {
        this.app.showToast(t('fm.deviceBusy'));
        return;
      }
      this.clearSessionCaches();
      this.currentPath = DEFAULT_REMOTE_ROOT;
      this.client = route.client;
    }
    this.route = route;
    const deviceLabel = this.el('fmDeviceLabel');
    if (deviceLabel) deviceLabel.textContent = route.name || '';
    const overlay = this.el('fileManagerOverlay');
    if (!overlay) return;
    overlay.hidden = false;
    if (initialPath) {
      this.currentPath = normalizeRemotePath(initialPath);
    }
    this.syncDirectOpenThresholdUi();
    this.selectTab(initialTab);
  }

  close() {
    const overlay = this.el('fileManagerOverlay');
    if (overlay) overlay.hidden = true;
    if (this.el('fmPreviewOverlay')) this.el('fmPreviewOverlay').hidden = true;
    if (this.scope && this.scope.contains(document.activeElement)) document.activeElement.blur();
  }

  selectTab(tab) {
    this.activeTab = tab;
    this.el('fmTabFilesBtn')?.classList.toggle('active', tab === 'files');
    this.el('fmTabStorageBtn')?.classList.toggle('active', tab === 'storage');
    this.el('fmTabApkBtn')?.classList.toggle('active', tab === 'apk');

    if (this.el('fmFilesPane')) this.el('fmFilesPane').hidden = tab !== 'files';
    if (this.el('fmStoragePane')) this.el('fmStoragePane').hidden = tab !== 'storage';
    if (this.el('fmApkPane')) this.el('fmApkPane').hidden = tab !== 'apk';

    if (tab === 'files') {
      void this.navigate(this.currentPath);
    } else if (tab === 'storage') {
      if (!this.storageSummary) {
        void this.scanStorage(false);
      } else {
        this.renderStorage();
      }
    }
  }

  selectStorageSubTab(sub) {
    this.storageSubTab = sub;
    this.el('fmSubCategoriesBtn')?.classList.toggle('active', sub === 'categories');
    this.el('fmSubFoldersBtn')?.classList.toggle('active', sub === 'folders');
    this.el('fmSubAppsBtn')?.classList.toggle('active', sub === 'apps');
    this.renderStorageBody();
  }

  setStatusBanner(text, tone = '') {
    renderStatusBanner(this.el('fmStatusBanner'), text, tone);
  }

  renderQuickNav() {
    renderQuickNavList(this.el('fmQuickNavList'), (path) => {
      if (this.activeTab !== 'files') this.selectTab('files');
      void this.navigate(path);
    });
  }

  async navigate(path) {
    const target = normalizeRemotePath(path);
    this.currentPath = target;
    this.selectedPaths.clear();
    this.renderBreadcrumbs();
    this.syncQuickNavActive();
    await this.refreshCurrentDir();
  }

  syncQuickNavActive() {
    const host = this.el('fmQuickNavList');
    if (!host) return;
    host.querySelectorAll('.fm-quick-nav-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.path === this.currentPath);
    });
  }

  renderBreadcrumbs() {
    renderBreadcrumbsBar(this.el('fmBreadcrumbs'), this.currentPath, (p) => void this.navigate(p));
  }

  async refreshCurrentDir() {
    if (!this.route?.isOnline()) {
      this.setStatusBanner(t('fm.notConnectedBanner'), 'warn');
      return;
    }
    const request = ++this.directoryGeneration;
    const client = this.client;
    const path = this.currentPath;
    this.loading = true;
    this.setStatusBanner(t('fm.readingDir', { path: this.currentPath }));
    try {
      const resp = await client.list(path);
      if (request !== this.directoryGeneration || client !== this.client) return;
      this.entries = resp.entries || [];
      this.setStatusBanner('');
    } catch (err) {
      if (request !== this.directoryGeneration || client !== this.client) return;
      this.entries = [];
      this.setStatusBanner(err?.message || t('fm.readDirFail'), 'error');
    } finally {
      if (request === this.directoryGeneration && client === this.client) {
        this.loading = false;
        this.renderEntries();
      }
    }
  }

  syncBatchBar() {
    const bar = this.el('fmBatchBar');
    if (!bar) return;
    const count = this.selectedPaths.size;
    bar.hidden = count === 0;
    const label = this.el('fmSelectedCount');
    if (label) label.textContent = t('fm.selectedCount', { count });
  }

  renderEntries() {
    this.syncBatchBar();
    let list = sortRemoteEntries(this.entries, this.sortBy, this.sortDir);
    if (this.searchQuery) {
      list = list.filter((e) => e.name.toLowerCase().includes(this.searchQuery));
    }
    renderEntriesList(this.el('fmEntriesWrap'), {
      list,
      viewMode: this.viewMode,
      loading: this.loading,
      selectedPaths: this.selectedPaths,
      desktopEnabled: Boolean(this.app.desktop?.enabled),
      directOpenMaxMb: this.directOpenMaxMb,
      onToggleSelect: (path, checked) => {
        if (checked) this.selectedPaths.add(path);
        else this.selectedPaths.delete(path);
        this.syncBatchBar();
      },
      onPopulateGridThumbnail: (entry, iconWrap) => void this._populateGridThumbnail(entry, iconWrap),
      onNavigate: (path) => void this.navigate(path),
      onInstallApk: (path) => void this.installRemoteApk(path),
      onOpenDirectly: (entry) => void this.openEntryDirectly(entry),
      onPreviewImage: (entry) => void this.previewImage(entry),
      onDownload: (entry) => void this.downloadEntry(entry),
      onRename: (entry) => void this.promptRename(entry),
      onDelete: (entries) => void this.confirmDelete(entries),
    });
  }

  _getCachedThumbnail(path) {
    const existing = this.thumbnailCache.get(path);
    if (!existing) return '';
    // Refresh LRU recency order
    this.thumbnailCache.delete(path);
    this.thumbnailCache.set(path, existing);
    return existing;
  }

  _setCachedThumbnail(path, b64) {
    if (!path || !b64) return;
    if (this.thumbnailCache.has(path)) {
      this.thumbnailCache.delete(path);
    }
    this.thumbnailCache.set(path, b64);
    while (this.thumbnailCache.size > MAX_THUMBNAIL_CACHE_ENTRIES) {
      const oldestKey = this.thumbnailCache.keys().next().value;
      if (oldestKey === undefined) break;
      this.thumbnailCache.delete(oldestKey);
    }
  }

  clearSessionCaches() {
    ++this.directoryGeneration;
    this.loading = false;
    this.thumbnailCache.clear();
    this.storageSummary = null;
    this.entries = [];
    this.selectedPaths.clear();
    const desktop = this.app.desktop;
    if (desktop?.enabled && typeof desktop.removeTempPreviewFile === 'function') {
      for (const localPath of this.tempOpenCache.values()) {
        void desktop.removeTempPreviewFile(localPath);
      }
    }
    this.tempOpenCache.clear();
  }

  async _populateGridThumbnail(entry, container) {
    try {
      let b64 = this._getCachedThumbnail(entry.path);
      if (!b64) {
        b64 = await this.client.getThumbnail(entry.path);
        if (b64) this._setCachedThumbnail(entry.path, b64);
      }
      if (!b64 || !container.isConnected) return;
      const img = document.createElement('img');
      img.className = 'fm-thumb-img';
      img.alt = entry.name;
      img.src = b64.startsWith('data:') ? b64 : `data:image/jpeg;base64,${b64}`;
      container.textContent = '';
      container.appendChild(img);
    } catch {
      // Keep emoji icon fallback
    }
  }

  async previewImage(entry) {
    this.setStatusBanner(t('fm.loadingPreview', { name: entry.name }));
    try {
      const b64 = this._getCachedThumbnail(entry.path) || (await this.client.getThumbnail(entry.path));
      if (!b64) throw new Error(t('fm.thumbFail'));
      this._setCachedThumbnail(entry.path, b64);
      const img = this.el('fmPreviewImg');
      const title = this.el('fmPreviewTitle');
      if (img) img.src = b64.startsWith('data:') ? b64 : `data:image/jpeg;base64,${b64}`;
      if (title) title.textContent = `${entry.name} (${formatBytes(entry.size)})`;
      if (this.el('fmPreviewOverlay')) this.el('fmPreviewOverlay').hidden = false;
      this.setStatusBanner('');
    } catch (err) {
      this.setStatusBanner(err?.message || t('fm.previewFail'), 'error');
    }
  }

  async openEntryDirectly(entry) {
    if (!entry || entry.isDir) return;
    const desktop = this.app.desktop;
    const useNativeTemp = desktop?.enabled
      && typeof desktop.beginFileDownload === 'function'
      && typeof desktop.openFileInOs === 'function';

    if (!useNativeTemp) {
      if (isPreviewableImageEntry(entry)) {
        await this.previewImage(entry);
      } else {
        await this.downloadEntry(entry);
      }
      return;
    }

    const cacheKey = `${entry.path}|${entry.size || 0}|${entry.modifiedMs || 0}`;
    const cachedPath = this.tempOpenCache.get(cacheKey);
    if (cachedPath) {
      try {
        await desktop.openFileInOs(cachedPath);
        this.setStatusBanner(t('fm.openedToast', { name: entry.name }), 'ok');
        this.app.showToast(t('fm.openedToast', { name: entry.name }));
        return;
      } catch {
        this.tempOpenCache.delete(cacheKey);
      }
    }

    let sessionId = '';
    this.setStatusBanner(t('fm.opening', { name: entry.name }));
    try {
      const begun = await desktop.beginFileDownload({ fileName: entry.name, subdir: 'temp' });
      sessionId = begun.sessionId;
      let done;
      await this.client.pullFile(entry.path, {
        onFinish: async () => { done = await desktop.finishFileDownload({ sessionId }); sessionId = ''; },
        onChunk: async (chunkBytes) => {
          await desktop.writeFileDownloadChunk({ sessionId, bytes: chunkBytes });
        },
        onProgress: (received, total) => {
          const pct = total > 0 ? Math.min(100, Math.round((received / total) * 100)) : 0;
          this.setStatusBanner(t('fm.openingProgress', { name: entry.name, pct }));
        },
      });
      this.tempOpenCache.set(cacheKey, done.savedPath);
      if (this.tempOpenCache.size > MAX_TEMP_OPEN_CACHE_ENTRIES) {
        const oldestKey = this.tempOpenCache.keys().next().value;
        if (oldestKey) {
          const evictedPath = this.tempOpenCache.get(oldestKey);
          this.tempOpenCache.delete(oldestKey);
          if (evictedPath && typeof desktop.removeTempPreviewFile === 'function') {
            void desktop.removeTempPreviewFile(evictedPath);
          }
        }
      }
      await desktop.openFileInOs(done.savedPath);
      this.setStatusBanner(t('fm.openedToast', { name: entry.name }), 'ok');
      this.app.showToast(t('fm.openedToast', { name: entry.name }), {
        actionText: t('cast.openLocationAction'),
        actionFn: () => void desktop.revealInExplorer(done.savedPath),
      });
    } catch (err) {
      if (sessionId) {
        await desktop.abortFileDownload({ sessionId }).catch(() => {});
      }
      this.setStatusBanner(err?.message || t('fm.openFail', { name: entry.name }), 'error');
    }
  }

  async downloadEntry(entry) {
    if (!entry || entry.isDir || !this.route?.isOnline()) return;
    const fp = String(this.route.fingerprint || '').toLowerCase();
    const total = Number(entry.size);
    const track = /^[a-f0-9]{64}$/.test(fp) && Number.isSafeInteger(total) && total >= 0 && total <= 4 * 1024 ** 3;
    const task = track ? this.transferTasks.begin({ fingerprint: fp, device: this.route.name || fp.slice(0,8),
      direction: 'download', path: entry.path, name: entry.name, total, version: Number(entry.modifiedMs || 0) }) : null;
    if (track && !task) return;
    try { await this.performDownload(entry, task); }
    catch (error) { this.transferTasks.finish(task, 'failed', error?.message); throw error; }
    finally { this.transferTasks.finish(task, 'failed', t('fm.downloadFail', { name: entry.name })); }
  }

  async performDownload(entry, task) {
    const progress = received => this.transferTasks.progress(task, received);
    const finish = (state, error) => this.transferTasks.finish(task, state, error);
    const desktop = this.app.desktop;
    const useNativeStream = desktop?.enabled && typeof desktop.beginFileDownload === 'function';
    const client = this.client;
    const fp = String(this.route.fingerprint || '').toLowerCase();
    const total = Number(entry.size);
    const route = this.route;
    const invitation = entry.invitation === true;
    const canPreserve = error => !error?.resumeRejected &&
      (invitation ? route.isOnline() && /timeout|超时/i.test(error?.message || '') : !route.isOnline());
    if (!Number.isSafeInteger(total) || total < 0 || total > 4 * 1024 ** 3 ||
        (!useNativeStream && !supportsBrowserDownloadStore() && total > 64 * 1024 ** 2)) {
      finish('failed', t('companion.shareStorageRequired'));
      this.setStatusBanner(t('companion.shareStorageRequired'), 'error');
      return;
    }
    if (useNativeStream && typeof desktop.suspendFileDownload === 'function' &&
        /^[a-f0-9]{64}$/.test(fp) && Number.isSafeInteger(total) && total >= 0 && total <= 4 * 1024 ** 3) {
      const key = JSON.stringify([fp, entry.path, total, Number(entry.modifiedMs || 0)]);
      let sessionId = '';
      try {
        const checkpointKey = await hashBlob(new Blob([key]));
        if (!route.isOnline()) throw new Error('Disconnected');
        const begun = await desktop.beginFileDownload({ fileName: entry.name, subdir: 'downloads',
          checkpointKey, expectedTotal: total });
        sessionId = begun.sessionId;
        const checkpoint = await desktop.fileDownloadCheckpoint({ sessionId });
        if (!route.isOnline()) throw new Error('Disconnected');
        let done;
        await client.pullFile(entry.path, {
          onFinish: async () => { done = await desktop.finishFileDownload({ sessionId }); sessionId = ''; },
          requiredTotal: total,
          resume: checkpoint.offset ? { ...checkpoint, total } : null,
          onStart: ({ totalSize }) => {
            if (totalSize !== total) throw new Error('Remote file size changed');
          },
          onChunk: bytes => desktop.writeFileDownloadChunk({ sessionId, bytes }),
          onProgress: (received, size) => {
            progress(received);
            this.setStatusBanner(t('fm.downloadingProgress', {
              name: entry.name, pct: size > 0 ? Math.round(received / size * 100) : 100, received: formatBytes(received),
            }));
          },
        });
        finish('completed');
        this.setStatusBanner(t('fm.downloadedTo', { path: done.savedPath }), 'ok');
        this.app.showToast(t('fm.downloadedToast', { name: entry.name }), {
          actionText: t('cast.openLocationAction'),
          actionFn: () => void desktop.revealInExplorer(done.savedPath),
        });
      } catch (error) {
        const preserve = !!sessionId && canPreserve(error);
        if (sessionId) {
          try {
            if (preserve) await desktop.suspendFileDownload({ sessionId });
            else await desktop.abortFileDownload({ sessionId });
          } catch (cleanupError) {
            this.setStatusBanner(cleanupError?.message || 'Checkpoint close failed', 'error');
            return;
          }
        }
        finish(preserve ? 'interrupted' : 'failed', error?.message);
        this.setStatusBanner(preserve ? t('fm.resumeAvailable') : error?.message || t('fm.downloadFail', { name: entry.name }), preserve ? 'warn' : 'error');
      }
      return;
    }
    if (!useNativeStream && supportsBrowserDownloadStore() && /^[a-f0-9]{64}$/.test(fp) &&
        Number.isSafeInteger(total) && total >= 0 && total <= 4 * 1024 ** 3) {
      const key = JSON.stringify([fp, entry.path, total, Number(entry.modifiedMs || 0)]);
      let disk = null;
      let preserve = false;
      try {
        this.setStatusBanner(t('fm.downloading', { name: entry.name }));
        disk = await openBrowserDownload(key, total, () => route.isOnline());
        if (!route.isOnline()) throw new Error('Disconnected');
        await client.pullFile(entry.path, {
          onFinish: async result => {
            const file = await disk.finish();
            triggerBrowserBlobDownload(file, result.fileName || entry.name);
            preserve = true;
          },
          requiredTotal: total,
          resume: disk.offset ? { offset: disk.offset, total, prefix: disk.prefix } : null,
          onStart: ({ totalSize }) => {
            if (totalSize !== total) throw new Error('Remote file size changed');
          },
          onChunk: bytes => disk.write(bytes),
          onProgress: (received, size) => {
            progress(received);
            this.setStatusBanner(t('fm.downloadingProgress', {
              name: entry.name, pct: size > 0 ? Math.round(received / size * 100) : 100, received: formatBytes(received),
            }));
          },
        });
        finish('completed');
        this.setStatusBanner(t('fm.downloadedToast', { name: entry.name }), 'ok');
      } catch (error) {
        preserve = !!disk && canPreserve(error);
        finish(preserve ? 'interrupted' : 'failed', error?.message);
        this.setStatusBanner(preserve ? t('fm.resumeAvailable') : error?.message || t('fm.downloadFail', { name: entry.name }), preserve ? 'warn' : 'error');
      } finally {
        if (disk) await disk.close(preserve).catch(error => this.setStatusBanner(error?.message || 'Checkpoint close failed', 'error'));
      }
      return;
    }
    // Browser checkpoint storage is bounded. Native downloads stream to disk.
    const resumable = /^[a-f0-9]{64}$/.test(fp) && Number.isSafeInteger(total) && total > 0 &&
      total <= (useNativeStream ? 4 * 1024 ** 3 : 64 * 1024 ** 2) &&
      (useNativeStream ? typeof desktop.fileDownloadCheckpoint === 'function' : !!globalThis.crypto?.subtle);
    const key = resumable ? JSON.stringify([fp, entry.path, total, Number(entry.modifiedMs || 0)]) : '';
    if (key && this.downloadCheckpoints.get(key)?.busy) return;
    let job = key ? this.downloadCheckpoints.get(key) : null;
    if (!job) {
      job = { sessionId: '', chunks: [], received: 0, busy: true, total };
      if (key) {
        // Retain at most four native jobs or one browser job (64 MiB).
        const cap = useNativeStream ? 4 : 1;
        while (this.downloadCheckpoints.size >= cap) {
          const victim = Array.from(this.downloadCheckpoints.entries()).find(([, value]) => !value.busy);
          if (!victim) break;
          this.downloadCheckpoints.delete(victim[0]);
          if (victim[1].sessionId) void desktop.abortFileDownload({ sessionId: victim[1].sessionId }).catch(() => {});
        }
        if (this.downloadCheckpoints.size >= cap) {
          this.setStatusBanner(t('fm.deviceBusy'), 'warn');
          return;
        }
        this.downloadCheckpoints.set(key, job);
      }
    }
    job.busy = true;
    this.setStatusBanner(t('fm.downloading', { name: entry.name }));
    try {
      let resume = null;
      if (useNativeStream) {
        if (!job.sessionId) {
          const begun = await desktop.beginFileDownload({ fileName: entry.name, subdir: 'downloads' });
          job.sessionId = begun.sessionId;
        } else {
          const checkpoint = await desktop.fileDownloadCheckpoint({ sessionId: job.sessionId });
          if (checkpoint.offset > 0) resume = { ...checkpoint, total };
          job.received = checkpoint.offset;
        }
      } else if (key && job.received > 0) {
        const data = await new Blob(job.chunks).arrayBuffer();
        const digest = await globalThis.crypto.subtle.digest('SHA-256', data);
        const prefix = Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
        resume = { offset: data.byteLength, total, prefix };
      }
      let done;
      await client.pullFile(entry.path, {
        onFinish: async result => {
          if (useNativeStream) {
            done = await desktop.finishFileDownload({ sessionId: job.sessionId });
            job.sessionId = '';
          } else {
            triggerBrowserBlobDownload(key ? new Blob(job.chunks) : result.bytes, result.fileName || entry.name);
          }
        },
        requiredTotal: total,
        resume,
        onStart: key ? ({ totalSize }) => {
          if (totalSize !== total) throw new Error('Remote file size changed; refresh the directory');
        } : null,
        onChunk: useNativeStream
          ? async (bytes) => { job.received = await desktop.writeFileDownloadChunk({ sessionId: job.sessionId, bytes }); }
          : key ? (bytes) => {
              if (job.received + bytes.byteLength > total) throw new Error('Download size changed');
              job.chunks.push(bytes);
              job.received += bytes.byteLength;
            } : null,
        onProgress: (received, size) => {
          progress(received);
          const pct = size > 0 ? Math.min(100, Math.round((received / size) * 100)) : 0;
          this.setStatusBanner(t('fm.downloadingProgress', { name: entry.name, pct, received: formatBytes(received) }));
        },
      });
      if (useNativeStream) {
        this.setStatusBanner(t('fm.downloadedTo', { path: done.savedPath }), 'ok');
        this.app.showToast(t('fm.downloadedToast', { name: entry.name }), {
          actionText: t('cast.openLocationAction'),
          actionFn: () => void desktop.revealInExplorer(done.savedPath),
        });
      } else {
        this.setStatusBanner(t('fm.downloadedToast', { name: entry.name }), 'ok');
      }
      if (key) this.downloadCheckpoints.delete(key);
      finish('completed');
    } catch (err) {
      if (key && job.received > 0 && canPreserve(err)) {
        finish('interrupted', err?.message);
        this.setStatusBanner(t('fm.resumeAvailable'), 'warn');
      } else {
        if (key) this.downloadCheckpoints.delete(key);
        if (job.sessionId) await desktop.abortFileDownload({ sessionId: job.sessionId }).catch(() => {});
        finish('failed', err?.message);
        this.setStatusBanner(err?.message || t('fm.downloadFail', { name: entry.name }), 'error');
      }
    } finally {
      job.busy = false;
    }
  }

  async downloadSelectedEntries() {
    const selected = this.entries.filter((e) => this.selectedPaths.has(e.path) && !e.isDir);
    if (!selected.length) {
      this.app.showToast(t('fm.selectFilesToast'));
      return;
    }
    for (const item of selected) {
      await this.downloadEntry(item);
    }
    this.selectedPaths.clear();
    this.renderEntries();
  }

  async deleteSelectedEntries() {
    const selected = this.entries.filter((e) => this.selectedPaths.has(e.path));
    if (!selected.length) return;
    await this.confirmDelete(selected);
  }

  async uploadFiles(files, retryTask = null) {
    if (!files?.length || !this.route?.isOnline()) return;
    const route = this.route;
    const client = this.client;
    const fp = String(route.fingerprint || '').toLowerCase();
    if (retryTask && (retryTask.fingerprint !== fp || files.length !== 1)) return;
    const directory = retryTask ? getParentRemotePath(retryTask.path) : this.currentPath;
    for (const file of files) {
      if (!route.isOnline()) return;
      this.setStatusBanner(t('fm.uploading', { name: file.name }));
      let key = '', job = null, task = null;
      try {
        const remoteName = joinRemotePath(directory, file.name);
        if (!remoteName || !file.name || /[\\/]/.test(file.name) || file.name === '.' || file.name === '..') throw new Error('Invalid file name');
        if (/^[a-f0-9]{64}$/.test(fp) && globalThis.crypto?.getRandomValues &&
            typeof file.slice === 'function' && Number.isSafeInteger(file.size) && file.size <= 4 * 1024 ** 3) {
          const hash = await hashBlob(file, { alive: () => route.isOnline() });
          if (retryTask && (remoteName !== retryTask.path || file.size !== retryTask.total || hash !== retryTask.version)) {
            throw new Error(t('fm.taskFileChanged'));
          }
          task = this.transferTasks.begin({ fingerprint: fp, device: route.name || fp.slice(0,8),
            direction: 'upload', path: remoteName, name: file.name, total: file.size, version: hash });
          if (!task) return;
          key = JSON.stringify([fp, remoteName, file.size, hash]);
          job = this.uploadCheckpoints.get(key);
          if (job?.busy) { job = null; return; }
          if (job && Date.now() - job.updated >= UPLOAD_TTL) {
            this.uploadCheckpoints.delete(key);
            job = null;
          }
          if (!job) {
            if (this.uploadCheckpoints.size >= 8) {
              const victim = Array.from(this.uploadCheckpoints.entries()).find(([, value]) => !value.busy);
              if (!victim) return;
              this.uploadCheckpoints.delete(victim[0]);
            }
            job = { token: hexBytes(crypto.getRandomValues(new Uint8Array(32))), hash, attempted: false, busy: false, updated: Date.now() };
            this.uploadCheckpoints.set(key, job);
          }
          job.busy = true;
        }
        if (retryTask && !task) throw new Error(t('fm.taskFileChanged'));
        if (!route.isOnline()) throw new Error('Disconnected');
        if (!job) throw new Error('Authenticated resumable upload unavailable');
        const resume = { token: job.token, hash: job.hash };
        if (job) {
          job.attempted = true;
          job.updated = Date.now();
          this.saveUploadCheckpoints();
        }
        await client.uploadFile(file, {
          remoteName,
          resume,
          onProgress: (sent, total) => {
            this.transferTasks.progress(task, sent);
            const pct = total > 0 ? Math.round((sent / total) * 100) : 100;
            this.setStatusBanner(t('fm.uploadingProgress', { name: file.name, pct }));
          },
        });
        if (key) this.uploadCheckpoints.delete(key);
        this.saveUploadCheckpoints();
        this.transferTasks.finish(task, 'completed');
        this.app.showToast(t('fm.uploadedToast', { name: file.name }));
      } catch (err) {
        if (job && (!route.isOnline() || err?.uploadOutcomeUnknown)) {
          this.transferTasks.finish(task, 'interrupted', err?.message);
          job.updated = Date.now();
          this.saveUploadCheckpoints();
          this.setStatusBanner(t('fm.uploadResumeAvailable'), 'warn');
        } else {
          this.transferTasks.finish(task, 'failed', err?.message);
          if (key) this.uploadCheckpoints.delete(key);
          this.saveUploadCheckpoints();
          this.setStatusBanner(err?.message || t('fm.uploadFail', { name: file.name }), 'error');
        }
        return;
      } finally {
        if (job) job.busy = false;
        this.transferTasks.finish(task, 'failed', t('fm.uploadFail', { name: file.name }));
      }
    }
    this.setStatusBanner(t('fm.uploadDone'), 'ok');
    if (route.isOnline() && this.currentPath === directory && this.client === client) await this.refreshCurrentDir();
  }

  async promptMkdir() {
    const name = window.prompt(t('fm.mkdirPrompt'), '');
    if (!name || !name.trim()) return;
    try {
      await this.client.mkdir(joinRemotePath(this.currentPath, name.trim()));
      await this.refreshCurrentDir();
      this.app.showToast(t('fm.mkdirToast', { name: name.trim() }));
    } catch (err) {
      this.setStatusBanner(err?.message || t('fm.mkdirFail'), 'error');
    }
  }

  async promptRename(entry) {
    const nextName = window.prompt(t('fm.renamePrompt'), entry.name);
    if (!nextName || !nextName.trim() || nextName.trim() === entry.name) return;
    const parent = getParentRemotePath(entry.path);
    const nextPath = joinRemotePath(parent, nextName.trim());
    try {
      await this.client.rename(entry.path, nextPath);
      await this.refreshCurrentDir();
      this.app.showToast(t('fm.renameToast', { name: nextName.trim() }));
    } catch (err) {
      this.setStatusBanner(err?.message || t('fm.renameFail'), 'error');
    }
  }

  async confirmDelete(list) {
    const msg = list.length === 1
      ? t('fm.deleteConfirmOne', { name: list[0].name })
      : t('fm.deleteConfirmMany', { count: list.length });
    if (!window.confirm(msg)) return;
    for (const item of list) {
      try {
        await this.client.deletePath(item.path);
        this.selectedPaths.delete(item.path);
      } catch (err) {
        this.setStatusBanner(err?.message || t('fm.deleteFail', { name: item.name }), 'error');
        break;
      }
    }
    await this.refreshCurrentDir();
  }

  // ==================== 3-TAB STORAGE SPACE ANALYZER ====================

  async scanStorage(force = false) {
    if (this.storageLoading) return;
    if (!force && this.storageSummary) {
      this.renderStorage();
      return;
    }
    this.storageLoading = true;
    this.setStatusBanner(t('fm.scanningStorage'));
    try {
      this.storageSummary = await this.client.scanStorage(DEFAULT_REMOTE_ROOT, 4);
      this.setStatusBanner('');
    } catch (err) {
      this.setStatusBanner(err?.message || t('fm.scanFail'), 'error');
    } finally {
      this.storageLoading = false;
      this.renderStorage();
    }
  }

  renderStorage() {
    renderStorageOverview(this.el('fmStorageOverview'), this.storageSummary, this.storageLoading);
    this.renderStorageBody();
  }

  renderStorageBody() {
    const host = this.el('fmStorageBody');
    if (!host) return;
    host.textContent = '';
    const summary = this.storageSummary;
    if (!summary) return;

    if (this.storageSubTab === 'categories') {
      renderStorageCategories(host, summary, {
        onDownload: (entry) => void this.downloadEntry(entry),
        onDeleteLargeFile: async (f) => {
          await this.confirmDelete([{ name: f.name, path: f.path }]);
          void this.scanStorage(true);
        },
      });
    } else if (this.storageSubTab === 'folders') {
      renderStorageFolders(host, summary, (folderPath) => {
        this.currentPath = normalizeRemotePath(folderPath);
        this.selectTab('files');
      });
    } else {
      renderStorageApps(host, summary, (pkg, label) => {
        // Launching a window is a casting action, not a file operation.
        // Do not route an app selected on another phone to the cast target.
        const active = this.app.companion.getFileRoute();
        if (!this.route?.isOnline() || active?.client !== this.client) {
          this.app.showToast(t('fm.selectCastTarget'));
          return;
        }
        this.app.launchPopoutByPackage(pkg, label);
      });
    }
  }

  // ==================== WIRELESS APK INSTALLER ====================

  _renderApkProgress(opts) {
    renderApkProgressCard(opts, this.el);
  }

  async uploadAndInstallApk(file) {
    if (this.apkInstallBusy) {
      this.app.showToast(t('fm.apkBusyToast'));
      return;
    }
    const format = inferApkFormat(file.name);
    if (!format) {
      this.app.showToast(t('fm.apkBadFormatToast'));
      return;
    }
    this.apkInstallBusy = true;
    this._renderApkProgress({
      stageLabel: t('fm.apkUploading', { name: file.name }),
      progress: 5,
      detail: t('fm.apkUploadDetail', { size: formatBytes(file.size), format: format.toUpperCase() }),
    });

    try {
      const ack = await this.client.uploadFile(file, {
        remoteName: '@apk_stage/' + file.name,
        onProgress: (sent, total) => {
          const pct = total > 0 ? Math.round((sent / total) * 45) : 45;
          this._renderApkProgress({
            stageLabel: t('fm.apkUploadingProgress', { name: file.name, pct: Math.round((sent / Math.max(1, total)) * 100) }),
            progress: pct,
            detail: `${formatBytes(sent)} / ${formatBytes(total)}`,
          });
        },
      });
      await this._runApkInstall(ack.remotePath, format);
    } catch (err) {
      this._renderApkProgress({
        stageLabel: t('fm.apkUploadFail'),
        progress: 100,
        detail: err?.message || t('common.unknownError'),
        tone: 'error',
      });
    } finally {
      this.apkInstallBusy = false;
    }
  }

  async installRemoteApk(remotePath) {
    this.selectTab('apk');
    if (this.apkInstallBusy) {
      this.app.showToast(t('fm.apkBusyToast'));
      return;
    }
    const format = inferApkFormat(remotePath);
    if (!format) {
      this.app.showToast(t('fm.apkUnsupportedToast'));
      return;
    }
    this.apkInstallBusy = true;
    try {
      await this._runApkInstall(remotePath, format);
    } catch (err) {
      this._renderApkProgress({
        stageLabel: t('fm.apkInstallFail'),
        progress: 100,
        detail: err?.message || t('common.unknownError'),
        tone: 'error',
      });
    } finally {
      this.apkInstallBusy = false;
    }
  }

  async _runApkInstall(remotePath, format) {
    const replaceExisting = this.el('fmApkReplaceCheck') ? this.el('fmApkReplaceCheck').checked : true;
    const allowDowngrade = this.el('fmApkDowngradeCheck') ? this.el('fmApkDowngradeCheck').checked : false;
    this._renderApkProgress({
      stageLabel: t('fm.apkSentPreparing'),
      progress: 50,
      detail: remotePath,
    });
    const res = await this.client.installApk(remotePath, {
      format,
      replaceExisting,
      allowDowngrade,
      onStatus: (st) => {
        const mappedPct = 50 + Math.round((st.progress || 0) * 0.5);
        const stageKey = APK_STAGE_KEYS[st.stage];
        this._renderApkProgress({
          stageLabel: stageKey ? t(stageKey) : (st.stage || t('fm.apkInstallingFallback')),
          progress: mappedPct,
          detail: st.message || st.packageName || remotePath,
          tone: st.stage === 'succeeded' ? 'ok' : st.stage === 'failed' ? 'error' : '',
        });
      },
    });
    this._renderApkProgress({
      stageLabel: t('fm.apkStageSucceeded'),
      progress: 100,
      detail: res.packageName ? t('fm.apkSuccessDetailPkg', { pkg: res.packageName }) : (res.message || t('fm.apkSuccessDetailDefault')),
      tone: 'ok',
    });
    this.app.showToast(t('fm.apkSuccessToast', { pkg: res.packageName ? ` (${res.packageName})` : '' }));
  }
}
