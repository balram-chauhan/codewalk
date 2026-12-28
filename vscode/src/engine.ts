// Talks to `python -m codewalk serve`: JSON-RPC 2.0, one JSON object per line.
// All the smarts live in that engine; this file only moves messages.

import { ChildProcessWithoutNullStreams, spawn } from "child_process";

export interface VarChange { name: string; old: string | null; new: string | null }

export interface Step {
  index: number;
  kind: "step" | "exception" | "done";
  file: string | null;
  line: number | null;
  function: string | null;
  code: string;
  depth: number;
  stack: string[];
  locals: Record<string, string>;
  changes: VarChange[];
  returned: Record<string, string>;
  boundary_calls: Array<Record<string, unknown>>;
  output: string;
  exception: string | null;
  narration: string;
  risk: string;
  action: string | null;
  result: { ok: boolean; value?: unknown; repr?: string; error?: string } | null;
  source?: string;
  narration_request?: { system: string; prompt: string; schema: unknown } | null;
}

export type Action = "step_in" | "step_over" | "step_out";

interface Pending { resolve: (v: any) => void; reject: (e: Error) => void }

export class EngineClient {
  private proc: ChildProcessWithoutNullStreams;
  private nextId = 1;
  private pending = new Map<number, Pending>();
  private buffer = "";
  private stderr = "";

  constructor(python: string, cwd: string, private log: (line: string) => void) {
    this.proc = spawn(python, ["-m", "codewalk", "serve"], { cwd, env: process.env });
    this.proc.stdout.setEncoding("utf8");
    this.proc.stdout.on("data", (chunk: string) => this.onData(chunk));
    this.proc.stderr.setEncoding("utf8");
    this.proc.stderr.on("data", (chunk: string) => {
      this.stderr += chunk;
      this.log(chunk.trimEnd());
    });
    this.proc.on("error", (err) => this.failAll(err));
    this.proc.on("exit", (code) => {
      const hint = this.stderr.includes("No module named codewalk")
        ? `codewalk is not installed for ${python}. Run: "${python}" -m pip install "codewalk @ git+https://github.com/balram-chauhan/codewalk"`
        : `codewalk engine exited (${code}). ${this.stderr.slice(-400)}`;
      this.failAll(new Error(hint));
    });
  }

  private onData(chunk: string) {
    this.buffer += chunk;
    let nl: number;
    while ((nl = this.buffer.indexOf("\n")) >= 0) {
      const line = this.buffer.slice(0, nl).trim();
      this.buffer = this.buffer.slice(nl + 1);
      if (!line) { continue; }
      let msg: any;
      try { msg = JSON.parse(line); } catch { this.log(`unparsable: ${line}`); continue; }
      const waiter = this.pending.get(msg.id);
      if (!waiter) { continue; }
      this.pending.delete(msg.id);
      if (msg.error) { waiter.reject(new Error(msg.error.message)); } else { waiter.resolve(msg.result); }
    }
  }

  private failAll(err: Error) {
    for (const w of this.pending.values()) { w.reject(err); }
    this.pending.clear();
  }

  request<T = any>(method: string, params: Record<string, unknown> = {}): Promise<T> {
    const id = this.nextId++;
    return new Promise<T>((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      this.proc.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    });
  }

  dispose() {
    try { this.proc.stdin.write(JSON.stringify({ jsonrpc: "2.0", id: 0, method: "shutdown" }) + "\n"); } catch { /* gone */ }
    setTimeout(() => this.proc.kill(), 1500);
  }
}
