// Text messages: reading them from the phone, copying them (encrypted, only when the person turned that on) to their account, and
// sending from another device through the phone. See docs/SMS-PLAN.md.
//
//   • On the phone (Android app) the texts live in the phone's own message store; `phone` below talks to it.
//   • With sync ON, the phone copies each message into the database, scrambled with a key only the user's devices can open
//     (crypto.js "vault"); the database sees times and sizes, never numbers, names or words.
//   • Another device reads those copies (`cloud`). To send, it writes an encrypted request to an outbox; the phone (the "gateway")
//     picks it up, sends the text, and the new message flows back the same way. If the phone is off, the request waits.
import { auth, db } from "./firebase.js";
import { ref, get, set, update, remove, onValue, onChildAdded, query, orderByChild, limitToLast, endBefore, onDisconnect, onAuthStateChanged } from "./sdk.js";
import * as E2E from "./crypto.js";

export const NAME = "sms";
const TOKEN_KEY = "qm-sms-token", SYNC_KEY = "qm-sms-sync", UID_KEY = "qm-sms-uid";
const lget = k => { try { return localStorage.getItem(k); } catch (_) { return null; } };
const lset = (k, v) => { try { v == null ? localStorage.removeItem(k) : localStorage.setItem(k, v); } catch (_) { /* ignore */ } };
const J = s => { try { return JSON.parse(s); } catch (_) { return null; } };

// ---------------------------------------------------------------- the phone (Android app only)
const B = () => window.QMSms;
export const hasPhone = () => !!B();
export function phoneToken() {
  try { const t = B() && B().token(); if (t) lset(TOKEN_KEY, t); } catch (_) { /* ignore */ }
  return lget(TOKEN_KEY) || "";
}
const T = () => phoneToken();
export const phone = {
  status: () => J(B().status(T())) || { ok: false },
  askPerms: () => B().askPerms(T()), askContacts: () => B().askContacts(T()), askDefault: () => B().askDefault(T()),
  threads: (n = 300) => J(B().threads(T(), n)) || [],
  messages: (th, before = 0, n = 60) => J(B().messages(T(), String(th), String(before || 0), n)) || [],
  since: (ts, n = 300) => J(B().since(T(), String(ts), n)) || [],
  part: (pid, max = 8e6) => B().part(T(), String(pid), max) || "",
  markRead: th => B().markRead(T(), String(th)),
  del: th => B().deleteThread(T(), String(th)),
  send: (sub, to, text) => J(B().send(T(), sub, to, text)) || { ok: false, err: "No answer from the phone." },
  sendMms: (sub, to, text, parts) => J(B().sendMms(T(), sub, JSON.stringify(to), text || "", JSON.stringify(parts || []))) || { ok: false, err: "No answer from the phone." },
  setOpen: on => { try { B().setOpen(T(), !!on); } catch (_) { /* ignore */ } }
};

// The phone tells the page when a text arrived or a send finished.
const changeListeners = new Set();
export const onPhoneChange = fn => { changeListeners.add(fn); return () => changeListeners.delete(fn); };
window.__qmSmsChanged = () => { for (const f of [...changeListeners]) { try { f(); } catch (_) { /* ignore */ } } };

// ---------------------------------------------------------------- small helpers
export const b64 = u8 => { let s = ""; for (let i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000)); return btoa(s); };
export const unb64 = s => Uint8Array.from(atob(s), c => c.charCodeAt(0));
/** One key per phone number, ignoring spaces, dashes and the country code ("+1 555-0100" and "5550100" are the same person). */
export function numKey(a) { const d = String(a || "").replace(/\D/g, ""); return d.length >= 10 ? d.slice(-10) : (d || String(a || "").toLowerCase()); }
export const threadKey = addrs => [...new Set((addrs || []).map(numKey))].sort().join(",");

let U = null;      // signed-in uid
export const uid = () => U;
const base = (nid) => `sms/${U}/${nid}`;
const E = (o) => E2E.vaultEnc(NAME, JSON.stringify(o));
const D = async s => JSON.parse(await E2E.vaultDec(NAME, s));
export const tidOf = addrs => E2E.vaultMac(NAME, "thread:" + threadKey(addrs));
export const lineId = (label, slot) => E2E.vaultMac(NAME, "line:" + slot + ":" + label);

/** Waits for the sign-in and the encryption keys. Resolves to "ready" or why not ("signed-out", "needs-restore", "replaced"). */
export async function ready() {
  const user = auth.currentUser || await new Promise(r => { const off = onAuthStateChanged(auth, u => { off && off(); r(u); }); setTimeout(() => r(auth.currentUser), 6000); });
  if (!user) return "signed-out";
  U = user.uid;
  if (lget(UID_KEY) && lget(UID_KEY) !== U) { lset(SYNC_KEY, null); }      // another account on this device: never carry sync over
  lset(UID_KEY, U);
  return E2E.init(U);
}

// ---------------------------------------------------------------- sync switch (explicit consent lives in the UI; this stores the result)
export const syncOn = () => lget(SYNC_KEY) === "1";
export const optIn = async () => (await get(ref(db, `sms/${U}/optIn`))).val();
export async function enableSync(days) {
  await E2E.vaultKey(NAME, true);                                       // creates the key if this is the first time
  await set(ref(db, `sms/${U}/optIn/ts`), Date.now());
  await set(ref(db, `sms/${U}/optIn/days`), days);
  lset(SYNC_KEY, "1");
}
export async function disableSync(deleteCopies) {
  lset(SYNC_KEY, null); lset("qm-sms-last", null);
  stopGateway();
  if (deleteCopies) await remove(ref(db, `sms/${U}`));
  else await update(ref(db, `sms/${U}`), { "optIn/off": Date.now() });
}
export async function primary() { return (await get(ref(db, `sms/${U}/optIn/primary`))).val(); }
export async function lines() {
  const o = (await get(ref(db, `sms/${U}/optIn/lines`))).val() || {};
  const out = [];
  for (const [nid, d] of Object.entries(o)) { try { out.push({ nid, ...(await D(d)) }); } catch (_) { /* a line this device cannot open */ } }
  return out;
}
export async function lineState(nid) {
  const o = (await get(ref(db, base(nid)))).val() || {};          // small: only flags, the heavy nodes are read separately below
  return { allowSend: !!o.allowSend, gw: o.gw || null };
}
export const setAllowSend = (nid, on) => set(ref(db, `${base(nid)}/allowSend`), !!on);
export const watchGateway = (nid, cb) => onValue(ref(db, `${base(nid)}/gw`), s => cb(s.val()));
export const gatewayOnline = g => !!g && g.online !== false && Date.now() - (g.seen || 0) < 150000;

// ---------------------------------------------------------------- phone → account
let mirroring = false;
const MAX_MEDIA = 4_000_000;
export async function mirrorOnce(days = 90) {
  if (mirroring || !U || !syncOn() || !hasPhone()) return;
  const st = phone.status();
  if (!st.ok || !st.default) return;
  mirroring = true;
  try {
    const sims = st.sims && st.sims.length ? st.sims : [{ sub: -1, slot: 0, label: "Phone", number: "" }];
    const lineInfo = {};
    for (const s of sims) { const nid = await lineId(s.label, s.slot); lineInfo[s.sub] = nid; await set(ref(db, `sms/${U}/optIn/lines/${nid}`), await E({ label: s.label, number: s.number, slot: s.slot, sub: s.sub })); }
    const nid = lineInfo[sims[0].sub];            // messages are not tagged with a SIM here: they go under the first line
    await set(ref(db, `sms/${U}/optIn/primary`), nid);
    let last = +lget("qm-sms-last") || 0;
    const floor = Date.now() - days * 86400000;
    if (last < floor) last = floor;
    const thr = new Map(phone.threads(500).map(t => [t.th, t]));
    for (let round = 0; round < 40; round++) {
      const batch = phone.since(Math.max(0, last - 600000), 120);     // overlap 10 minutes so a "sending" text that became "sent" is updated
      if (!batch.length) break;
      const up = {}, tids = new Map();
      for (const m of batch) {
        const t = thr.get(m.th); const addrs = t ? t.addrs : [m.addr].filter(Boolean);
        const tid = await tidOf(addrs); tids.set(tid, { t, addrs, ts: Math.max(tids.get(tid)?.ts || 0, m.ts), last: m });
        const copy = { ...m }; delete copy.read;
        if (m.parts && m.parts.length) {
          copy.parts = [];
          for (const p of m.parts) {
            const q = { mime: p.mime, name: p.name, size: p.size };
            if (p.size <= MAX_MEDIA) {
              const raw = phone.part(p.pid, MAX_MEDIA);
              if (raw) { const key = `${m.k}_${p.pid}`; up[`media/${key}`] = b64(await E2E.vaultEncBytes(NAME, unb64(raw))); q.mk = key; }
            }
            copy.parts.push(q);
          }
        }
        up[`msgs/${tid}/${m.k}`] = { t: m.ts, d: await E(copy) };
      }
      for (const [tid, x] of tids) {
        const names = x.t ? x.t.names : [];
        up[`threads/${tid}`] = { t: x.ts, d: await E({ addrs: x.addrs, names, snippet: (x.last.text || (x.last.parts && x.last.parts.length ? "Attachment" : "")).slice(0, 140), out: !!x.last.out }) };
      }
      await update(ref(db, base(nid)), up);
      const newest = Math.max(...batch.map(m => m.ts));
      lset("qm-sms-last", String(newest));
      if (batch.length < 120 || newest <= last) break;
      last = newest;
    }
  } finally { mirroring = false; }
}

// ---------------------------------------------------------------- the phone as a gateway for other devices
let gwStop = null;
export async function startGateway() {
  if (gwStop || !hasPhone()) return;
  const r = await ready(); if (r !== "ready" || !syncOn()) return;
  const stopFns = [];
  const stop = () => { for (const f of stopFns.splice(0)) { try { f(); } catch (_) { /* ignore */ } } gwStop = null; };
  gwStop = stop;
  const st = () => phone.status();
  const run = async () => {
    const s = st(); if (!s.ok) return;
    const sims = s.sims && s.sims.length ? s.sims : [{ sub: -1, slot: 0, label: "Phone", number: "" }];
    const nid = await lineId(sims[0].label, sims[0].slot);
    const gw = ref(db, `${base(nid)}/gw`);
    const beat = () => update(gw, { seen: Date.now(), online: true, perms: !!(st().perms && st().default) }).catch(() => {});
    onDisconnect(gw).update({ online: false }).catch(() => {});
    beat(); const iv = setInterval(beat, 60000); stopFns.push(() => clearInterval(iv));
    const flag = ref(db, `${base(nid)}/allowSend`);
    let allow = false; stopFns.push(onValue(flag, v => { allow = v.val() === true; }));
    const seen = new Set();
    stopFns.push(onChildAdded(ref(db, `${base(nid)}/outbox`), async snap => {
      const key = snap.key; if (seen.has(key)) return; seen.add(key);
      await new Promise(r => setTimeout(r, 400));                      // let the "allow" flag arrive first
      const fin = ok => Promise.all([remove(ref(db, `${base(nid)}/outbox/${key}`)), set(ref(db, `${base(nid)}/acks/${key}`), { t: Date.now(), ok })]).catch(() => {});
      if (!allow || !syncOn()) return fin(false);
      let q; try { q = await D(snap.val().d); } catch (_) { return fin(false); }
      let res;
      try {
        const to = (q.to || []).filter(Boolean);
        if (!to.length) res = { ok: false };
        else if ((q.parts && q.parts.length) || to.length > 1) {
          const parts = [];
          for (const p of q.parts || []) parts.push({ mime: p.mime, name: p.name, b64: b64(new Uint8Array(await E2E.vaultDecBytes(NAME, unb64(p.b64e)))) });
          res = phone.sendMms(+q.sub >= 0 ? +q.sub : sims[0].sub, to, q.text || "", parts);
        } else res = phone.send(+q.sub >= 0 ? +q.sub : sims[0].sub, to[0], q.text || "");
      } catch (e) { res = { ok: false }; }
      await fin(!!(res && res.ok));
      setTimeout(() => optIn().then(o => mirrorOnce((o && o.days) || 90)).catch(() => {}), 1500);
    }));
    // keep the account copy current: on every change the phone reports, and every few minutes
    const go = () => optIn().then(o => mirrorOnce((o && o.days) || 90)).catch(() => {});
    stopFns.push(onPhoneChange(go)); const iv2 = setInterval(go, 180000); stopFns.push(() => clearInterval(iv2)); go();
  };
  const exec = () => run().catch(() => stop());
  if (navigator.locks) navigator.locks.request("qm-sms-gateway", { ifAvailable: true }, async lock => { if (!lock) { gwStop = null; return; } await exec(); await new Promise(() => {}); });
  else exec();
}
export function stopGateway() { if (gwStop) gwStop(); }

// ---------------------------------------------------------------- account copy → any device
export async function cloudThreads(nid, n = 300) {
  const snap = await get(query(ref(db, `${base(nid)}/threads`), orderByChild("t"), limitToLast(n)));
  const out = [];
  snap.forEach(c => { out.push({ id: c.key, t: c.val().t, d: c.val().d }); });
  const res = [];
  for (const x of out) { try { const o = await D(x.d); res.push({ id: x.id, addrs: o.addrs || [], names: o.names || [], snippet: o.snippet || "", ts: x.t, out: !!o.out, unread: false }); } catch (_) { /* skip */ } }
  return res.sort((a, b) => b.ts - a.ts);
}
export function watchThreads(nid, cb) { return onValue(query(ref(db, `${base(nid)}/threads`), orderByChild("t"), limitToLast(1)), () => cb()); }
export async function cloudMessages(nid, tid, before = 0, n = 60) {
  let q = query(ref(db, `${base(nid)}/msgs/${tid}`), orderByChild("t"), ...(before ? [endBefore(before)] : []), limitToLast(n));
  const snap = await get(q), arr = [];
  snap.forEach(c => { arr.push(c.val().d); });
  const out = []; for (const d of arr) { try { out.push(await D(d)); } catch (_) { /* skip */ } }
  return out.sort((a, b) => a.ts - b.ts);
}
export function watchMessages(nid, tid, cb) { return onValue(query(ref(db, `${base(nid)}/msgs/${tid}`), orderByChild("t"), limitToLast(1)), () => cb()); }
export async function cloudPart(nid, mk) {
  const s = (await get(ref(db, `${base(nid)}/media/${mk}`))).val(); if (!s) return null;
  return new Uint8Array(await E2E.vaultDecBytes(NAME, unb64(s)));
}
/** Asks the phone to send (from another device). Parts: [{mime, name, bytes:Uint8Array}]. Resolves when queued. */
export async function queueSend(nid, line, to, text, parts = []) {
  const key = Math.random().toString(36).slice(2, 12) + Date.now().toString(36);
  const ps = [];
  for (const p of parts) ps.push({ mime: p.mime, name: p.name, b64e: b64(await E2E.vaultEncBytes(NAME, p.bytes)) });
  await set(ref(db, `${base(nid)}/outbox/${key}`), { t: Date.now(), d: await E({ to, text, sub: line && line.sub != null ? line.sub : -1, parts: ps }) });
  return key;
}
export const watchAck = (nid, key, cb) => onValue(ref(db, `${base(nid)}/acks/${key}`), s => { if (s.val()) cb(s.val()); });
export const clearAck = (nid, key) => remove(ref(db, `${base(nid)}/acks/${key}`)).catch(() => {});

// A phone with sync turned on keeps its copy current from any page, not just the texts page.
export function autoStart() {
  if (!hasPhone() || !lget(TOKEN_KEY) || !syncOn()) return;
  startGateway().catch(() => {});
}
