#!/usr/bin/env node
/**
 * Background/monitored runner for `@deepseek-ai/dsh` (`--profile sdk`).
 *
 * Streams every step, tool call, tool result, reasoning snippet, and assistant
 * reply in real time to `tools/dsh-mcp/.logs/events.jsonl` and updates
 * `tools/dsh-mcp/.logs/current.json` so `watch-dsh` can supervise live.
 *
 * Designed to be launched non-blocking (e.g. OpenCode background shell) so the
 * orchestrator does not block while `dsh` works and gets notified on exit.
 */

import { spawn, execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import {
  appendFileSync,
  existsSync,
  mkdirSync,
  readFileSync,
  writeFileSync,
} from "node:fs";
import { dirname, join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";

const __dirname = dirname(fileURLToPath(import.meta.url));
const COMPAT_PATCH_PATH = join(__dirname, "compat.patch.yml");
const LOGS_DIR = join(__dirname, ".logs");
const EVENTS_FILE = join(LOGS_DIR, "events.jsonl");
const CURRENT_FILE = join(LOGS_DIR, "current.json");

mkdirSync(LOGS_DIR, { recursive: true });

// ---------------------------------------------------------------------------
// CLI arg parsing
// ---------------------------------------------------------------------------

function parseArgs(argv) {
  const opts = {
    title: "dsh-job",
    task: "",
    taskFile: "",
    cwd: process.cwd(),
    timeoutMs: 1800000, // 30 min default
    provider: "",
    model: "",
    sessionId: "",
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--title" && argv[i + 1]) opts.title = argv[++i];
    else if (a === "--task" && argv[i + 1]) opts.task = argv[++i];
    else if (a === "--task-file" && argv[i + 1]) opts.taskFile = argv[++i];
    else if (a === "--cwd" && argv[i + 1]) opts.cwd = argv[++i];
    else if (a === "--timeout-ms" && argv[i + 1]) opts.timeoutMs = Number(argv[++i]);
    else if (a === "--provider" && argv[i + 1]) opts.provider = argv[++i];
    else if (a === "--model" && argv[i + 1]) opts.model = argv[++i];
    else if (a === "--session-id" && argv[i + 1]) opts.sessionId = argv[++i];
  }
  if (opts.taskFile) {
    opts.task = readFileSync(resolve(opts.taskFile), "utf8");
  }
  return opts;
}

// ---------------------------------------------------------------------------
// dsh binary resolution & default model detection
// ---------------------------------------------------------------------------

function resolveDshLaunch() {
  const envBin = process.env.DSH_BIN_JS;
  if (envBin && existsSync(envBin)) {
    return { command: process.execPath, prefixArgs: [envBin] };
  }
  if (process.platform === "win32") {
    const candidates = [];
    if (process.env.APPDATA) {
      candidates.push(
        join(process.env.APPDATA, "npm", "node_modules", "@deepseek-ai", "dsh", "lib", "bin.js"),
      );
    }
    try {
      const out = execFileSync("where.exe", ["dsh.cmd"], {
        encoding: "utf8",
        stdio: ["ignore", "pipe", "ignore"],
      });
      for (const line of out.split(/\r?\n/)) {
        const t = line.trim();
        if (t) {
          candidates.push(
            join(dirname(t), "node_modules", "@deepseek-ai", "dsh", "lib", "bin.js"),
          );
        }
      }
    } catch {
      // ignore
    }
    for (const c of candidates) {
      if (existsSync(c)) return { command: process.execPath, prefixArgs: [c] };
    }
  }
  return { command: "dsh", prefixArgs: [] };
}

function detectDefaultModel(cwd) {
  const { command, prefixArgs } = resolveDshLaunch();
  try {
    const out = execFileSync(
      command,
      [...prefixArgs, "--profile", "headless", "--dump-config"],
      { cwd, encoding: "utf8", stdio: ["ignore", "pipe", "ignore"], timeout: 15000 },
    );
    const m = out.match(
      /agent-default-model[\s\S]{0,400}?provider:\s*([^\s\r\n#]+)[\s\S]{0,120}?model:\s*([^\s\r\n#]+)/,
    );
    if (m) {
      return {
        provider: m[1].replace(/^['"]|['"]$/g, ""),
        model: m[2].replace(/^['"]|['"]$/g, ""),
      };
    }
    const p = out.match(/provider:\s*([^\s\r\n#]+)\r?\n\s+model:\s*([^\s\r\n#]+)/);
    if (p) {
      return {
        provider: p[1].replace(/^['"]|['"]$/g, ""),
        model: p[2].replace(/^['"]|['"]$/g, ""),
      };
    }
  } catch {
    // fallback
  }
  return { provider: "deepseek-official", model: "deepseek-flash" };
}

// ---------------------------------------------------------------------------
// Live logging helpers
// ---------------------------------------------------------------------------

function emitEvent(event) {
  const record = { ts: new Date().toISOString(), ...event };
  appendFileSync(EVENTS_FILE, JSON.stringify(record) + "\n", "utf8");
}

function writeCurrent(state) {
  writeFileSync(CURRENT_FILE, JSON.stringify(state, null, 2), "utf8");
}

function summarizeToolArgs(name, rawArgs) {
  try {
    const obj = typeof rawArgs === "string" ? JSON.parse(rawArgs) : rawArgs || {};
    if (obj.command) {
      const desc = obj.description ? ` (${obj.description})` : "";
      return `${String(obj.command).replace(/\s+/g, " ").slice(0, 180)}${desc}`;
    }
    if (obj.path || obj.file_path || obj.filePath) {
      const p = obj.path || obj.file_path || obj.filePath;
      return String(p);
    }
    if (obj.pattern) {
      return `pattern=${obj.pattern}${obj.path ? ` in ${obj.path}` : ""}`;
    }
    return JSON.stringify(obj).slice(0, 180);
  } catch {
    return String(rawArgs || "").slice(0, 180);
  }
}

function extractToolResultSummary(evData) {
  const blocks = evData?.message?.content;
  if (!Array.isArray(blocks) || blocks.length === 0) return { isError: false, preview: "" };
  const first = blocks[0];
  const isError = Boolean(first?.isError);
  let text = "";
  if (Array.isArray(first?.content)) {
    text = first.content
      .filter((b) => b?.type === "text" && typeof b.text === "string")
      .map((b) => b.text)
      .join("\n");
  } else if (typeof first?.content === "string") {
    text = first.content;
  }
  const clean = text.trim();
  const lines = clean ? clean.split(/\r?\n/) : [];
  const head = lines.slice(0, 3).join(" | ").slice(0, 220);
  const extra = lines.length > 3 ? ` (+${lines.length - 3} lines)` : "";
  return { isError, preview: head + extra, callId: first?.toolCallId || evData?.message?.source?.callId };
}

// ---------------------------------------------------------------------------
// Main execution
// ---------------------------------------------------------------------------

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  if (!opts.task.trim()) {
    console.error("Usage: node dsh-job-runner.mjs --title <name> --task <text> | --task-file <file>");
    process.exit(2);
  }

  const cwd = resolve(opts.cwd);
  const defaults = detectDefaultModel(cwd);
  const provider = opts.provider || defaults.provider;
  const model = opts.model || defaults.model;
  const jobId = new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19) + "-" + randomUUID().slice(0, 6);
  const sessionId = opts.sessionId || `job-${jobId}`;
  const resultFile = join(LOGS_DIR, `job-${jobId}.result.md`);

  const state = {
    jobId,
    title: opts.title,
    sessionId,
    cwd,
    provider,
    model,
    status: "starting",
    runnerPid: process.pid,
    dshPid: null,
    startedAt: new Date().toISOString(),
    finishedAt: null,
    step: 0,
    toolCalls: 0,
    lastActivity: "booting dsh sdk",
    lastActivityAt: new Date().toISOString(),
    resultFile,
    error: null,
  };
  writeCurrent(state);
  emitEvent({
    type: "job_start",
    jobId,
    title: opts.title,
    sessionId,
    provider,
    model,
    cwd,
  });

  const { command, prefixArgs } = resolveDshLaunch();
  const dshArgs = [...prefixArgs, "--profile", "sdk"];
  if (process.env.DSH_NO_COMPAT_PATCH !== "1" && existsSync(COMPAT_PATCH_PATH)) {
    dshArgs.push("--patch", COMPAT_PATCH_PATH);
  }

  const child = spawn(command, dshArgs, {
    cwd,
    env: process.env,
    stdio: ["pipe", "pipe", "pipe"],
    shell: false,
    windowsHide: true,
  });

  state.dshPid = child.pid;
  state.status = "running";
  writeCurrent(state);

  let nextId = 1;
  const pending = new Map();
  let sawRunning = false;
  let sawTurnEnd = false;
  let turnEndReason = null;
  let finalReply = "";
  const callNames = new Map();
  const stderrTail = [];
  let finished = false;

  const sendReq = (method, params, timeoutMs = 30000) => {
    const id = nextId++;
    const line = JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n";
    return new Promise((res, rej) => {
      const t = setTimeout(() => {
        pending.delete(id);
        rej(new Error(`SDK request "${method}" timed out after ${timeoutMs}ms`));
      }, timeoutMs);
      pending.set(id, {
        resolve: (v) => {
          clearTimeout(t);
          res(v);
        },
        reject: (e) => {
          clearTimeout(t);
          rej(e);
        },
      });
      child.stdin.write(line, "utf8");
    });
  };

  child.stderr.setEncoding("utf8");
  child.stderr.on("data", (chunk) => {
    for (const line of chunk.split(/\r?\n/)) {
      const t = line.trim();
      if (!t) continue;
      stderrTail.push(t);
      if (stderrTail.length > 50) stderrTail.shift();
      // Skip noisy known harmless patch warning
      if (!t.includes('entry "tool-plugin-manager" not found')) {
        emitEvent({ type: "stderr", jobId, text: t });
      }
    }
  });

  let resolveTurn;
  let rejectTurn;
  const turnDone = new Promise((res, rej) => {
    resolveTurn = res;
    rejectTurn = rej;
  });

  const rl = createInterface({ input: child.stdout, crlfDelay: Infinity });
  rl.on("line", (line) => {
    if (!line.trim()) return;
    let msg;
    try {
      msg = JSON.parse(line);
    } catch {
      return;
    }
    if (msg.id !== undefined && msg.method === undefined) {
      const entry = pending.get(msg.id);
      if (!entry) return;
      pending.delete(msg.id);
      if (msg.error) entry.reject(new Error(`SDK error ${msg.error.code}: ${msg.error.message}`));
      else entry.resolve(msg.result);
      return;
    }

    if (msg.method === "session.event" && msg.params?.sessionId === sessionId) {
      const ev = msg.params.event;
      if (!ev) return;

      if (ev.type === "step/start") {
        state.step = ev.data?.step ?? state.step + 1;
        state.lastActivity = `step ${state.step}`;
        state.lastActivityAt = new Date().toISOString();
        writeCurrent(state);
        emitEvent({ type: "step", jobId, turn: ev.data?.turn, step: state.step });
      } else if (ev.type === "assistant/message") {
        const blocks = ev.data?.message?.content;
        if (Array.isArray(blocks)) {
          const texts = [];
          const reasonings = [];
          for (const b of blocks) {
            if (!b) continue;
            if (b.type === "text" && typeof b.text === "string" && b.text.trim()) {
              texts.push(b.text.trim());
            } else if (
              (b.type === "thinking" || b.type === "reasoning") &&
              typeof (b.text ?? b.thinking) === "string"
            ) {
              const r = (b.text ?? b.thinking).trim();
              if (r) reasonings.push(r);
            }
          }
          if (reasonings.length > 0) {
            const rSummary = reasonings.join(" ").replace(/\s+/g, " ").slice(0, 220);
            emitEvent({ type: "reasoning", jobId, step: state.step, text: rSummary });
          }
          if (texts.length > 0) {
            const joined = texts.join("\n\n");
            finalReply = joined;
            state.lastActivity = joined.replace(/\s+/g, " ").slice(0, 120);
            state.lastActivityAt = new Date().toISOString();
            writeCurrent(state);
            emitEvent({
              type: "assistant_text",
              jobId,
              step: state.step,
              text: joined.slice(0, 400),
            });
          }
        }
      } else if (ev.type === "tool/call") {
        const name = ev.data?.name || "unknown";
        const callId = ev.data?.callId || "";
        const summary = summarizeToolArgs(name, ev.data?.arguments);
        callNames.set(callId, name);
        state.toolCalls += 1;
        state.lastActivity = `${name}: ${summary.slice(0, 100)}`;
        state.lastActivityAt = new Date().toISOString();
        writeCurrent(state);
        emitEvent({
          type: "tool_call",
          jobId,
          step: state.step,
          callId,
          name,
          summary,
        });
      } else if (ev.type === "tool/result") {
        const info = extractToolResultSummary(ev.data);
        const name = callNames.get(info.callId) || "tool";
        state.lastActivityAt = new Date().toISOString();
        writeCurrent(state);
        emitEvent({
          type: "tool_result",
          jobId,
          step: state.step,
          callId: info.callId,
          name,
          isError: info.isError,
          preview: info.preview,
        });
      } else if (ev.type === "turn/end") {
        sawTurnEnd = true;
        turnEndReason = ev.data?.reason ?? null;
      }
    } else if (msg.method === "session.status" && msg.params?.sessionId === sessionId) {
      const st = msg.params.status;
      if (st === "running") sawRunning = true;
      else if (st === "idle" && (sawRunning || sawTurnEnd)) {
        resolveTurn();
      }
    }
  });

  child.on("close", (code, signal) => {
    if (!finished) {
      rejectTurn(
        new Error(
          `dsh exited early (code=${code}, signal=${signal})` +
            (stderrTail.length ? `\n${stderrTail.slice(-10).join("\n")}` : ""),
        ),
      );
    }
  });

  const killChild = async () => {
    try {
      await sendReq("shutdown", undefined, 5000);
    } catch {
      // ignore
    }
    if (!child.killed) {
      try {
        child.stdin.end();
      } catch {
        // ignore
      }
      child.kill("SIGTERM");
    }
  };

  process.on("SIGINT", async () => {
    state.status = "aborted";
    state.finishedAt = new Date().toISOString();
    writeCurrent(state);
    emitEvent({ type: "job_end", jobId, title: opts.title, status: "aborted" });
    await killChild();
    process.exit(130);
  });

  const timeoutTimer =
    opts.timeoutMs > 0
      ? setTimeout(() => {
          rejectTurn(new Error(`Job timed out after ${opts.timeoutMs}ms`));
        }, opts.timeoutMs)
      : null;

  try {
    await sendReq("initialize", { cwd, provider, model }, 30000);
    await sendReq(
      "session/prompt",
      { sessionId, contentBlocks: [{ type: "text", text: opts.task }] },
      30000,
    );
    await turnDone;
    finished = true;
    if (timeoutTimer) clearTimeout(timeoutTimer);

    const ok = !turnEndReason || turnEndReason.kind === "completed";
    state.status = ok ? "completed" : "failed";
    state.finishedAt = new Date().toISOString();
    state.lastActivity = ok ? "completed" : `failed: ${turnEndReason?.kind}`;
    if (!ok && turnEndReason?.error) {
      state.error = `${turnEndReason.error.code ?? ""} ${turnEndReason.error.message ?? ""}`.trim();
    }
    writeCurrent(state);

    const durationSec = Math.round(
      (Date.parse(state.finishedAt) - Date.parse(state.startedAt)) / 1000,
    );
    const md = [
      `# DSH Job Result: ${opts.title}`,
      ``,
      `- **Job ID:** ${jobId}`,
      `- **Status:** ${state.status}`,
      `- **Model:** ${provider}/${model}`,
      `- **Steps:** ${state.step}`,
      `- **Tool Calls:** ${state.toolCalls}`,
      `- **Duration:** ${durationSec}s`,
      state.error ? `- **Error:** ${state.error}` : "",
      ``,
      `## Final Reply`,
      ``,
      finalReply || "(empty reply)",
      ``,
    ]
      .filter((x) => x !== null)
      .join("\n");
    writeFileSync(resultFile, md, "utf8");

    emitEvent({
      type: "job_end",
      jobId,
      title: opts.title,
      status: state.status,
      durationSec,
      steps: state.step,
      toolCalls: state.toolCalls,
      resultFile,
      error: state.error,
    });

    await killChild();

    console.log(`=== DSH JOB ${state.status.toUpperCase()}: ${opts.title} ===`);
    console.log(`jobId=${jobId} duration=${durationSec}s steps=${state.step} toolCalls=${state.toolCalls}`);
    console.log(`resultFile=${resultFile}`);
    console.log("");
    console.log(finalReply || "(empty reply)");
    process.exit(ok ? 0 : 1);
  } catch (err) {
    finished = true;
    if (timeoutTimer) clearTimeout(timeoutTimer);
    const msg = err instanceof Error ? err.message : String(err);
    state.status = "failed";
    state.error = msg;
    state.finishedAt = new Date().toISOString();
    state.lastActivity = `error: ${msg.slice(0, 120)}`;
    writeCurrent(state);
    emitEvent({
      type: "job_end",
      jobId,
      title: opts.title,
      status: "failed",
      error: msg,
    });
    await killChild();
    console.error(`=== DSH JOB FAILED: ${opts.title} ===\n${msg}`);
    process.exit(1);
  }
}

main();
