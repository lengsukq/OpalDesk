const decoder = new TextDecoder();
export const MAX_HOST_SHARE_BYTES = 512 * 1024 ** 2;
export function validatedWebLink(raw) {
  if (typeof raw !== 'string' || raw.length > 2048 || /[\\\s\x00-\x1f\x7f]/.test(raw) || !/^https?:\/\//i.test(raw)) return null;
  try {
    const url = new URL(raw);
    return url.hostname && !url.username && !url.password && url.href.length <= 2048 ? url.href : null;
  } catch { return null; }
}
export function decodeHostFileInvitation(payload, now = Date.now()) {
  if (payload.byteLength > 4096) return null;
  let obj;
  try { obj = JSON.parse(decoder.decode(payload)); } catch { return null; }
  if (!['file_offer', 'link_offer'].includes(obj?.action) || !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/.test(obj.id || '') ||
      typeof obj.name !== 'string' || !obj.name || obj.name.startsWith('.') || obj.name.trim() !== obj.name ||
      /[\\/:*?"<>|\x00-\x1f\x7f]/.test(obj.name) || new TextEncoder().encode(obj.name).length > 255 ||
      !Number.isSafeInteger(obj.size) || obj.size < 0 || obj.size > MAX_HOST_SHARE_BYTES ||
      !Number.isSafeInteger(obj.ttlMs) || obj.ttlMs < 1 || obj.ttlMs > 600000) return null;
  const url = obj.action === 'link_offer' ? validatedWebLink(obj.url) : null;
  if (obj.action === 'link_offer' && (!url || obj.size !== 0)) return null;
  return Object.freeze({ id: obj.id, name: obj.name, size: obj.size, path: '/__opal_offer__/' + obj.id, expiresAt: now + obj.ttlMs, ...(url ? {url} : {}) });
}
