import test from 'node:test';
import assert from 'node:assert/strict';
import { decodeHostFileInvitation, MAX_HOST_SHARE_BYTES, validatedWebLink } from '../js/host_file_invitation.js';

const id = '01234567-89ab-cdef-0123-456789abcdef';
test('web link invites require a valid HTTP(S) URL and cannot carry file bytes', () => {
  assert.equal(decode({action:'link_offer', url:'https://example.com/', size:0}).url, 'https://example.com/');
  assert.equal(decode({action:'link_offer', url:'https://example.com/', size:1}), null);
  for (const url of ['javascript:alert(1)', 'file:///tmp/a', 'intent://a', 'https://u:p@example.com', 'https://example.com\\evil', 'https://example.com\n']) {
    assert.equal(validatedWebLink(url), null);
    assert.equal(decode({action:'link_offer', url, size:0}), null);
  }
});
const decode = overrides => decodeHostFileInvitation(new TextEncoder().encode(JSON.stringify({
  action: 'file_offer', id, name: '报告.pdf', size: 42, ttlMs: 600000, ...overrides,
})), 1000);
test('invitation metadata remains bounded and path is derived from the offer ID', () => {
  assert.deepEqual(decode({ path: '/sdcard/secret' }), { id, name: '报告.pdf', size: 42,
    path: `/__opal_offer__/${id}`, expiresAt: 601000 });
  for (const name of ['../secret', 'a/b', 'a\\b', '.hidden', 'a:b', 'a\0b', 'a'.repeat(256)]) assert.equal(decode({name}), null);
  for (const size of [-1, 1.5, MAX_HOST_SHARE_BYTES + 1, '42']) assert.equal(decode({size}), null);
  for (const ttlMs of [0, -1, 600001]) assert.equal(decode({ttlMs}), null);
  assert.equal(decode({ id: '../x' }), null);
  assert.equal(decode({ action: 'posted' }), null);
});
