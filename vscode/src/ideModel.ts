// Narration with the language model already available in VS Code (for example
// GitHub Copilot), through the VS Code Language Model API. Codewalk itself
// sends nothing anywhere: the request goes wherever that model already goes.

import * as vscode from "vscode";
import { Step } from "./engine";
import { Narration, parseNarration } from "./narration";

export { Narration };

export class IdeNarrator {
  private model?: vscode.LanguageModelChat;
  private looked = false;

  constructor(private family: string) {}

  /** The model's display name, or undefined if VS Code has none to offer. */
  async modelName(): Promise<string | undefined> {
    return (await this.pick())?.name;
  }

  private async pick(): Promise<vscode.LanguageModelChat | undefined> {
    if (this.looked) { return this.model; }
    this.looked = true;
    if (!vscode.lm?.selectChatModels) { return undefined; }
    let models = this.family ? await vscode.lm.selectChatModels({ family: this.family }) : [];
    if (!models.length) { models = await vscode.lm.selectChatModels(); }
    this.model = models[0];
    return this.model;
  }

  /** Answer the engine's narration request. Returns undefined to keep the offline narration. */
  async narrate(step: Step, token: vscode.CancellationToken): Promise<Narration | undefined> {
    const req = step.narration_request;
    const model = await this.pick();
    if (!req || !model) { return undefined; }
    // The Language Model API has no system role, so the instructions lead the user message.
    const messages = [vscode.LanguageModelChatMessage.User(`${req.system}\n\n${req.prompt}`)];
    const response = await model.sendRequest(messages, { justification: "Codewalk explains each step of the code you are walking through." }, token);
    let text = "";
    for await (const chunk of response.text) { text += chunk; }
    return parseNarration(text, step);
  }
}
