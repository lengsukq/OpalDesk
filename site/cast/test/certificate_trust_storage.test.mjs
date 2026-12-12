import test from 'node:test';
import assert from 'node:assert/strict';
import { STORAGE_DEVICES, loadSavedDevices, saveDeviceRecord } from '../js/cast_storage.js';

test('browser history migrates old address tokens and never stores new credentials', () => {
  const original = globalThis.localStorage;
  const values = new Map([[STORAGE_DEVICES, JSON.stringify([
    { host: '192.168.1.10', port: 19878, deviceName: 'Phone', permanent: true, authToken: 'old-token' },
    null,
  ])]]);
  globalThis.localStorage = { getItem: (k) => values.get(k), setItem: (k, v) => values.set(k, v) };
  try {
    assert.deepEqual(loadSavedDevices(), [{ host: '192.168.1.10', port: 19878, deviceName: 'Phone' }]);
    assert.equal(values.get(STORAGE_DEVICES).includes('old-token'), false);
    saveDeviceRecord({ host: '192.168.1.99', port: 19878, authToken: 'new-token', permanent: true });
    assert.equal(values.get(STORAGE_DEVICES).includes('new-token'), false);
    assert.equal(values.get(STORAGE_DEVICES).includes('permanent'), false);
  } finally {
    globalThis.localStorage = original;
  }
});
