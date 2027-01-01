// Resume handoff popup: picks an agent to resume a handoff note, remembering the last choice.

import { div } from "gpui-kit";
import { h_flex, v_flex } from "gpui-base";
import { closeOverlay, props, run, setShared, shared, theme } from "herdr";
import { icon } from "./kit.js";

export class ResumeView {
  init() {
    this.resume = props()?.resume;
  }

  render() {
    const t = theme();
    const { note, choices } = this.resume;
    const current = shared("agent-board.agent") ?? choices[0]?.id;
    return v_flex()
      .id("agent-board-resume")
      .size_full()
      .overflow_y_scrollbar()
      .bg(t.popover)
      .text_size(13)
      .child(div().flex_none().px(12).py(6).text_size(12).text_color(t.dim).child("Resume with"))
      .children(choices.map((choice) => {
        const model = choice.model.split("/").pop();
        return h_flex()
          .id(`choice-${choice.id}`)
          .flex_none()
          .h(28)
          .px(12)
          .gap(8)
          .items_center()
          .cursor_pointer()
          .hover((s) => s.bg(t.hover))
          .accessibility_label(`${choice.agent} (${model})`)
          .tooltip(choice.argv.join(" "))
          .on_click(() => {
            setShared("agent-board.agent", choice.id);
            closeOverlay(props()?.overlay);
            resumeHandoff(note, choice);
          })
          .child(div().w(62).flex_none().text_color(t.muted).child(choice.agent))
          .child(div().flex_1().min_w(0).truncate().text_color(t.foreground).child(model))
          .when(choice.id === current, (el) => el.child(icon("check.svg", t.accent)));
      }));
  }
}

function resumeHandoff(note, choice) {
  const task = `Resume the handoff ${note.path}`;
  run("tab.new", {
    folder: note.path.split("/.agents/handoff/")[0],
    ...(choice.prompt_flag
      ? { argv: [...choice.argv, choice.prompt_flag, task] }
      : { argv: choice.argv, task }),
  });
}
