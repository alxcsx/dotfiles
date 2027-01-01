// Entry point for agent panels: selects the view by props().part and delegates to it.

import { View } from "gpui-kit";
import { props } from "herdr";
import { BoardView } from "./board.js";
import { ExtensionsView } from "./extensions.js";
import { ModelsView } from "./models.js";
import { ResumeView } from "./resume.js";
import { RunView } from "./run.js";
import { UsageView } from "./usage.js";

const PARTS = {
  board: BoardView,
  run: RunView,
  resume: ResumeView,
  models: ModelsView,
  usage: UsageView,
  extensions: ExtensionsView,
};

export default class AgentPanels extends View {
  init(p, cx) {
    const Part = PARTS[props()?.part ?? "extensions"] ?? ExtensionsView;
    this.view = new Part();
    this.view.init(p, cx);
  }

  render(cx) {
    return this.view.render(cx);
  }
}
