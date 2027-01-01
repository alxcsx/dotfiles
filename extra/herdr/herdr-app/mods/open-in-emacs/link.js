// Ctrl/Cmd-click on a file path: open it in the running Emacs, at its line.
import { exec } from "herdr";

const VIEWER_FILES = /\.(png|jpe?g|gif|webp|svg|pdf|html?|mp[34]|webm|zip)$/i;

export async function handleLink({ link }) {
  // Remote or missing files, and those with a better viewer, keep the default opener.
  if (link.kind !== "file" || !link.path || VIEWER_FILES.test(link.path)) return "pass";
  const position = link.line ? [`+${link.line}${link.column ? `:${link.column}` : ""}`] : [];
  // -r reuses a frame, or creates one when only the daemon is running.
  const result = await exec("emacsclient", ["-n", "-r", ...position, link.path], { on: null });
  return result.code === 0 ? "handled" : "pass";
}
