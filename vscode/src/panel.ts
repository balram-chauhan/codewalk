// The narration panel. It only renders steps and sends button presses back.

import * as vscode from "vscode";
import { Step } from "./engine";

export type PanelCommand = "next" | "step_in" | "step_over" | "step_out" | "auto" | "stop";

export class WalkPanel {
  private panel: vscode.WebviewPanel;
  private disposed = false;

  constructor(title: string, onCommand: (cmd: PanelCommand) => void, onClose: () => void) {
    this.panel = vscode.window.createWebviewPanel("codewalk", `Codewalk: ${title}`, {
      viewColumn: vscode.ViewColumn.Beside,
      preserveFocus: true,
    }, { enableScripts: true, retainContextWhenHidden: true });
    this.panel.webview.html = this.html();
    this.panel.webview.onDidReceiveMessage((msg) => onCommand(msg.command as PanelCommand));
    this.panel.onDidDispose(() => { this.disposed = true; onClose(); });
  }

  get isDisposed() { return this.disposed; }

  showStep(step: Step) { if (!this.disposed) { void this.panel.webview.postMessage({ type: "step", step }); } }
  setStatus(text: string, busy = false) { if (!this.disposed) { void this.panel.webview.postMessage({ type: "status", text, busy }); } }
  setAuto(on: boolean) { if (!this.disposed) { void this.panel.webview.postMessage({ type: "auto", on }); } }
  showError(text: string) { if (!this.disposed) { void this.panel.webview.postMessage({ type: "error", text }); } }
  dispose() { if (!this.disposed) { this.panel.dispose(); } }

  private html(): string {
    const nonce = Math.random().toString(36).slice(2) + Math.random().toString(36).slice(2);
    return /* html */ `<!DOCTYPE html>
<html lang="en"><head><meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-${nonce}';">
<style>
  body { font-family: var(--vscode-font-family); color: var(--vscode-foreground); padding: 0 12px 24px; }
  .bar { position: sticky; top: 0; background: var(--vscode-editor-background); padding: 10px 0; display: flex; gap: 6px; flex-wrap: wrap; border-bottom: 1px solid var(--vscode-panel-border); }
  button { background: var(--vscode-button-secondaryBackground); color: var(--vscode-button-secondaryForeground); border: 0; padding: 5px 10px; border-radius: 3px; cursor: pointer; }
  button.primary { background: var(--vscode-button-background); color: var(--vscode-button-foreground); }
  button:disabled { opacity: .5; cursor: default; }
  #status { margin: 8px 0; opacity: .75; font-size: 12px; }
  .where { font-family: var(--vscode-editor-font-family); font-size: 12px; opacity: .8; }
  .code { font-family: var(--vscode-editor-font-family); background: var(--vscode-textCodeBlock-background); padding: 6px 8px; border-radius: 3px; margin: 6px 0; white-space: pre-wrap; }
  .narration { font-size: 14px; line-height: 1.5; margin: 10px 0; }
  .risk { border-left: 3px solid var(--vscode-editorWarning-foreground); padding: 4px 8px; margin: 8px 0; }
  .exception { border-left: 3px solid var(--vscode-editorError-foreground); padding: 4px 8px; margin: 8px 0; }
  .boundary { border-left: 3px solid var(--vscode-charts-purple); padding: 4px 8px; margin: 6px 0; font-family: var(--vscode-editor-font-family); font-size: 12px; white-space: pre-wrap; }
  h3 { font-size: 11px; text-transform: uppercase; letter-spacing: .05em; opacity: .7; margin: 16px 0 4px; }
  table { border-collapse: collapse; width: 100%; font-family: var(--vscode-editor-font-family); font-size: 12px; }
  td { padding: 2px 6px; vertical-align: top; word-break: break-all; }
  tr.changed td { background: var(--vscode-diffEditor-insertedTextBackground); }
  .old { text-decoration: line-through; opacity: .6; }
  #history div { font-size: 12px; padding: 4px 0; border-bottom: 1px solid var(--vscode-panel-border); opacity: .85; }
  #history .n { opacity: .6; font-family: var(--vscode-editor-font-family); }
</style></head>
<body>
<div class="bar">
  <button class="primary" id="next" title="Follow the narrator's choice">Next ▶</button>
  <button id="step_in">Step in</button>
  <button id="step_over">Step over</button>
  <button id="step_out">Step out</button>
  <button id="auto">Auto-play</button>
  <button id="stop">Stop</button>
</div>
<div id="status">Starting…</div>
<div id="current"></div>
<h3>Story so far</h3>
<div id="history"></div>
<script nonce="${nonce}">
  const vscode = acquireVsCodeApi();
  const $ = (id) => document.getElementById(id);
  const buttons = ["next", "step_in", "step_over", "step_out"];
  for (const id of [...buttons, "auto", "stop"]) { $(id).addEventListener("click", () => vscode.postMessage({ command: id })); }
  function el(tag, cls, text) { const e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined) e.textContent = text; return e; }
  function setBusy(busy) { for (const id of buttons) $(id).disabled = busy; }
  function describe(call) {
    const verb = { stub: "Intercepted", replay: "Replayed", record: "Recorded", live: "Really called" }[call.mode] || "Called";
    let text = verb + " " + call.target + "\\n  sent: " + JSON.stringify(call.kwargs && Object.keys(call.kwargs).length ? call.kwargs : call.args);
    text += call.raised ? "\\n  raised: " + call.raised : "\\n  got back: " + JSON.stringify(call.response);
    return text;
  }
  function render(step) {
    const root = $("current"); root.replaceChildren();
    if (step.kind === "done") {
      const r = step.result || {};
      root.append(el("div", "narration", step.narration || "Done."));
      root.append(el("div", r.ok ? "code" : "exception", r.ok ? "Returned " + r.repr : "Failed: " + r.error));
      for (const c of step.boundary_calls || []) root.append(el("div", "boundary", describe(c)));
      setBusy(true); $("auto").disabled = true;
      $("history").prepend(el("div", "", "■ " + (r.ok ? "Returned " + r.repr : "Failed: " + r.error)));
      return;
    }
    const where = (step.stack || []).join(" › ") + "  ·  line " + step.line;
    root.append(el("div", "where", "#" + step.index + "  " + where));
    root.append(el("div", "code", (step.code || "").trim()));
    if (step.exception) root.append(el("div", "exception", step.exception));
    for (const c of step.boundary_calls || []) root.append(el("div", "boundary", describe(c)));
    root.append(el("div", "narration", step.narration));
    if (step.risk) root.append(el("div", "risk", "⚠ " + step.risk));
    if (step.output) root.append(el("div", "code", step.output));
    const changed = new Map((step.changes || []).map((c) => [c.name, c]));
    const names = Object.keys(step.locals || {});
    if (names.length) {
      root.append(el("h3", "", "Variables"));
      const table = el("table");
      for (const name of names) {
        const tr = el("tr", changed.has(name) && changed.get(name).old !== null ? "changed" : "");
        tr.append(el("td", "", name));
        const td = el("td");
        const ch = changed.get(name);
        if (ch && ch.old !== null) { td.append(el("span", "old", ch.old), document.createTextNode("  ")); }
        td.append(document.createTextNode(step.locals[name]));
        tr.append(td); table.append(tr);
      }
      root.append(table);
    }
    const returned = Object.entries(step.returned || {});
    if (returned.length) {
      root.append(el("h3", "", "Just returned"));
      const table = el("table");
      for (const [k, v] of returned) { const tr = el("tr"); tr.append(el("td", "", k + "()"), el("td", "", v)); table.append(tr); }
      root.append(table);
    }
    $("next").textContent = "Next ▶ (" + (step.action || "step_in").replace("_", " ") + ")";
    const h = el("div"); h.append(el("span", "n", step.function + ":" + step.line + "  "), document.createTextNode(step.narration));
    $("history").prepend(h);
    setBusy(false);
  }
  window.addEventListener("message", (event) => {
    const msg = event.data;
    if (msg.type === "step") render(msg.step);
    if (msg.type === "status") { $("status").textContent = msg.text; if (msg.busy) setBusy(true); }
    if (msg.type === "auto") $("auto").textContent = msg.on ? "Pause" : "Auto-play";
    if (msg.type === "error") { $("current").replaceChildren(el("div", "exception", msg.text)); setBusy(true); }
  });
</script>
</body></html>`;
  }
}
