import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import path from "node:path";

const windows = process.platform === "win32";
const frontend = fileURLToPath(new URL(".", import.meta.url));
const npm = windows ? "npm.cmd" : "npm";
const env = { ...process.env };
env.npm_config_cache ||= path.resolve(frontend, "../target/npm-cache");

for (const args of [["ci", "--include=dev", "--no-audit", "--no-fund"], ["run", "build"]]) {
  const result = spawnSync(npm, args, { cwd: frontend, env, shell: windows, stdio: "inherit" });
  if (result.error) throw result.error;
  if (result.status !== 0) process.exit(result.status ?? 1);
}
