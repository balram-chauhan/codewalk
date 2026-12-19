// Reads a model's JSON answer. Kept free of the vscode module so it can be unit tested.

export interface Narration { narration: string; action: string; risk: string }

const ACTIONS = ["step_in", "step_over", "step_out"];

export function parseNarration(text: string, step: { depth: number }, maxDepth = 4): Narration | undefined {
  const start = text.indexOf("{");
  const end = text.lastIndexOf("}");
  if (start < 0 || end <= start) { return undefined; }
  let data: any;
  try { data = JSON.parse(text.slice(start, end + 1)); } catch { return undefined; }
  if (typeof data?.narration !== "string" || !data.narration.trim()) { return undefined; }
  let action = ACTIONS.includes(data.action) ? data.action : "step_over";
  if (action === "step_in" && step.depth >= maxDepth) { action = "step_over"; }
  return { narration: data.narration.trim(), action, risk: typeof data.risk === "string" ? data.risk.trim() : "" };
}
