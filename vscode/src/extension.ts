// Codewalk for VS Code: a thin shell around the codewalk engine.
// It picks the function and the input, highlights the current line and shows
// the narration. Everything else happens in `python -m codewalk serve`.

import * as fs from "fs";
import * as path from "path";
import * as vscode from "vscode";
import { EngineClient, Step } from "./engine";
import { PanelCommand, WalkPanel } from "./panel";
import { functionAt, listFunctions } from "./targets";

let active: Session | undefined;
let output: vscode.OutputChannel;

const currentLine = vscode.window.createTextEditorDecorationType({
  isWholeLine: true,
  backgroundColor: new vscode.ThemeColor("editor.stackFrameHighlightBackground"),
  borderColor: new vscode.ThemeColor("focusBorder"),
  borderWidth: "0 0 0 3px",
  borderStyle: "solid",
});

export function activate(context: vscode.ExtensionContext) {
  output = vscode.window.createOutputChannel("Codewalk");
  context.subscriptions.push(
    output,
    currentLine,
    vscode.commands.registerCommand("codewalk.start", (uri?: vscode.Uri, qualname?: string) => start(context, uri, qualname)),
    vscode.commands.registerCommand("codewalk.stop", () => active?.dispose()),
    vscode.languages.registerCodeLensProvider({ language: "python" }, new WalkLens()),
  );
}

export function deactivate() {
  active?.dispose();
}

class WalkLens implements vscode.CodeLensProvider {
  provideCodeLenses(doc: vscode.TextDocument): vscode.CodeLens[] {
    if (!vscode.workspace.getConfiguration("codewalk").get<boolean>("codeLens", true)) { return []; }
    const lines = doc.getText().split(/\r?\n/);
    return listFunctions(lines).map((fn) => new vscode.CodeLens(new vscode.Range(fn.line, 0, fn.line, 0), {
      title: "▶ Walk through",
      command: "codewalk.start",
      arguments: [doc.uri, fn.qualname],
    }));
  }
}

function pythonPath(folder: vscode.WorkspaceFolder): string {
  const own = vscode.workspace.getConfiguration("codewalk", folder.uri).get<string>("python");
  if (own) { return own; }
  const fromPython = vscode.workspace.getConfiguration("python", folder.uri).get<string>("defaultInterpreterPath");
  if (fromPython && fromPython !== "python") { return fromPython.replace("${workspaceFolder}", folder.uri.fsPath); }
  return process.platform === "win32" ? "python" : "python3";
}

async function pickInput(context: vscode.ExtensionContext, folder: vscode.WorkspaceFolder, key: string): Promise<unknown | undefined> {
  const remembered = context.workspaceState.get<string>(`input:${key}`);
  type Item = vscode.QuickPickItem & { id: string };
  const items: Item[] = [];
  if (remembered) { items.push({ id: "last", label: "$(history) Same input as last time", detail: remembered.slice(0, 120) }); }
  items.push(
    { id: "file", label: "$(json) Pick a JSON file…", detail: '{"args": [...], "kwargs": {...}} or an object of keyword arguments' },
    { id: "type", label: "$(edit) Type JSON…" },
    { id: "none", label: "$(circle-slash) No arguments" },
  );
  const choice = await vscode.window.showQuickPick(items, { title: "Codewalk: what input should the function run with?" });
  if (!choice) { return undefined; }
  let text: string | undefined;
  if (choice.id === "last") { text = remembered; }
  if (choice.id === "none") { text = "{}"; }
  if (choice.id === "file") {
    const picked = await vscode.window.showOpenDialog({ defaultUri: folder.uri, filters: { JSON: ["json"] }, canSelectMany: false });
    if (!picked?.length) { return undefined; }
    text = fs.readFileSync(picked[0].fsPath, "utf8");
  }
  if (choice.id === "type") {
    text = await vscode.window.showInputBox({
      title: "Input as JSON",
      prompt: 'Keyword arguments, e.g. {"cart": {"items": []}, "user": {"id": "u1"}}, or {"args": [...]}',
      value: remembered ?? "{}",
      validateInput: (v) => { try { JSON.parse(v); return undefined; } catch (e) { return String(e); } },
    });
  }
  if (text === undefined) { return undefined; }
  await context.workspaceState.update(`input:${key}`, text);
  return JSON.parse(text);
}

async function start(context: vscode.ExtensionContext, uri?: vscode.Uri, qualname?: string) {
  const editor = vscode.window.activeTextEditor;
  const docUri = uri ?? editor?.document.uri;
  if (!docUri || !docUri.fsPath.endsWith(".py")) {
    void vscode.window.showWarningMessage("Codewalk: open a Python file and put the cursor in a function.");
    return;
  }
  const folder = vscode.workspace.getWorkspaceFolder(docUri);
  if (!folder) { void vscode.window.showWarningMessage("Codewalk: open the file inside a workspace folder."); return; }
  const doc = await vscode.workspace.openTextDocument(docUri);
  if (!qualname) {
    const line = editor && editor.document.uri.toString() === docUri.toString() ? editor.selection.active.line : 0;
    qualname = functionAt(doc.getText().split(/\r?\n/), line)?.qualname;
  }
  if (!qualname) { void vscode.window.showWarningMessage("Codewalk: put the cursor inside the function to walk through."); return; }

  const rel = path.relative(folder.uri.fsPath, docUri.fsPath).split(path.sep).join("/");
  const target = `${rel}:${qualname}`;
  const input = await pickInput(context, folder, target);
  if (input === undefined) { return; }
  const goal = await vscode.window.showInputBox({
    title: "Anything specific you want to understand? (optional)",
    placeHolder: "e.g. why does a VIP get this price?",
  });
  if (goal === undefined) { return; }

  active?.dispose();
  active = new Session(folder, target, qualname, input, goal);
  await active.begin();
}

class Session {
  private engine: EngineClient;
  private panel: WalkPanel;
  private sessionId?: string;
  private busy = false;
  private auto = false;
  private done = false;
  private disposed = false;

  constructor(
    private folder: vscode.WorkspaceFolder,
    private target: string,
    title: string,
    private input: unknown,
    private goal: string,
  ) {
    this.engine = new EngineClient(pythonPath(folder), folder.uri.fsPath, (l) => output.appendLine(l));
    this.panel = new WalkPanel(title, (cmd) => void this.onCommand(cmd), () => this.dispose());
  }

  async begin() {
    const cfg = vscode.workspace.getConfiguration("codewalk", this.folder.uri);
    try {
      this.panel.setStatus("Starting the debugger…", true);
      await this.engine.request("initialize");
      const started = await this.engine.request<{ sessionId: string; narrator: string }>("walkthrough/start", {
        target: this.target,
        cwd: this.folder.uri.fsPath,
        input: this.input,
        goal: this.goal || undefined,
        narrator: cfg.get<string>("narrator", "auto"),
        model: cfg.get<string>("model") || undefined,
        python: pythonPath(this.folder),
      });
      this.sessionId = started.sessionId;
      this.panel.setStatus(`${this.target} · narrator: ${started.narrator === "ClaudeNarrator" ? "Claude" : "offline rules"}`);
      await this.advance();
    } catch (err) {
      this.fail(err);
    }
  }

  private async onCommand(cmd: PanelCommand) {
    if (cmd === "stop") { this.dispose(); return; }
    if (cmd === "auto") {
      this.auto = !this.auto;
      this.panel.setAuto(this.auto);
      if (this.auto) { void this.autoLoop(); }
      return;
    }
    this.auto = false;
    this.panel.setAuto(false);
    await this.advance(cmd === "next" ? undefined : cmd);
  }

  private async autoLoop() {
    const delay = vscode.workspace.getConfiguration("codewalk").get<number>("autoPlayDelayMs", 1800);
    while (this.auto && !this.done && !this.disposed) {
      await this.advance();
      await new Promise((r) => setTimeout(r, delay));
    }
  }

  private async advance(action?: string) {
    if (this.busy || this.done || !this.sessionId) { return; }
    this.busy = true;
    this.panel.setStatus("Thinking…", true);
    try {
      const { step } = await this.engine.request<{ step: Step }>("walkthrough/next", { sessionId: this.sessionId, action });
      this.panel.setStatus(this.target);
      this.panel.showStep(step);
      if (step.kind === "done") {
        this.done = true;
        this.auto = false;
        this.panel.setAuto(false);
        this.clearHighlight();
      } else {
        await this.highlight(step);
      }
    } catch (err) {
      this.fail(err);
    } finally {
      this.busy = false;
    }
  }

  private async highlight(step: Step) {
    if (!step.file || !step.line) { return; }
    const doc = await vscode.workspace.openTextDocument(vscode.Uri.file(step.file));
    const editor = await vscode.window.showTextDocument(doc, { viewColumn: vscode.ViewColumn.One, preserveFocus: true, preview: false });
    const range = new vscode.Range(step.line - 1, 0, step.line - 1, 0);
    this.clearHighlight();
    editor.setDecorations(currentLine, [range]);
    editor.revealRange(range, vscode.TextEditorRevealType.InCenterIfOutsideViewport);
  }

  private clearHighlight() {
    for (const e of vscode.window.visibleTextEditors) { e.setDecorations(currentLine, []); }
  }

  private fail(err: unknown) {
    const message = err instanceof Error ? err.message : String(err);
    output.appendLine(message);
    this.panel.showError(message);
    this.done = true;
  }

  dispose() {
    if (this.disposed) { return; }
    this.disposed = true;
    this.auto = false;
    if (this.sessionId && !this.done) { void this.engine.request("walkthrough/stop", { sessionId: this.sessionId }).catch(() => undefined); }
    this.engine.dispose();
    this.clearHighlight();
    this.panel.dispose();
    if (active === this) { active = undefined; }
  }
}
