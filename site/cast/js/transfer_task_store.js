// Shared across all file workspaces. Persist display metadata only; upload
// capabilities and file checkpoints remain in their existing dedicated stores.
const KEY = 'opalcast-transfer-tasks-v1';
const LIMIT = 64;
const TTL = 24 * 60 * 60 * 1000;
const valid = row => row && /^[a-f0-9]{64}$/.test(row.fingerprint) &&
  ['upload','download'].includes(row.direction) && typeof row.path === 'string' &&
  row.path.startsWith('/') && typeof row.name === 'string' &&
  Number.isSafeInteger(row.total) && row.total >= 0 && row.total <= 4 * 1024 ** 3 &&
  (row.direction === 'upload' ? /^[a-f0-9]{64}$/.test(row.version) : Number.isFinite(row.version));
const keyFor = row => JSON.stringify([row.direction,row.fingerprint,row.path,row.total,row.version]);

export class TransferTaskStore {
  constructor({ storage, now = Date.now, onChange = () => {} } = {}) {
    try { this.storage = storage === undefined ? globalThis.localStorage : storage; } catch { this.storage = null; }
    this.now = now;
    this.onChange = onChange;
    this.rows = new Map();
    try {
      for (const row of JSON.parse(this.storage?.getItem(KEY) || '[]')) {
        if (!valid(row) || !Number.isFinite(row.updated) || now() - row.updated > TTL ||
            row.updated > now() || !['active','interrupted','failed','completed'].includes(row.state)) continue;
        const id = keyFor(row);
        this.rows.set(id, { ...row, id, state: row.state === 'active' ? 'interrupted' : row.state,
          bytes: Math.max(0, Math.min(row.total, Number(row.bytes) || 0)) });
        if (this.rows.size >= LIMIT) break;
      }
    } catch { /* unavailable/corrupt storage: session-only */ }
  }
  list() { return [...this.rows.values()].sort((a,b) => b.updated - a.updated); }
  begin(meta) {
    if (!valid(meta)) return null;
    const id = keyFor(meta);
    const old = this.rows.get(id);
    if (old?.state === 'active') return null;
    if (!old && this.rows.size >= LIMIT) {
      const victim = this.list().reverse().find(row => row.state !== 'active');
      if (!victim) return null;
      this.rows.delete(victim.id);
    }
    const row = { ...meta, id, bytes: 0, state: 'active', updated: this.now(), error: '' };
    this.rows.set(id,row);
    this.changed();
    return row;
  }
  progress(row, bytes) {
    if (this.rows.get(row?.id) !== row || row.state !== 'active') return;
    row.bytes = Math.max(0, Math.min(row.total, Number(bytes) || 0));
    // Avoid per-chunk localStorage writes and full list rerender.
    if (this.now() - row.updated >= 500) {
      row.updated = this.now();
      this.changed();
    }
  }
  finish(row, state, error = '') {
    if (this.rows.get(row?.id) !== row || row.state !== 'active') return;
    if (!['interrupted','failed','completed'].includes(state)) return;
    row.state = state; row.error = String(error || '').slice(0, 500);
    if (state === 'completed') row.bytes = row.total;
    row.updated = this.now();
    this.changed();
  }
  forget(id) {
    if (this.rows.get(id)?.state === 'active') return false;
    this.rows.delete(id);
    this.changed();
    return true;
  }
  changed() {
    try { this.storage?.setItem(KEY, JSON.stringify(this.list())); } catch {}
    this.onChange();
  }
}

export function taskRoute(row, routes) {
  // An invitation is a session capability, not a reconnectable storage path.
  if (row.path.startsWith('/__opal_offer__/')) return null;
  return routes.find(route => route.fingerprint?.toLowerCase() === row.fingerprint && route.isOnline()) || null;
}
