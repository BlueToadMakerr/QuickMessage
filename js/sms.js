// The texts page: SMS / MMS on the phone itself, and (after the person turned syncing on) the same texts on any device.
import { hydrateIcons, toast, confirmDialog, promptDialog } from "./ui.js";
import * as S from "./sms-sync.js";
import { applyReactions, formatReaction, TAPBACKS } from "./sms-react.js";

hydrateIcons();
const $ = id => document.getElementById(id);
const el = (tag, props = {}, ...kids) => { const e = Object.assign(document.createElement(tag), props); e.append(...kids); return e; };

let phoneMode = false, cloudNid = null, ready = "init", status = null, sim = -1;
let threads = [], cur = null, msgs = [], loadingMore = false, lineInfo = null;
const blobs = new Map();

const title = t => (t.names || []).map((n, i) => n || t.addrs[i]).filter(Boolean).join(", ") || (t.addrs || []).join(", ") || "New message";
const when = ts => { const d = new Date(ts), n = new Date(); return d.toDateString() === n.toDateString() ? d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" }) : d.toLocaleDateString([], { month: "short", day: "numeric" }); };

// ---------------------------------------------------------------- boot
async function boot() {
  $("convBack").onclick = () => { cur = null; show(); };
  $("setBtn").onclick = settings; $("newBtn").onclick = newThread;
  $("attachBtn").onclick = () => $("fileIn").click();
  $("fileIn").onchange = async () => { for (const f of $("fileIn").files) await addAttachment(f); $("fileIn").value = ""; };
  $("composer").onsubmit = e => { e.preventDefault(); sendNow(); };
  $("txt").addEventListener("keydown", e => { if (e.key === "Enter" && !e.shiftKey && !e.isComposing && matchMedia("(hover: hover)").matches) { e.preventDefault(); sendNow(); } });
  S.hasPhone() && S.phoneToken();
  ready = await S.ready();
  if (ready === "signed-out") { location.replace("index.html"); return; }
  phoneMode = S.hasPhone();
  if (phoneMode) { status = S.phone.status(); S.phone.setOpen(true); window.addEventListener("pagehide", () => S.phone.setOpen(false)); }
  S.onPhoneChange(() => refresh());
  setInterval(() => { if (!document.hidden) refresh(); }, 20000);
  if (phoneMode) S.autoStart();
  await refresh(true);
  const q = new URLSearchParams(location.search);
  if (q.get("th") && phoneMode) { const t = threads.find(x => String(x.th) === q.get("th")); if (t) open(t); }
  if (q.get("to")) { const to = q.get("to"); const t = threads.find(x => S.threadKey(x.addrs) === S.threadKey([to])); open(t || { id: null, addrs: [to], names: [""], draft: true }); if (q.get("body")) $("txt").value = q.get("body"); }
}

async function refresh(first) {
  try {
    if (phoneMode) {
      status = S.phone.status();
      if (!status.tel) return setup("This device can't send texts", "It has no phone (SIM) service. Use the QuickMessage app on your phone.");
      if (!status.perms || !status.default) return setupPhone();
      $("setup").hidden = true; $("cols").hidden = false; $("newBtn").hidden = false;
      sim = sim === -1 && status.sims && status.sims[0] ? status.sims[0].sub : sim;
      threads = S.phone.threads(300).map(t => ({ ...t, id: t.th }));
    } else {
      if (ready !== "ready") return setup("Your texts need your encryption key", ready === "needs-restore" || ready === "replaced"
        ? "Synced texts are scrambled with your account's encryption key. Open QuickMessage's chat list to enter your recovery code on this device, then come back." : "Sign in to see your texts.");
      cloudNid = await S.primary();
      const ln = await S.lines();
      if (!cloudNid || !ln.length) return setup("No texts here yet", "Texts show up on this device only after you turn on syncing in the QuickMessage app on your Android phone (Texts → Settings). Nothing is copied before you say so.");
      lineInfo = ln.find(l => l.nid === cloudNid) || ln[0];
      $("setup").hidden = true; $("cols").hidden = false; $("newBtn").hidden = false;
      threads = await S.cloudThreads(cloudNid, 300);
      if (first) { S.watchThreads(cloudNid, () => refresh()); S.watchGateway(cloudNid, g => { gw = g; badge(); }); S.lineState(cloudNid).then(s => { allowSend = s.allowSend; badge(); }); }
    }
  } catch (e) { console.warn("texts refresh", e); }
  show(); if (cur) loadMsgs(true);
}
let gw = null, allowSend = false;
function badge() {
  const b = $("convSub"); if (!cur || phoneMode) { b.textContent = ""; return; }
  b.textContent = !allowSend ? "Sending from this device is off (turn it on in the phone's Texts settings)" : S.gatewayOnline(gw) ? "Sends through your phone" : "Your phone is offline: texts will send when it is back";
  b.classList.toggle("warn", !allowSend || !S.gatewayOnline(gw));
}

function setup(head, body, btns = []) {
  const c = $("setup"); c.hidden = false; $("cols").hidden = true; $("newBtn").hidden = true;
  c.replaceChildren(el("h2", { textContent: head }), el("p", { className: "muted", textContent: body }), el("div", { className: "row wrap" }, ...btns));
}
function setupPhone() {
  if (!status.perms) return setup("Allow texting", "To send and receive text messages, QuickMessage needs permission for SMS, MMS and your phone's SIM info. Texts stay on this phone unless you turn on syncing later.",
    [el("button", { className: "btn primary", textContent: "Allow", onclick: () => S.phone.askPerms() })]);
  setup("Make QuickMessage your messaging app", "Android lets only one app handle text messages. Choosing QuickMessage means incoming texts and pictures arrive here and you can reply from any device you allow. Your existing texts stay on the phone. You can switch back to another messaging app any time in Android's settings (Apps → Default apps → SMS app).",
    [el("button", { className: "btn primary", textContent: "Choose QuickMessage", onclick: () => S.phone.askDefault() })]);
}

// ---------------------------------------------------------------- conversation list
function show() {
  const list = $("tlist"); list.replaceChildren();
  $("cols").classList.toggle("in-conv", !!cur);
  $("conv").hidden = !cur; $("pick").hidden = !!cur;
  if (!threads.length) list.append(el("p", { className: "muted", style: "padding:1rem", textContent: "No conversations yet." }));
  for (const t of threads) {
    const b = el("button", { type: "button", className: "sms-row" + (cur && String(cur.id) === String(t.id) ? " on" : "") + (t.unread ? " unread" : "") },
      el("span", { className: "sms-av", textContent: (title(t)[0] || "#").toUpperCase() }),
      el("span", { className: "sms-meta" }, el("b", { textContent: title(t) }), el("small", { textContent: t.snippet || "" })),
      el("time", { textContent: when(t.ts) }));
    b.onclick = () => open(t); list.append(b);
  }
  badge();
}
async function newThread() {
  const v = await promptDialog({ title: "New message", message: "Phone number (or several, separated by commas for a group):", input: { placeholder: "+1 555 0100" }, okText: "Start" });
  if (!v) return;
  const addrs = v.split(/[,;]+/).map(x => x.trim()).filter(Boolean);
  if (!addrs.length) return;
  open(threads.find(t => S.threadKey(t.addrs) === S.threadKey(addrs)) || { id: null, addrs, names: addrs.map(() => ""), draft: true });
}
async function open(t) {
  cur = t; msgs = []; $("convTitle").textContent = title(t); $("tray").hidden = true; pending.length = 0; $("tray").replaceChildren();
  show(); await loadMsgs(true);
  if (phoneMode && t.id != null) S.phone.markRead(t.id);
  if (!phoneMode && t.id) { cloudWatch && cloudWatch(); cloudWatch = S.watchMessages(cloudNid, t.id, () => loadMsgs(true)); }
}
let cloudWatch = null;

// ---------------------------------------------------------------- messages
async function loadMsgs(reset) {
  if (!cur || cur.id == null) { msgs = []; return render(); }
  let got;
  if (phoneMode) got = S.phone.messages(cur.id, 0, 80);
  else got = await S.cloudMessages(cloudNid, cur.id, 0, 80);
  msgs = got; render(reset);
}
async function more() {
  if (loadingMore || !msgs.length) return; loadingMore = true;
  const oldest = msgs[0].ts;
  const got = phoneMode ? S.phone.messages(cur.id, oldest, 80) : await S.cloudMessages(cloudNid, cur.id, oldest, 80);
  if (got.length) { msgs = [...got, ...msgs]; render(false, true); } else toast("That's the start of this conversation.");
  loadingMore = false;
}
function render(stickBottom = true, keepTop = false) {
  const box = $("msgs"), nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 120, prevH = box.scrollHeight;
  box.replaceChildren();
  box.append(el("button", { type: "button", className: "btn small sms-more", textContent: "Load earlier messages", onclick: more }));
  const shown = applyReactions(msgs, "me");
  let day = "";
  for (const m of shown) {
    const d = new Date(m.ts).toDateString();
    if (d !== day) { day = d; box.append(el("div", { className: "sms-day", textContent: new Date(m.ts).toLocaleDateString([], { weekday: "long", month: "long", day: "numeric" }) })); }
    box.append(bubble(m));
  }
  if (keepTop) box.scrollTop = box.scrollHeight - prevH; else if (stickBottom || nearBottom) box.scrollTop = box.scrollHeight;
}
function bubble(m) {
  const b = el("div", { className: "sms-msg" + (m.out ? " out" : "") + (m.st === "failed" ? " failed" : "") });
  if (!m.out && cur && cur.addrs.length > 1) b.append(el("small", { className: "sms-from", textContent: m.addr }));
  for (const p of m.parts || []) b.append(mediaEl(m, p));
  if (m.text) b.append(el("span", { className: "sms-text", textContent: m.text }));
  const foot = el("small", { className: "sms-foot", textContent: when(m.ts) + (m.st === "sending" ? " · Sending…" : m.st === "failed" ? " · Not sent" : "") });
  b.append(foot);
  const rb = el("button", { type: "button", className: "sms-react-btn", textContent: "☺", title: "React" });
  rb.onclick = e => { e.stopPropagation(); picker(m, rb); };
  b.append(rb);
  if (m.reacts) {
    const box = el("div", { className: "reacts" });
    const by = new Map();
    for (const [who, e] of Object.entries(m.reacts)) (by.get(e) || by.set(e, []).get(e)).push(who);
    for (const [e, who] of by) {
      const mine = who.includes("me");
      box.append(el("button", { type: "button", className: "react" + (mine ? " mine" : ""), textContent: who.length > 1 ? `${e} ${who.length}` : e, title: who.map(w => w === "me" ? "You" : w).join(", "), onclick: () => react(m, e, mine) }));
    }
    b.append(box);
  }
  return b;
}
function mediaEl(m, p) {
  const holder = el("div", { className: "sms-media" });
  const kind = (p.mime || "").split("/")[0];
  const load = async () => {
    const key = m.k + ":" + (p.pid || p.mk);
    let url = blobs.get(key);
    if (!url) {
      let bytes;
      if (phoneMode) { const raw = S.phone.part(p.pid, 12e6); if (!raw) throw new Error("big"); bytes = S.unb64(raw); }
      else { if (!p.mk) throw new Error("big"); bytes = await S.cloudPart(cloudNid, p.mk); if (!bytes) throw new Error("gone"); }
      url = URL.createObjectURL(new Blob([bytes], { type: p.mime })); blobs.set(key, url);
    }
    return url;
  };
  const place = async () => {
    try {
      const url = await load();
      holder.replaceChildren(kind === "image" ? el("img", { src: url, alt: p.name || "Picture", loading: "lazy" }) : kind === "video" ? el("video", { src: url, controls: true, preload: "metadata" }) : kind === "audio" ? el("audio", { src: url, controls: true }) : el("a", { href: url, download: p.name || "file", textContent: "Download " + (p.name || "file") }));
    } catch (_) { holder.replaceChildren(el("small", { className: "muted", textContent: (p.name || "Attachment") + (p.size ? ` (${Math.round(p.size / 1024)} KB)` : "") + " is not available on this device." })); }
  };
  holder.append(el("button", { type: "button", className: "btn small", textContent: `Show ${kind || "file"}${p.size ? " (" + Math.max(1, Math.round(p.size / 1024)) + " KB)" : ""}`, onclick: place }));
  if (kind === "image" && (p.size || 0) < 600000) place();
  return holder;
}

// ---------------------------------------------------------------- reactions
function picker(m, anchor) {
  document.querySelectorAll(".sms-picker").forEach(x => x.remove());
  const row = el("div", { className: "sms-picker react-pick" });
  const mineNow = m.reacts && m.reacts.me;
  for (const t of TAPBACKS) row.append(el("button", { type: "button", textContent: t.emoji, className: mineNow === t.emoji ? "on" : "", onclick: () => { row.remove(); react(m, t.emoji, mineNow === t.emoji); } }));
  row.append(el("button", { type: "button", textContent: "＋", title: "Any emoji", onclick: async () => { row.remove(); const e = await promptDialog({ title: "React with an emoji", input: { placeholder: "😀", maxLength: 8 }, okText: "React" }); if (e && e.trim()) react(m, e.trim(), false); } }));
  anchor.parentElement.append(row);
  setTimeout(() => document.addEventListener("click", () => row.remove(), { once: true }), 0);
}
/** A reaction goes out as the text an iPhone shows as a tapback (docs/SMS-PLAN.md): "Loved “…”", or "Reacted 😀 to “…”". */
async function react(m, emoji, remove) {
  const target = { text: m.text, mime: (m.parts && m.parts[0] && m.parts[0].mime) || "" };
  await sendRaw(formatReaction(emoji, remove, target), []);
}

// ---------------------------------------------------------------- sending
const pending = [];
async function addAttachment(f) {
  try {
    let blob = f, mime = f.type || "application/octet-stream";
    if (mime.startsWith("image/") && mime !== "image/gif") { blob = await shrinkImage(f); mime = "image/jpeg"; }
    else if (f.size > 1_000_000) return toast("Videos and files over 1 MB are usually refused by carriers.", "error");
    pending.push({ mime, name: f.name.replace(/\.[^.]+$/, "") + (mime === "image/jpeg" ? ".jpg" : f.name.slice(f.name.lastIndexOf("."))), bytes: new Uint8Array(await blob.arrayBuffer()) });
    drawTray();
  } catch (_) { toast("Couldn't add that file.", "error"); }
}
async function shrinkImage(f) {
  const bmp = await createImageBitmap(f);
  let scale = Math.min(1, 1600 / Math.max(bmp.width, bmp.height)), q = 0.85, out;
  for (let i = 0; i < 6; i++) {
    const c = document.createElement("canvas"); c.width = Math.round(bmp.width * scale); c.height = Math.round(bmp.height * scale);
    c.getContext("2d").drawImage(bmp, 0, 0, c.width, c.height);
    out = await new Promise(r => c.toBlob(r, "image/jpeg", q));
    if (out.size < 900_000) break; scale *= 0.8; q = Math.max(0.5, q - 0.08);
  }
  return out;
}
function drawTray() {
  const t = $("tray"); t.hidden = !pending.length; t.replaceChildren();
  pending.forEach((p, i) => t.append(el("span", { className: "sms-chip" }, p.name, el("button", { type: "button", textContent: "×", "aria-label": "Remove", onclick: () => { pending.splice(i, 1); drawTray(); } }))));
}
async function sendNow() {
  const text = $("txt").value.trim();
  if (!text && !pending.length) return;
  $("txt").value = "";
  const parts = pending.splice(0); drawTray();
  await sendRaw(text, parts);
}
async function sendRaw(text, parts) {
  if (!cur) return;
  const to = cur.addrs;
  try {
    if (phoneMode) {
      const r = (parts.length || to.length > 1)
        ? S.phone.sendMms(sim, to, text, parts.map(p => ({ mime: p.mime, name: p.name, b64: S.b64(p.bytes) })))
        : S.phone.send(sim, to[0], text);
      if (!r.ok) toast("Couldn't send: " + (r.err || "unknown error"), "error");
    } else {
      if (!allowSend) return toast("Sending from this device is off. Turn it on in the phone's Texts settings.", "error");
      const key = await S.queueSend(cloudNid, lineInfo, to, text, parts);
      toast(S.gatewayOnline(gw) ? "Sending through your phone…" : "Your phone is offline. It will send when it is back.");
      S.watchAck(cloudNid, key, a => { if (!a.ok) toast("The phone could not send that text.", "error"); S.clearAck(cloudNid, key); });
    }
  } catch (e) { toast("Couldn't send: " + (e.message || e), "error"); }
  setTimeout(() => refresh(), 600);
}

// ---------------------------------------------------------------- settings and consent
async function settings() {
  const dlg = el("dialog", { className: "modal" }), form = el("form", { method: "dialog" });
  const sec = (h, ...k) => el("div", { className: "stack", style: "margin:.8rem 0" }, el("b", { textContent: h }), ...k);
  const p = txt => el("p", { className: "muted", style: "margin:0;font-size:.85rem", textContent: txt });
  form.append(el("h2", { textContent: "Texts settings" }));
  if (phoneMode) {
    const syncing = S.syncOn(), o = S.syncOn() && ready === "ready" ? await S.optIn().catch(() => null) : null;
    const nid0 = o && o.primary;
    form.append(sec("Copy my texts to my account (sync)",
      p(syncing ? "On. Your texts are copied to your account, scrambled with your encryption key, so your other devices can read them." : "Off. Your texts stay only on this phone. Nothing leaves it unless you turn this on."),
      el("button", { type: "button", className: "btn" + (syncing ? "" : " primary"), textContent: syncing ? "Stop syncing…" : "Turn on syncing…", onclick: async () => { dlg.close(); syncing ? await stopSync() : await startSync(); } })));
    if (syncing && nid0) {
      const st = await S.lineState(nid0).catch(() => ({ allowSend: false }));
      form.append(sec("Let my other devices send texts through this phone",
        p(st.allowSend ? "On. Another device signed in to your account can send texts that go out through this phone's number. This phone must be on and online for them to send." : "Off. Other devices can read synced texts but cannot send."),
        el("button", { type: "button", className: "btn", textContent: st.allowSend ? "Turn off sending from other devices" : "Allow sending from other devices…", onclick: async () => { dlg.close(); await toggleSend(nid0, !st.allowSend); } })));
    }
    if (status && !status.contacts) form.append(sec("Contact names", p("Show names from your contacts instead of numbers."), el("button", { type: "button", className: "btn", textContent: "Allow contacts", onclick: () => S.phone.askContacts() })));
    if (status && status.sims && status.sims.length > 1) {
      const sel = el("select", { className: "field" }, ...status.sims.map(s => el("option", { value: s.sub, textContent: s.label + (s.number ? " · " + s.number : ""), selected: s.sub === sim })));
      sel.onchange = () => { sim = +sel.value; };
      form.append(sec("Send with", sel));
    }
  } else form.append(p("This device reads the texts your phone copied to your account and sends through that phone. Change what is copied or allowed in the phone's Texts settings."));
  form.append(el("div", { className: "modal-actions" }, el("button", { type: "submit", className: "btn primary", textContent: "Done" })));
  dlg.append(form); document.body.append(dlg); dlg.addEventListener("close", () => dlg.remove()); dlg.showModal();
}
async function startSync() {
  if (ready !== "ready") return toast("Set up or unlock your encryption key first (open the chat list).", "error");
  const v = await promptDialog({
    title: "Copy your texts to your account?",
    message: "What this does:\n• Your texts and pictures are copied to your QuickMessage account so your other devices can show them.\n• They are scrambled on this phone with your encryption key before they leave it. QuickMessage's servers and the database only see times and sizes, never numbers, names or words.\n• New devices need your recovery code to read them.\n• Texts are still plain SMS on the carrier's network: this protects the copy, not the message on its way to or from the other person.\n• You can stop and delete the copies at any time here.\n\nType “sync” to turn it on.",
    input: { placeholder: "sync" }, okText: "Turn on syncing"
  });
  if (!v || v.trim().toLowerCase() !== "sync") { if (v != null) toast("Not turned on: you need to type “sync”."); return; }
  const days = await promptDialog({ title: "How far back?", message: "Days of existing texts to copy (new texts are always copied). 0 copies only new ones.", input: { value: "90", type: "number" }, okText: "Copy" });
  if (days == null) return;
  try { await S.enableSync(Math.max(0, Math.min(3650, parseInt(days, 10) || 0))); toast("Syncing is on.", "success"); S.startGateway(); setTimeout(() => S.mirrorOnce(parseInt(days, 10) || 0), 500); }
  catch (e) { toast("Couldn't turn on syncing: " + (e.message || e), "error"); }
}
async function stopSync() {
  const del = await confirmDialog({ title: "Stop syncing?", message: "Choose what happens to the copies in your account. Your texts on this phone are not touched.", okText: "Stop and delete the copies", cancelText: "Keep copies for now", danger: true });
  try { await S.disableSync(!!del); toast(del ? "Syncing is off and the copies are deleted." : "Syncing is off. The copies stay until you delete them.", "success"); } catch (e) { toast("Couldn't: " + (e.message || e), "error"); }
}
async function toggleSend(nid, on) {
  if (on) {
    const ok = await confirmDialog({ title: "Let other devices send texts from your number?", message: "Any device signed in to your QuickMessage account (and unlocked with your recovery code) will be able to send texts and picture messages that go out from this phone's number. Texts sent that way may use your plan's texting. Only turn this on for devices you trust.", okText: "Allow sending" });
    if (!ok) return;
  }
  try { await S.setAllowSend(nid, on); toast(on ? "Other devices can send through this phone." : "Sending from other devices is off.", "success"); } catch (e) { toast("Couldn't: " + (e.message || e), "error"); }
}

boot().catch(e => { console.error(e); toast("The texts page couldn't start: " + (e.message || e), "error"); });
