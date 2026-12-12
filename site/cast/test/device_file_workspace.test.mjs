import test from 'node:test';
import assert from 'node:assert/strict';
import { OpalFileBrowserController } from '../js/file_browser_controller.js';
import { renderApkProgressCard } from '../js/file_browser_view.js';

test('file workspace controls and APK progress are isolated by scope', () => {
  function workspace() {
    const controls = new Map();
    const scope = { querySelector(selector) {
      if (!controls.has(selector)) controls.set(selector, { hidden: true, style: {}, textContent: '' });
      return controls.get(selector);
    }};
    return new OpalFileBrowserController({ app: {}, client: {}, scope });
  }
  const a = workspace(), b = workspace();
  assert.notEqual(a.el('fmApkProgressFill'), b.el('fmApkProgressFill'));
  renderApkProgressCard({ stageLabel: 'A', progress: 35 }, a.el);
  renderApkProgressCard({ stageLabel: 'B', progress: 80 }, b.el);
  assert.equal(a.el('fmApkProgressFill').style.width, '35%');
  assert.equal(b.el('fmApkProgressFill').style.width, '80%');
  assert.equal(a.el('fmApkStageText').textContent, 'A');
  assert.equal(b.el('fmApkStageText').textContent, 'B');
});

test('native download task records success and disconnect without losing the original target', async () => {
  let online = true, suspended = false;
  const desktop = {
    enabled: true,
    beginFileDownload: async () => ({ sessionId: 'native-task' }),
    fileDownloadCheckpoint: async () => ({ offset: 0, prefix: '' }),
    writeFileDownloadChunk: async () => {},
    finishFileDownload: async () => ({ savedPath: 'report.txt' }),
    suspendFileDownload: async () => { suspended = true; },
    abortFileDownload: async () => {},
  };
  const client = { pullFile: async (_, options) => {
    options.onStart({totalSize: 6});
    options.onProgress(3, 6);
    if (suspended === false && online === false) throw new Error('Disconnected');
    if (client.interrupt) { online = false; throw new Error('Disconnected'); }
    await options.onFinish?.({fileName:'report.txt'});
  }};
  const controller = new OpalFileBrowserController({app:{desktop,showToast(){}},client});
  controller.route = {name:'A',fingerprint:'a'.repeat(64),isOnline:()=>online};
  controller.setStatusBanner = () => {};
  const entry = {path:'/sdcard/report.txt',name:'report.txt',size:6,modifiedMs:1};
  await controller.downloadEntry(entry);
  assert.equal(controller.transferTasks.list()[0].state,'completed');
  client.interrupt = true;
  await controller.downloadEntry({...entry,modifiedMs:2});
  assert.equal(controller.transferTasks.list().find(row=>row.version===2).state,'interrupted');
  assert.equal(suspended,true);
});

test('upload retry rejects changed content before transmitting', async () => {
  const client = {uploadFile: async () => assert.fail('changed upload must not be sent')};
  const controller = new OpalFileBrowserController({app:{showToast(){}},client});
  controller.route = {name:'A',fingerprint:'a'.repeat(64),isOnline:()=>true};
  controller.setStatusBanner = () => {};
  const file = new Blob(['bad']);
  Object.defineProperty(file,'name',{value:'report.txt'});
  await controller.uploadFiles([file], {
    fingerprint:'a'.repeat(64),path:'/sdcard/report.txt',name:'report.txt',total:3,version:'b'.repeat(64)
  });
  assert.equal(controller.transferTasks.list().length,0);
});

test('reconnect only replaces the original fingerprint and never replaces a busy workspace', () => {
  const controller = new OpalFileBrowserController({ app: {}, client: {} });
  const fp = 'a'.repeat(64);
  const oldClient = {};
  const replacement = { fingerprint: fp, client: {}, isOnline: () => true };
  const other = { fingerprint: 'b'.repeat(64), client: {}, isOnline: () => true };
  const workspace = {
    client: oldClient, route: { fingerprint: fp, isOnline: () => false },
    activeOperations: 1, apkInstallBusy: false, currentPath: '/sdcard/DCIM', activeTab: 'files',
    clearSessionCaches() {}, renderEntries() {}, setStatusBanner() {},
    el: () => ({ hidden: false }),
    open(tab, path, route) { this.opened = [tab, path, route]; },
  };
  controller.deviceWindows.set(fp, workspace);
  controller.syncDeviceWindows([other, replacement]);
  assert.equal(workspace.client, oldClient);
  workspace.activeOperations = 0;
  controller.syncDeviceWindows([other]);
  assert.equal(workspace.client, oldClient);
  controller.syncDeviceWindows([other, replacement]);
  assert.equal(workspace.client, replacement.client);
  assert.deepEqual(workspace.opened, ['files','/sdcard/DCIM',replacement]);
});
