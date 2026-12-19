// Finds the Python function around the cursor without needing a language server.

export interface FunctionTarget { qualname: string; line: number }

const DEF = /^(\s*)(?:async\s+)?def\s+([A-Za-z_]\w*)\s*\(/;
const CLASS = /^(\s*)class\s+([A-Za-z_]\w*)\b/;

function indentOf(text: string): number {
  return text.length - text.trimStart().length;
}

/** Every def in the file with its qualified name, e.g. "Cart.total". */
export function listFunctions(lines: string[]): FunctionTarget[] {
  const scope: Array<{ indent: number; name: string }> = [];
  const found: FunctionTarget[] = [];
  lines.forEach((text, i) => {
    if (!text.trim() || text.trimStart().startsWith("#")) { return; }
    const indent = indentOf(text);
    while (scope.length && scope[scope.length - 1].indent >= indent) { scope.pop(); }
    const def = DEF.exec(text);
    const cls = CLASS.exec(text);
    if (def) {
      const qualname = [...scope.map((s) => s.name), def[2]].join(".");
      // Functions nested inside functions can't be called from outside; skip them.
      if (!scope.some((s) => s.name.startsWith("def:"))) { found.push({ qualname, line: i }); }
      scope.push({ indent, name: `def:${def[2]}` });
    } else if (cls) {
      scope.push({ indent, name: cls[2] });
    }
  });
  return found.map((f) => ({ ...f, qualname: f.qualname.replace(/def:/g, "") }));
}

/** The innermost callable function that contains `line` (0-based). */
export function functionAt(lines: string[], line: number): FunctionTarget | undefined {
  const all = listFunctions(lines);
  let best: FunctionTarget | undefined;
  for (const fn of all) {
    if (fn.line > line) { break; }
    const indent = indentOf(lines[fn.line]);
    let end = lines.length;
    for (let i = fn.line + 1; i < lines.length; i++) {
      const t = lines[i];
      if (t.trim() && !t.trimStart().startsWith("#") && indentOf(t) <= indent) { end = i; break; }
    }
    if (line < end) { best = fn; }
  }
  return best;
}
