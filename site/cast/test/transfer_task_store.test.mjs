import test from 'node:test';
import assert from 'node:assert/strict';
import { TransferTaskStore, taskRoute } from '../js/transfer_task_store.js';
const meta = { fingerprint: 'a'.repeat(64), device: 'A', direction: 'download',
  path: '/sdcard/Download/report.txt', name: 'report.txt', total: 100, version: 123 };
test('invitation is never restored as an ordinary reconnectable file path', () => {
  const store = new TransferTaskStore({storage:null});
  const offer = store.begin({...meta, path:'/__opal_offer__/one', version:0});
  store.finish(offer,'interrupted');
  assert.equal(taskRoute(offer,[{fingerprint:meta.fingerprint,isOnline:()=>true}]),null);
  assert.ok(taskRoute(meta,[{fingerprint:meta.fingerprint,isOnline:()=>true}]));
});
test('task records survive reload and do not conflate devices or active attempts', () => {
  let raw; let now = 1000;
  const storage = {getItem:()=>raw,setItem:(_,value)=>{raw=value;}};
  const s = new TransferTaskStore({storage,now:()=>now});
  const first = s.begin(meta);
  assert.equal(s.begin(meta),null);
  const other = s.begin({...meta,fingerprint:'b'.repeat(64)});
  assert.notEqual(first.id,other.id);
  now+=600; s.progress(first,42);
  assert.equal(s.forget(first.id),false);
  const restored = new TransferTaskStore({storage,now:()=>now});
  assert.equal(restored.rows.get(first.id).state,'interrupted');
  assert.equal(restored.rows.get(first.id).bytes,42);
  const again = restored.begin(meta);
  restored.finish(again,'completed');
  assert.equal(again.bytes,100);
  assert.equal(taskRoute(first,[{fingerprint:other.fingerprint,isOnline:()=>true}]),null);
});
test('old progress callbacks cannot mutate a replacement attempt', () => {
  const s = new TransferTaskStore({storage:null});
  const a = s.begin(meta); s.finish(a,'failed');
  const b = s.begin(meta); s.progress(a,99); s.finish(a,'completed');
  assert.equal(b.state,'active'); assert.equal(b.bytes,0);
});
