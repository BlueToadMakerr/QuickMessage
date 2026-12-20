// Emoji reactions in text messages, the way iPhones and Google Messages send them over SMS / MMS.
//
// A reaction is not a special kind of message in SMS: the phone sends an ordinary text that quotes the message you reacted to.
//   iPhone "tapbacks":  Loved “text”   Liked “text”   Disliked “text”   Laughed at “text”   Emphasized “text”   Questioned “text”
//   taking one back:    Removed a heart from “text”   (… a like / a dislike / a laugh / an exclamation / a question mark …)
//   any emoji (iOS 18, Google Messages):  Reacted 😀 to “text”      and      Removed a 😀 from “text”
//   a picture or video: Loved an image   Liked a movie   (no quote)
// This file turns those texts into reactions on the message they point at (so they do not show up as stray messages), and turns a
// reaction you choose into the same text, so the person on an iPhone sees a real tapback.

export const TAPBACKS = [
  { emoji: "❤️", add: "Loved", rem: "a heart" },
  { emoji: "👍", add: "Liked", rem: "a like" },
  { emoji: "👎", add: "Disliked", rem: "a dislike" },
  { emoji: "😂", add: "Laughed at", rem: "a laugh" },
  { emoji: "‼️", add: "Emphasized", rem: "an exclamation" },
  { emoji: "❓", add: "Questioned", rem: "a question mark" }
];
const byAdd = new Map(TAPBACKS.map(t => [t.add.toLowerCase(), t.emoji]));
const byRem = new Map(TAPBACKS.map(t => [t.rem.toLowerCase(), t.emoji]));
const Q = "[“\"‘'«]", QE = "[”\"’'»]";
const RE_ADD = new RegExp(`^(Loved|Liked|Disliked|Laughed at|Emphasized|Questioned)\\s+(?:${Q}([\\s\\S]*)${QE}|(an? [\\w ]{2,30}))\\s*$`, "i");
const RE_REM = new RegExp(`^Removed\\s+(.{1,40}?)\\s+from\\s+(?:${Q}([\\s\\S]*)${QE}|(an? [\\w ]{2,30}))\\s*$`, "i");
const RE_EMO = new RegExp(`^Reacted\\s+(\\S{1,16})\\s+to\\s+(?:${Q}([\\s\\S]*)${QE}|(an? [\\w ]{2,30}))\\s*$`, "i");
const RE_EMO2 = new RegExp(`^(\\S{1,16})\\s+to\\s+${Q}([\\s\\S]*)${QE}\\s*$`);
const isEmoji = s => /\p{Extended_Pictographic}|[\u203C\u2049\u2764]/u.test(s) && s.length <= 16;

/** Reads a text as a reaction. Returns {emoji, remove, quote, attach} or null when it is an ordinary message. */
export function parseReaction(text) {
  const t = String(text || "").trim();
  if (!t || t.length > 1200) return null;
  let m = RE_ADD.exec(t);
  if (m) return { emoji: byAdd.get(m[1].toLowerCase()), remove: false, quote: m[2] ?? null, attach: m[3] ?? null };
  m = RE_EMO.exec(t);
  if (m && isEmoji(m[1])) return { emoji: m[1], remove: false, quote: m[2] ?? null, attach: m[3] ?? null };
  m = RE_REM.exec(t);
  if (m) {
    const what = m[1].toLowerCase(), bare = m[1].replace(/^an?\s+/i, "").trim();
    const emoji = byRem.get(what) || (isEmoji(bare) ? bare : null);
    if (emoji) return { emoji, remove: true, quote: m[2] ?? null, attach: m[3] ?? null };
  }
  m = RE_EMO2.exec(t);
  if (m && isEmoji(m[1])) return { emoji: m[1], remove: false, quote: m[2], attach: null };
  return null;
}

/** The text to send for a reaction (what an iPhone understands as a tapback). `target` is the message reacted to. */
export function formatReaction(emoji, remove, target) {
  const q = target && target.text ? "“" + String(target.text).replace(/\s+/g, " ").trim().slice(0, 140) + (String(target.text).length > 140 ? "…" : "") + "”" : null;
  const what = q || (target && target.mime ? ({ image: "an image", video: "a movie", audio: "an audio message" }[String(target.mime).split("/")[0]] || "an attachment") : "a message");
  const tb = TAPBACKS.find(t => t.emoji === emoji);
  if (remove) return `Removed ${tb ? tb.rem : emoji} from ${what}`;
  return tb ? `${tb.add} ${what}` : `Reacted ${emoji} to ${what}`;
}

const norm = s => String(s || "").replace(/\s+/g, " ").trim().toLowerCase();
function targetIndex(msgs, upTo, rx) {
  if (rx.quote != null) {
    let q = norm(rx.quote), cut = /[…]$|\.\.\.$/.test(q); q = q.replace(/(…|\.\.\.)$/, "");
    for (let i = upTo - 1; i >= 0; i--) { const t = norm(msgs[i].text); if (t && (cut ? t.startsWith(q) : (t === q || t.startsWith(q)))) return i; }
  } else if (rx.attach) {
    const kind = /image|photo|picture/i.test(rx.attach) ? "image" : /movie|video/i.test(rx.attach) ? "video" : /audio|voice/i.test(rx.attach) ? "audio" : "";
    for (let i = upTo - 1; i >= 0; i--) { const p = msgs[i].parts || []; if (p.some(x => x.mime && (!kind || x.mime.startsWith(kind + "/")))) return i; }
  }
  return -1;
}

/**
 * Takes the messages of one thread in time order and returns them without the reaction texts; each message that was reacted to gets
 * `reacts: { [sender]: emoji }` (one reaction per person, the last one wins, removing takes it away). A reaction whose message is not
 * found stays visible as a normal text (nothing is hidden that could not be matched).
 */
export function applyReactions(list, me = "me") {
  const out = [];
  for (const m of list) {
    const rx = m.text && !(m.parts && m.parts.length) ? parseReaction(m.text) : null;
    const i = rx ? targetIndex(out, out.length, rx) : -1;
    if (!rx || i < 0) { out.push({ ...m }); continue; }
    const who = m.out ? me : (m.addr || "?");
    const t = out[i]; t.reacts = { ...(t.reacts || {}) };
    if (rx.remove) { if (t.reacts[who] === rx.emoji) delete t.reacts[who]; } else t.reacts[who] = rx.emoji;
    t.reactKeys = [...(t.reactKeys || []), m.k];
    if (!Object.keys(t.reacts).length) delete t.reacts;
  }
  return out;
}
