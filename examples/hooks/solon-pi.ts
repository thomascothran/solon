// Pi extension: runs Solon on each file the agent edits and shows it any
// violations. Setup is in README.md.
import { dirname, resolve } from "node:path";
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

export default function (pi: ExtensionAPI) {
  // The checkout or worktree containing dir, and the repository it belongs to.
  async function gitInfo(dir: string) {
    const { code, stdout } = await pi.exec("git", [
      "-C", dir, "rev-parse", "--path-format=absolute", "--show-toplevel", "--git-common-dir",
    ]);
    const [root, repository] = stdout.trim().split("\n");
    return code === 0 ? { root, repository } : undefined;
  }

  pi.on("tool_result", async (event, ctx) => {
    if (event.isError || (event.toolName !== "edit" && event.toolName !== "write")) return;

    // Check any worktree of the session's repository, and nothing outside it.
    const file = resolve(ctx.cwd, String(event.input.path));
    const [session, edited] = await Promise.all([gitInfo(ctx.cwd), gitInfo(dirname(file))]);
    if (!session || !edited || session.repository !== edited.repository) return;

    const { code, stdout, stderr } = await pi.exec(
      "bb", ["solon", "--root", edited.root, "--files", file],
      { cwd: edited.root, signal: ctx.signal },
    );
    if (code === 0 || ctx.signal?.aborted) return;

    // Exit 1 is violations. Anything else is Solon failing, which is for the user to fix.
    if (code !== 1) {
      if (ctx.hasUI) ctx.ui.notify(`Solon could not run: ${(stderr || stdout).trim()}`, "warning");
      return;
    }

    // A codemode script may drop the results of the edits it makes, so message the agent directly.
    if (event.parentToolCallId) {
      pi.sendMessage(
        { customType: "solon", content: stdout.trim(), display: true },
        { deliverAs: "steer" },
      );
      return;
    }
    return { content: [...event.content, { type: "text" as const, text: stdout.trim() }] };
  });
}
