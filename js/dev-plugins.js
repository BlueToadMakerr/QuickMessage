// Developer mode: the plugin inspector. For every running plugin: what it was granted, how it is doing, every API call it made (name, time,
// whether it failed), which events it received, and its log. Meant for people writing plugins (docs: plugin-docs.html, "Developer tools").
import { showDev, devCard, devGrid, devPill, devBar, fmtBytes, devSection } from "./dev.js";
import { riskOf } from "./plugin-store.js";

const host = () => { try { return window.top.QM && window.top.QM.plugins; } catch (_) { return window.QM && window.QM.plugins; } };
export const inspectData = () => { const h = host(); try { return h && h.inspect ? h.inspect() : []; } catch (_) { return []; } };
const ago = t => { if (!t) return "never"; const s = Math.round((Date.now() - t) / 1000); return s < 60 ? s + " s ago" : s < 3600 ? Math.round(s / 60) + " min ago" : Math.round(s / 3600) + " h ago"; };
const tone = st => st === "running" ? "ok" : st === "crashed" ? "bad" : "warn";

export function pluginCards() {
  const list = inspectData();
  if (!list.length) return [devCard("Plugins", [["Running", "None. Turn a plugin on in Account → Plugins."]])];
  return list.map(p => {
    const calls = Object.entries(p.stats).sort((a, b) => b[1].n - a[1].n);
    const total = calls.reduce((n, [, x]) => n + x.n, 0), errs = calls.reduce((n, [, x]) => n + x.errs, 0);
    const rows = [
      ["State", devPill(p.state, tone(p.state))], p.error ? ["Error", p.error, "bad"] : null,
      ["Version", `${p.version} (plugin API ${p.apiVersion})`], ["Sandbox", p.sandboxed ? devPill("sandboxed", "ok") : devPill("UNSANDBOXED: full access to the site", "bad")],
      ["Risk", devPill(riskOf(p.permissions), riskOf(p.permissions) === "high" ? "bad" : riskOf(p.permissions) === "medium" ? "warn" : "ok")],
      ["Code size", fmtBytes(p.codeBytes)], ["Started", ago(p.startedAt)],
      ["API calls", `${total} (${errs} failed)`, errs ? "warn" : ""],
      ["Permissions", p.permissions.join(", ") || "none"],
      ["On screen", Object.entries(p.uiCounts).filter(([, n]) => n).map(([k, n]) => k + " " + n).join(", ") || "nothing"],
      devSection("API calls (most used)"),
      ...calls.slice(0, 12).map(([m, x]) => [m, `${x.n}×  avg ${(x.ms / x.n).toFixed(1)} ms  max ${x.max.toFixed(0)} ms` + (x.errs ? `  ${x.errs} failed` : ""), x.errs ? "warn" : ""]),
      devSection("Events received"),
      ...Object.entries(p.events).sort((a, b) => b[1] - a[1]).map(([e, n]) => [e, n + "×"]),
      devSection("Recent calls (newest last)"),
      ...p.calls.slice(-14).map(c => [new Date(c.t).toLocaleTimeString() + " " + c.m, `${c.ms} ms ${c.ok ? "ok" : "FAILED: " + c.err}  ${c.args}`, c.ok ? "" : "bad"]),
      p.logs.length ? devSection("Log") : null, ...p.logs.slice(-12).map((l, i) => ["#" + (i + 1), l])
    ];
    return devCard(`${p.name}`, rows);
  });
}

export async function showPluginInspector() {
  import("./analytics.js").then(m => m.track("plugin_inspector_open", {})).catch(() => {});
  await showDev("Plugin inspector", { visual: () => devGrid(...pluginCards()), raw: () => inspectData(), every: 1000 });
}
