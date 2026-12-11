#!/usr/bin/env node
/**
 * Real-time DSH Supervisor ("监工") Console
 *
 * Watches `tools/dsh-mcp/.logs/events.jsonl` and `current.json` and renders
 * a live, color-coded stream of every step, tool call, tool result, reasoning
 * snippet, and job completion from `dsh`.
 *
 * Usage:
 *   node tools/dsh-mcp/watch-dsh.mjs            # live tail (shows current job + new events)
 *   node tools/dsh-mcp/watch-dsh.mjs --all      # replay entire events.jsonl from start
 */

import { existsSync, mkdirSync, readFileSync, statSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = dirname(fileURLToPath(import.meta.url));
const LOGS_DIR = join(__dirname, ".logs");
const EVENTS_FILE = join(LOGS_DIR, "events.jsonl");
const CURRENT_FILE = join(LOGS_DIR, "current.json");

mkdirSync(LOGS_DIR, { recursive: true });

const C = {
  reset: "\x1b[0m",
  bold: "\x1b[1m",
  dim: "\x1b[2m",
  cyan: "\x1b[36m",
  green: "\x1b[32m",
  yellow: "\x1b[33m",
  red: "\x1b[31m",
  magenta: "\x1b[35m",
  gray: "\x1b[90m",
  white: "\x1b[97m",
};

function fmtTime(iso) {
  try {
    const d = new Date(iso);
    return d.toTimeString().slice(0, 8);
  } catch {
    return "??:??:??";
  }
}

function fmtElapsed(startIso, endIso) {
  const s = Math.max(0, Math.round(((endIso ? Date.parse(endIso) : Date.now()) - Date.parse(startIso)) / 1000));
  const m = Math.floor(s / 60);
  const rem = s % 60;
  return m > 0 ? `${m}m${String(rem).padStart(2, "0")}s` : `${rem}s`;
}

function printBanner() {
  console.log(`${C.cyan}${C.bold}================================================================${C.reset}`);
  console.log(`${C.cyan}${C.bold}  DSH 实时监工台 (Mcoo Light Iris Addon)  |  Ctrl+C 退出${C.reset}`);
  console.log(`${C.cyan}${C.bold}================================================================${C.reset}`);
  if (existsSync(CURRENT_FILE)) {
    try {
      const cur = JSON.parse(readFileSync(CURRENT_FILE, "utf8"));
      const color =
        cur.status === "running"
          ? C.yellow
          : cur.status === "completed"
            ? C.green
            : C.red;
      console.log(
        `${C.bold}当前任务:${C.reset} ${cur.title}  ` +
          `${color}[${String(cur.status).toUpperCase()}]${C.reset}  ` +
          `${C.dim}model=${cur.provider}/${cur.model}  steps=${cur.step}  tools=${cur.toolCalls}  elapsed=${fmtElapsed(cur.startedAt, cur.finishedAt)}${C.reset}`,
      );
      if (cur.lastActivity) {
        console.log(`${C.dim}最近活动: ${cur.lastActivity}${C.reset}`);
      }
    } catch {
      // ignore
    }
  } else {
    console.log(`${C.dim}等待 OpenCode 派发 DSH 任务...${C.reset}`);
  }
  console.log("");
}

function renderEvent(ev) {
  const t = `${C.gray}[${fmtTime(ev.ts)}]${C.reset}`;
  switch (ev.type) {
    case "job_start":
      console.log("");
      console.log(
        `${t} ${C.cyan}${C.bold}▶ TASK START${C.reset} ${C.white}${C.bold}${ev.title}${C.reset} ` +
          `${C.dim}(${ev.provider}/${ev.model}, job=${ev.jobId})${C.reset}`,
      );
      break;
    case "step":
      console.log(`${t} ${C.magenta}── Step ${ev.step}${C.reset}`);
      break;
    case "reasoning":
      console.log(`${t} ${C.gray}[THINK] ${ev.text}${C.reset}`);
      break;
    case "tool_call":
      console.log(
        `${t} ${C.yellow}${C.bold}[TOOL]${C.reset} ${C.yellow}${ev.name}${C.reset} ${C.white}${ev.summary}${C.reset}`,
      );
      break;
    case "tool_result": {
      const tag = ev.isError ? `${C.red}[ERR]${C.reset}` : `${C.green}[OK]${C.reset}`;
      const preview = ev.preview ? ` ${C.dim}${ev.preview}${C.reset}` : "";
      console.log(`${t}   ${tag} ${C.dim}(${ev.name})${C.reset}${preview}`);
      break;
    }
    case "assistant_text":
      console.log(`${t} ${C.white}[DSH] ${ev.text.replace(/\r?\n/g, "\n          ")}${C.reset}`);
      break;
    case "stderr":
      console.log(`${t} ${C.red}[STDERR] ${ev.text}${C.reset}`);
      break;
    case "job_end": {
      const ok = ev.status === "completed";
      const badge = ok
        ? `${C.green}${C.bold}✔ TASK COMPLETED${C.reset}`
        : `${C.red}${C.bold}✖ TASK ${String(ev.status).toUpperCase()}${C.reset}`;
      console.log("");
      console.log(
        `${t} ${badge} ${C.white}${ev.title}${C.reset} ` +
          `${C.dim}(duration=${ev.durationSec ?? "?"}s, steps=${ev.steps ?? "?"}, tools=${ev.toolCalls ?? "?"})${C.reset}`,
      );
      if (ev.error) console.log(`          ${C.red}error: ${ev.error}${C.reset}`);
      if (ev.resultFile) console.log(`          ${C.dim}result: ${ev.resultFile}${C.reset}`);
      console.log("");
      break;
    }
    default:
      console.log(`${t} ${C.dim}[${ev.type}] ${JSON.stringify(ev).slice(0, 180)}${C.reset}`);
  }
}

const showAll = process.argv.includes("--all");
let offset = 0;
let currentJobId = null;

printBanner();

if (existsSync(EVENTS_FILE)) {
  const raw = readFileSync(EVENTS_FILE, "utf8");
  offset = Buffer.byteLength(raw, "utf8");
  const lines = raw.split(/\r?\n/).filter((l) => l.trim());
  let toReplay = lines;
  if (!showAll) {
    // Replay from the latest job_start event
    let lastStart = 0;
    for (let i = lines.length - 1; i >= 0; i--) {
      if (lines[i].includes('"type":"job_start"')) {
        lastStart = i;
        break;
      }
    }
    toReplay = lines.slice(lastStart);
  }
  for (const line of toReplay) {
    try {
      const ev = JSON.parse(line);
      if (ev.jobId) currentJobId = ev.jobId;
      renderEvent(ev);
    } catch {
      // ignore
    }
  }
}

// Poll for new events smoothly (200ms) + show periodic heartbeat if quiet > 30s
let lastEventTime = Date.now();
setInterval(() => {
  if (!existsSync(EVENTS_FILE)) return;
  let size;
  try {
    size = statSync(EVENTS_FILE).size;
  } catch {
    return;
  }
  if (size < offset) {
    // File was truncated/rotated
    offset = 0;
  }
  if (size > offset) {
    const buf = readFileSync(EVENTS_FILE);
    const chunk = buf.subarray(offset, size).toString("utf8");
    offset = size;
    for (const line of chunk.split(/\r?\n/)) {
      if (!line.trim()) continue;
      try {
        const ev = JSON.parse(line);
        if (ev.jobId) currentJobId = ev.jobId;
        renderEvent(ev);
        lastEventTime = Date.now();
      } catch {
        // partial line; wait next tick
      }
    }
  } else if (Date.now() - lastEventTime > 30000 && existsSync(CURRENT_FILE)) {
    try {
      const cur = JSON.parse(readFileSync(CURRENT_FILE, "utf8"));
      if (cur.status === "running") {
        const now = fmtTime(new Date().toISOString());
        console.log(
          `${C.gray}[${now}] ... 运行中 (${cur.title}, elapsed=${fmtElapsed(cur.startedAt)}, steps=${cur.step}, tools=${cur.toolCalls}, last="${cur.lastActivity}")${C.reset}`,
        );
        lastEventTime = Date.now();
      }
    } catch {
      // ignore
    }
  }
}, 200);
