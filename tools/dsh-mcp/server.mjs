#!/usr/bin/env node
/**
 * Local MCP (Model Context Protocol) stdio server wrapping the local
 * `@deepseek-ai/dsh` (DeepSeek Harness) CLI.
 *
 * Zero external dependencies — speaks JSON-RPC 2.0 over newline-delimited stdio.
 * Diagnostics are written exclusively to stderr so stdout stays protocol-pure.
 */

import { spawn, execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { existsSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";

const __dirname = dirname(fileURLToPath(import.meta.url));
const COMPAT_PATCH_PATH = join(__dirname, "compat.patch.yml");

function getDefaultPatchArgs() {
  if (process.env.DSH_NO_COMPAT_PATCH === "1") return [];
  if (!existsSync(COMPAT_PATCH_PATH)) return [];
  return ["--patch", COMPAT_PATCH_PATH];
}

const SERVER_INFO = {
  name: "dsh-mcp",
  version: "1.0.0",
};

const SUPPORTED_PROTOCOL_VERSIONS = new Set([
  "2025-11-25",
  "2025-06-18",
  "2025-03-26",
  "2024-11-05",
]);

const SERVER_INSTRUCTIONS = [
  "This MCP server wraps the user's local DeepSeek Harness (`dsh`) CLI.",
  "- Use `run_task` for one-shot tasks (`dsh --profile headless`) using the user's default configured model and tools.",
  "- Use `chat` for multi-turn persistent sessions (`dsh --profile sdk`) that retain context across turns via `session_id`.",
  "- Use `close_session` to cleanly shut down active `chat` SDK runtimes when done.",
  "- Use `cli` for non-interactive `dsh` commands such as `--version`, `--dump-config`, `--help`, or `plugin` management.",
].join("\n");

// ---------------------------------------------------------------------------
// dsh binary resolution
// ---------------------------------------------------------------------------

let cachedDshLaunch = null;

function resolveDshLaunch() {
  if (cachedDshLaunch) return cachedDshLaunch;

  const envBin = process.env.DSH_BIN_JS;
  if (envBin && existsSync(envBin)) {
    cachedDshLaunch = { command: process.execPath, prefixArgs: [envBin] };
    return cachedDshLaunch;
  }

  if (process.platform === "win32") {
    const candidates = [];
    if (process.env.APPDATA) {
      candidates.push(
        join(process.env.APPDATA, "npm", "node_modules", "@deepseek-ai", "dsh", "lib", "bin.js"),
      );
    }
    try {
      const whereOut = execFileSync("where.exe", ["dsh.cmd"], {
        encoding: "utf8",
        stdio: ["ignore", "pipe", "ignore"],
      });
      for (const line of whereOut.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (!trimmed) continue;
        candidates.push(
          join(dirname(trimmed), "node_modules", "@deepseek-ai", "dsh", "lib", "bin.js"),
        );
      }
    } catch {
      // Ignore if where.exe fails
    }

    for (const candidate of candidates) {
      if (existsSync(candidate)) {
        cachedDshLaunch = { command: process.execPath, prefixArgs: [candidate] };
        return cachedDshLaunch;
      }
    }
  }

  cachedDshLaunch = { command: "dsh", prefixArgs: [] };
  return cachedDshLaunch;
}

function spawnDsh(args, options = {}) {
  const { command, prefixArgs } = resolveDshLaunch();
  return spawn(command, [...prefixArgs, ...args], {
    cwd: options.cwd ? resolve(options.cwd) : process.cwd(),
    env: { ...process.env, ...(options.env || {}) },
    stdio: options.stdio || ["ignore", "pipe", "pipe"],
    shell: false,
    windowsHide: true,
  });
}

function runDshProcess(args, { cwd, timeoutMs = 300000 } = {}) {
  return new Promise((resolvePromise, rejectPromise) => {
    const child = spawnDsh(args, { cwd });
    let stdout = "";
    let stderr = "";
    let timedOut = false;

    child.stdout.setEncoding("utf8");
    child.stderr.setEncoding("utf8");
    child.stdout.on("data", (chunk) => {
      stdout += chunk;
    });
    child.stderr.on("data", (chunk) => {
      stderr += chunk;
    });

    const timer =
      timeoutMs > 0
        ? setTimeout(() => {
            timedOut = true;
            child.kill("SIGTERM");
            setTimeout(() => {
              if (!child.killed) child.kill("SIGKILL");
            }, 3000).unref();
          }, timeoutMs)
        : null;

    child.on("error", (err) => {
      if (timer) clearTimeout(timer);
      rejectPromise(err);
    });

    child.on("close", (code, signal) => {
      if (timer) clearTimeout(timer);
      resolvePromise({
        exitCode: code,
        signal,
        timedOut,
        stdout,
        stderr,
      });
    });
  });
}

// ---------------------------------------------------------------------------
// Default provider/model detection (for `chat` / SDK profile)
// ---------------------------------------------------------------------------

let cachedDefaultModel = null;

async function detectDefaultModel(cwd) {
  if (cachedDefaultModel) return cachedDefaultModel;
  try {
    const res = await runDshProcess(["--profile", "headless", "--dump-config"], {
      cwd,
      timeoutMs: 15000,
    });
    const text = res.stdout;
    // Look for agent-default-model block first
    const blockMatch = text.match(
      /agent-default-model[\s\S]{0,400}?provider:\s*([^\s\r\n#]+)[\s\S]{0,120}?model:\s*([^\s\r\n#]+)/,
    );
    if (blockMatch) {
      cachedDefaultModel = {
        provider: blockMatch[1].replace(/^['"]|['"]$/g, ""),
        model: blockMatch[2].replace(/^['"]|['"]$/g, ""),
      };
      return cachedDefaultModel;
    }
    // Fallback: first provider/model pair in config
    const pairMatch = text.match(/provider:\s*([^\s\r\n#]+)\r?\n\s+model:\s*([^\s\r\n#]+)/);
    if (pairMatch) {
      cachedDefaultModel = {
        provider: pairMatch[1].replace(/^['"]|['"]$/g, ""),
        model: pairMatch[2].replace(/^['"]|['"]$/g, ""),
      };
      return cachedDefaultModel;
    }
  } catch {
    // Fall through to default
  }
  cachedDefaultModel = {
    provider: "deepseek-official",
    model: "deepseek-official",
  };
  return cachedDefaultModel;
}

// ---------------------------------------------------------------------------
// Persistent SDK runtime manager (`dsh --profile sdk`)
// ---------------------------------------------------------------------------

class DshSdkRuntime {
  constructor(config) {
    this.config = config;
    this.child = null;
    this.rl = null;
    this.nextId = 1;
    this.pending = new Map();
    this.notificationListeners = new Set();
    this.stderrLines = [];
    this.closed = false;
    this.initPromise = null;
  }

  start() {
    if (this.initPromise) return this.initPromise;
    this.initPromise = this._boot();
    return this.initPromise;
  }

  async _boot() {
    const child = spawnDsh(["--profile", "sdk", ...getDefaultPatchArgs()], {
      cwd: this.config.cwd,
      stdio: ["pipe", "pipe", "pipe"],
    });
    this.child = child;

    child.stderr.setEncoding("utf8");
    child.stderr.on("data", (chunk) => {
      for (const line of chunk.split(/\r?\n/)) {
        if (line) {
          this.stderrLines.push(line);
          if (this.stderrLines.length > 200) this.stderrLines.shift();
        }
      }
    });

    this.rl = createInterface({ input: child.stdout, crlfDelay: Infinity });
    this.rl.on("line", (line) => {
      if (!line.trim()) return;
      let msg;
      try {
        msg = JSON.parse(line);
      } catch {
        return;
      }
      if (msg.id !== undefined && msg.method === undefined) {
        const entry = this.pending.get(msg.id);
        if (!entry) return;
        this.pending.delete(msg.id);
        if (msg.error) {
          entry.reject(new Error(`dsh sdk error (${msg.error.code}): ${msg.error.message}`));
        } else {
          entry.resolve(msg.result);
        }
      } else if (msg.method !== undefined && msg.id === undefined) {
        for (const fn of this.notificationListeners) {
          try {
            fn(msg.method, msg.params);
          } catch {
            // Ignore listener errors
          }
        }
      }
    });

    child.on("close", (code, signal) => {
      this.closed = true;
      const err = new Error(
        `dsh sdk process exited unexpectedly (code=${code}, signal=${signal})` +
          (this.stderrLines.length ? `\nstderr:\n${this.stderrLines.slice(-15).join("\n")}` : ""),
      );
      for (const [, entry] of this.pending) {
        entry.reject(err);
      }
      this.pending.clear();
      for (const fn of this.notificationListeners) {
        try {
          fn("__exit__", { code, signal, error: err });
        } catch {
          // Ignore
        }
      }
    });

    const initParams = {
      cwd: this.config.cwd,
      provider: this.config.provider,
      model: this.config.model,
    };
    if (this.config.reasoningEffort) initParams.reasoningEffort = this.config.reasoningEffort;
    if (this.config.maxTokens !== undefined) initParams.maxTokens = this.config.maxTokens;

    await this.request("initialize", initParams, 30000);
    return this;
  }

  request(method, params, timeoutMs = 30000) {
    if (this.closed || !this.child || !this.child.stdin.writable) {
      return Promise.reject(new Error("dsh sdk runtime is closed"));
    }
    const id = this.nextId++;
    const payload = JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n";

    return new Promise((resolvePromise, rejectPromise) => {
      const timer =
        timeoutMs > 0
          ? setTimeout(() => {
              this.pending.delete(id);
              rejectPromise(new Error(`dsh sdk request "${method}" timed out after ${timeoutMs}ms`));
            }, timeoutMs)
          : null;

      this.pending.set(id, {
        resolve: (val) => {
          if (timer) clearTimeout(timer);
          resolvePromise(val);
        },
        reject: (err) => {
          if (timer) clearTimeout(timer);
          rejectPromise(err);
        },
      });

      this.child.stdin.write(payload, "utf8", (err) => {
        if (err) {
          if (timer) clearTimeout(timer);
          this.pending.delete(id);
          rejectPromise(err);
        }
      });
    });
  }

  async sendPrompt(sessionId, text, { timeoutMs = 300000 } = {}) {
    await this.start();
    if (this.closed) {
      throw new Error("dsh sdk runtime is closed");
    }

    const events = [];
    let sawRunning = false;
    let sawTurnEnd = false;
    let turnEndReason = null;
    let settled = false;

    return new Promise((resolvePromise, rejectPromise) => {
      let timer = null;

      const finish = (err) => {
        if (settled) return;
        settled = true;
        if (timer) clearTimeout(timer);
        this.notificationListeners.delete(listener);
        if (err) {
          rejectPromise(err);
          return;
        }
        resolvePromise({ events, turnEndReason });
      };

      const listener = (method, params) => {
        if (method === "__exit__") {
          finish(params.error || new Error("dsh sdk runtime exited during turn"));
          return;
        }
        if (method === "session.event" && params?.sessionId === sessionId) {
          const ev = params.event;
          events.push(ev);
          if (ev?.type === "turn/end") {
            sawTurnEnd = true;
            turnEndReason = ev.data?.reason ?? null;
          }
          return;
        }
        if (method === "session.status" && params?.sessionId === sessionId) {
          if (params.status === "running") {
            sawRunning = true;
          } else if (params.status === "idle" && (sawRunning || sawTurnEnd)) {
            finish(null);
          }
        }
      };

      this.notificationListeners.add(listener);

      if (timeoutMs > 0) {
        timer = setTimeout(() => {
          finish(new Error(`dsh sdk turn timed out after ${timeoutMs}ms`));
        }, timeoutMs);
      }

      this.request(
        "session/prompt",
        {
          sessionId,
          contentBlocks: [{ type: "text", text }],
        },
        30000,
      ).catch((err) => {
        finish(err);
      });
    });
  }

  async shutdown() {
    if (this.closed) return;
    this.closed = true;
    try {
      await this.request("shutdown", undefined, 5000);
    } catch {
      // Force kill below if graceful shutdown fails
    }
    if (this.child && !this.child.killed) {
      try {
        this.child.stdin.end();
      } catch {
        // Ignore
      }
      this.child.kill("SIGTERM");
    }
  }
}

const sdkRuntimes = new Map(); // runtimeKey -> DshSdkRuntime
const sessionToRuntimeKey = new Map(); // sessionId -> runtimeKey
const sessionLocks = new Map(); // sessionId -> Promise

function runtimeKeyOf(cfg) {
  return JSON.stringify([
    cfg.cwd,
    cfg.provider,
    cfg.model,
    cfg.reasoningEffort ?? null,
    cfg.maxTokens ?? null,
  ]);
}

async function getOrStartRuntime(cfg) {
  const key = runtimeKeyOf(cfg);
  let rt = sdkRuntimes.get(key);
  if (!rt || rt.closed) {
    rt = new DshSdkRuntime(cfg);
    sdkRuntimes.set(key, rt);
  }
  await rt.start();
  return { key, runtime: rt };
}

function summarizeSdkTurn(events, { includeReasoning = false, includeToolEvents = false } = {}) {
  let finalReply = "";
  const reasoningParts = [];
  const toolSummary = [];

  for (const ev of events) {
    if (!ev || typeof ev !== "object") continue;
    if (ev.type === "assistant/message") {
      const blocks = ev.data?.message?.content;
      if (!Array.isArray(blocks)) continue;
      const textBlocks = [];
      for (const b of blocks) {
        if (!b || typeof b !== "object") continue;
        if (b.type === "text" && typeof b.text === "string") {
          textBlocks.push(b.text);
        } else if (
          (b.type === "thinking" || b.type === "reasoning") &&
          typeof (b.text ?? b.thinking) === "string"
        ) {
          reasoningParts.push(b.text ?? b.thinking);
        } else if (b.type === "tool-call" || b.type === "tool_use") {
          toolSummary.push(`tool_call: ${b.name ?? b.toolName ?? "unknown"}`);
        }
      }
      const joined = textBlocks.join("");
      if (joined !== "") finalReply = joined;
    } else if (ev.type === "tool/call" || ev.type === "tool/result") {
      if (includeToolEvents) {
        const toolName = ev.data?.name ?? ev.data?.toolName ?? "";
        toolSummary.push(`${ev.type}${toolName ? `: ${toolName}` : ""}`);
      }
    }
  }

  return {
    finalReply,
    reasoning: includeReasoning ? reasoningParts.join("\n") : "",
    toolEvents: includeToolEvents ? toolSummary : [],
  };
}

// ---------------------------------------------------------------------------
// MCP Tool definitions & handlers
// ---------------------------------------------------------------------------

const TOOLS = [
  {
    name: "run_task",
    description:
      "Run a one-shot task with the local DeepSeek Harness CLI (`dsh --profile headless`). Automatically uses the user's configured default model, credentials, and tools in ~/.dsh.",
    inputSchema: {
      type: "object",
      properties: {
        task: {
          type: "string",
          description: "The task or prompt text to send to DeepSeek Harness.",
        },
        cwd: {
          type: "string",
          description: "Working directory for dsh (defaults to the current workspace directory).",
        },
        profile: {
          type: "string",
          description: 'dsh profile to boot (defaults to "headless").',
        },
        patches: {
          type: "array",
          items: { type: "string" },
          description: "Optional extra --patch <path> overlay files to apply.",
        },
        include_reasoning: {
          type: "boolean",
          description: "Whether to include streamed reasoning / stderr output alongside the final answer (default: false).",
        },
        timeout_ms: {
          type: "integer",
          minimum: 1000,
          maximum: 3600000,
          description: "Execution timeout in milliseconds (default: 300000).",
        },
      },
      required: ["task"],
      additionalProperties: false,
    },
  },
  {
    name: "chat",
    description:
      "Send a message to a persistent multi-turn DeepSeek Harness session backed by `dsh --profile sdk`. Pass `session_id` returned by a previous call to continue the same conversation, or omit it to start a new session.",
    inputSchema: {
      type: "object",
      properties: {
        message: {
          type: "string",
          description: "The user prompt/message to send in this turn.",
        },
        session_id: {
          type: "string",
          description: "Existing session ID to continue. Omit to start a new session.",
        },
        cwd: {
          type: "string",
          description: "Working directory for the session (defaults to the current workspace directory).",
        },
        provider: {
          type: "string",
          description: "Optional model provider override (auto-detected from dsh config if omitted).",
        },
        model: {
          type: "string",
          description: "Optional model name override (auto-detected from dsh config if omitted).",
        },
        reasoning_effort: {
          type: "string",
          description: "Optional adapter-specific reasoning effort identifier.",
        },
        max_tokens: {
          type: "integer",
          minimum: 1,
          description: "Optional max output tokens cap per model call.",
        },
        include_reasoning: {
          type: "boolean",
          description: "Include reasoning blocks produced during the turn (default: false).",
        },
        include_tool_events: {
          type: "boolean",
          description: "Include a brief summary of tool calls made by dsh during the turn (default: false).",
        },
        timeout_ms: {
          type: "integer",
          minimum: 1000,
          maximum: 3600000,
          description: "Turn timeout in milliseconds (default: 300000).",
        },
      },
      required: ["message"],
      additionalProperties: false,
    },
  },
  {
    name: "close_session",
    description:
      "Gracefully shut down a persistent `dsh --profile sdk` runtime created by `chat`. Provide `session_id` to close its runtime, or omit it to shut down all active SDK runtimes.",
    inputSchema: {
      type: "object",
      properties: {
        session_id: {
          type: "string",
          description: "Optional session ID whose runtime should be shut down. Omit to close all.",
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: "cli",
    description:
      "Run a non-interactive `dsh` CLI command (for example `[\"--version\"]`, `[\"--profile\", \"headless\", \"--dump-config\"]`, `[\"--help\"]`, or `[\"plugin\", \"--profile\", \"headless\", \"list\"]`).",
    inputSchema: {
      type: "object",
      properties: {
        args: {
          type: "array",
          items: { type: "string" },
          description: "Arguments passed directly to `dsh` (no shell interpolation).",
        },
        cwd: {
          type: "string",
          description: "Working directory for the command (defaults to the current workspace directory).",
        },
        timeout_ms: {
          type: "integer",
          minimum: 1000,
          maximum: 600000,
          description: "Execution timeout in milliseconds (default: 60000).",
        },
      },
      required: ["args"],
      additionalProperties: false,
    },
  },
];

async function handleRunTask(args) {
  const task = typeof args?.task === "string" ? args.task : "";
  if (!task.trim()) {
    return {
      isError: true,
      content: [{ type: "text", text: "Error: `task` must be a non-empty string." }],
    };
  }

  const profile = typeof args.profile === "string" && args.profile.trim() ? args.profile.trim() : "headless";
  const cwd = typeof args.cwd === "string" && args.cwd.trim() ? resolve(args.cwd) : process.cwd();
  const timeoutMs = Number.isInteger(args.timeout_ms) ? args.timeout_ms : 300000;
  const includeReasoning = args.include_reasoning === true;

  const cliArgs = ["--profile", profile, ...getDefaultPatchArgs()];
  if (Array.isArray(args.patches)) {
    for (const p of args.patches) {
      if (typeof p === "string" && p.trim()) {
        cliArgs.push("--patch", p.trim());
      }
    }
  }
  cliArgs.push(task);

  const res = await runDshProcess(cliArgs, { cwd, timeoutMs });
  const stdout = res.stdout.trim();
  const stderr = res.stderr.trim();

  if (res.timedOut) {
    const parts = [`dsh timed out after ${timeoutMs}ms.`];
    if (stdout) parts.push(`Partial stdout:\n${stdout}`);
    if (stderr) parts.push(`Stderr:\n${stderr}`);
    return {
      isError: true,
      content: [{ type: "text", text: parts.join("\n\n") }],
    };
  }

  if (res.exitCode !== 0) {
    const parts = [`dsh exited with code ${res.exitCode}${res.signal ? ` (signal ${res.signal})` : ""}.`];
    if (stdout) parts.push(`Stdout:\n${stdout}`);
    if (stderr) parts.push(`Stderr:\n${stderr}`);
    return {
      isError: true,
      content: [{ type: "text", text: parts.join("\n\n") }],
    };
  }

  const sections = [];
  if (includeReasoning && stderr) {
    sections.push(`[stderr / reasoning]\n${stderr}`);
  }
  sections.push(stdout || "(dsh completed with empty stdout)");

  return {
    content: [{ type: "text", text: sections.join("\n\n") }],
  };
}

async function handleChat(args) {
  const message = typeof args?.message === "string" ? args.message : "";
  if (!message.trim()) {
    return {
      isError: true,
      content: [{ type: "text", text: "Error: `message` must be a non-empty string." }],
    };
  }

  const cwd = typeof args.cwd === "string" && args.cwd.trim() ? resolve(args.cwd) : process.cwd();
  const timeoutMs = Number.isInteger(args.timeout_ms) ? args.timeout_ms : 300000;
  const includeReasoning = args.include_reasoning === true;
  const includeToolEvents = args.include_tool_events === true;

  let sessionId = typeof args.session_id === "string" && args.session_id.trim() ? args.session_id.trim() : null;
  let runtime;

  if (sessionId && sessionToRuntimeKey.has(sessionId)) {
    const existingKey = sessionToRuntimeKey.get(sessionId);
    const existingRt = sdkRuntimes.get(existingKey);
    if (existingRt && !existingRt.closed) {
      runtime = existingRt;
    }
  }

  if (!runtime) {
    const defaults = await detectDefaultModel(cwd);
    const cfg = {
      cwd,
      provider: typeof args.provider === "string" && args.provider.trim() ? args.provider.trim() : defaults.provider,
      model: typeof args.model === "string" && args.model.trim() ? args.model.trim() : defaults.model,
      reasoningEffort:
        typeof args.reasoning_effort === "string" && args.reasoning_effort.trim()
          ? args.reasoning_effort.trim()
          : undefined,
      maxTokens: Number.isInteger(args.max_tokens) ? args.max_tokens : undefined,
    };
    const started = await getOrStartRuntime(cfg);
    runtime = started.runtime;
    if (!sessionId) {
      sessionId = `session-${randomUUID()}`;
    }
    sessionToRuntimeKey.set(sessionId, started.key);
  }

  // Serialize turns on the same sessionId
  const prevLock = sessionLocks.get(sessionId) || Promise.resolve();
  let releaseLock;
  const nextLock = new Promise((r) => {
    releaseLock = r;
  });
  sessionLocks.set(sessionId, prevLock.then(() => nextLock));

  await prevLock;
  try {
    const { events, turnEndReason } = await runtime.sendPrompt(sessionId, message, { timeoutMs });
    const summary = summarizeSdkTurn(events, { includeReasoning, includeToolEvents });

    const isError = turnEndReason?.kind === "error" || turnEndReason?.kind === "aborted";
    const lines = [
      `session_id: ${sessionId}`,
      `provider/model: ${runtime.config.provider}/${runtime.config.model}`,
    ];
    if (turnEndReason?.kind) {
      lines.push(`status: ${turnEndReason.kind}`);
    }
    if (isError && turnEndReason?.error) {
      lines.push(`error: ${turnEndReason.error.code ?? ""} ${turnEndReason.error.message ?? ""}`.trim());
    }
    if (includeToolEvents && summary.toolEvents.length > 0) {
      lines.push(`\n[tool_events]\n${summary.toolEvents.join("\n")}`);
    }
    if (includeReasoning && summary.reasoning) {
      lines.push(`\n[reasoning]\n${summary.reasoning}`);
    }
    lines.push(`\n${summary.finalReply || "(no assistant text produced)"}`);

    return {
      isError,
      content: [{ type: "text", text: lines.join("\n") }],
    };
  } finally {
    releaseLock();
  }
}

async function handleCloseSession(args) {
  const sessionId = typeof args?.session_id === "string" && args.session_id.trim() ? args.session_id.trim() : null;

  if (sessionId) {
    const key = sessionToRuntimeKey.get(sessionId);
    if (!key) {
      return {
        content: [{ type: "text", text: `No active runtime found for session_id: ${sessionId}` }],
      };
    }
    const rt = sdkRuntimes.get(key);
    if (rt) {
      await rt.shutdown();
      sdkRuntimes.delete(key);
    }
    for (const [sid, k] of sessionToRuntimeKey.entries()) {
      if (k === key) sessionToRuntimeKey.delete(sid);
    }
    return {
      content: [{ type: "text", text: `Shut down dsh SDK runtime for session_id: ${sessionId}` }],
    };
  }

  const count = sdkRuntimes.size;
  await Promise.allSettled([...sdkRuntimes.values()].map((rt) => rt.shutdown()));
  sdkRuntimes.clear();
  sessionToRuntimeKey.clear();
  return {
    content: [{ type: "text", text: `Shut down ${count} active dsh SDK runtime(s).` }],
  };
}

async function handleCli(args) {
  if (!Array.isArray(args?.args) || !args.args.every((a) => typeof a === "string")) {
    return {
      isError: true,
      content: [{ type: "text", text: "Error: `args` must be an array of strings." }],
    };
  }
  const cwd = typeof args.cwd === "string" && args.cwd.trim() ? resolve(args.cwd) : process.cwd();
  const timeoutMs = Number.isInteger(args.timeout_ms) ? args.timeout_ms : 60000;

  const res = await runDshProcess(args.args, { cwd, timeoutMs });
  const sections = [];
  if (res.timedOut) {
    sections.push(`Timed out after ${timeoutMs}ms.`);
  }
  sections.push(`exit_code: ${res.exitCode ?? "null"}${res.signal ? ` (signal: ${res.signal})` : ""}`);
  if (res.stdout.trim()) sections.push(`[stdout]\n${res.stdout.trimEnd()}`);
  if (res.stderr.trim()) sections.push(`[stderr]\n${res.stderr.trimEnd()}`);

  return {
    isError: res.timedOut || res.exitCode !== 0,
    content: [{ type: "text", text: sections.join("\n\n") }],
  };
}

// ---------------------------------------------------------------------------
// JSON-RPC 2.0 MCP stdio server loop
// ---------------------------------------------------------------------------

function sendMessage(msg) {
  process.stdout.write(JSON.stringify(msg) + "\n");
}

function sendResult(id, result) {
  sendMessage({ jsonrpc: "2.0", id, result });
}

function sendError(id, code, message, data) {
  const error = { code, message };
  if (data !== undefined) error.data = data;
  sendMessage({ jsonrpc: "2.0", id, error });
}

async function handleRequest(msg) {
  const { id, method, params } = msg;

  // Notifications have no id and must not receive a response
  if (id === undefined || id === null) {
    return;
  }

  try {
    switch (method) {
      case "initialize": {
        const clientVersion = params?.protocolVersion;
        const protocolVersion = SUPPORTED_PROTOCOL_VERSIONS.has(clientVersion)
          ? clientVersion
          : "2025-11-25";
        sendResult(id, {
          protocolVersion,
          capabilities: {
            tools: {},
          },
          serverInfo: SERVER_INFO,
          instructions: SERVER_INSTRUCTIONS,
        });
        return;
      }

      case "ping": {
        sendResult(id, {});
        return;
      }

      case "tools/list": {
        sendResult(id, { tools: TOOLS });
        return;
      }

      case "tools/call": {
        const toolName = params?.name;
        const toolArgs = params?.arguments ?? {};
        let result;
        switch (toolName) {
          case "run_task":
            result = await handleRunTask(toolArgs);
            break;
          case "chat":
            result = await handleChat(toolArgs);
            break;
          case "close_session":
            result = await handleCloseSession(toolArgs);
            break;
          case "cli":
            result = await handleCli(toolArgs);
            break;
          default:
            sendError(id, -32602, `Unknown tool: ${String(toolName)}`);
            return;
        }
        sendResult(id, result);
        return;
      }

      default: {
        sendError(id, -32601, `Method not found: ${String(method)}`);
        return;
      }
    }
  } catch (err) {
    sendError(id, -32603, err instanceof Error ? err.message : String(err));
  }
}

const stdinRl = createInterface({ input: process.stdin, crlfDelay: Infinity });
stdinRl.on("line", (line) => {
  if (!line.trim()) return;
  let msg;
  try {
    msg = JSON.parse(line);
  } catch (err) {
    process.stderr.write(`dsh-mcp: invalid JSON frame ignored: ${err.message}\n`);
    return;
  }
  handleRequest(msg).catch((err) => {
    process.stderr.write(`dsh-mcp: unhandled request error: ${err.stack || err.message}\n`);
  });
});

async function cleanupAndExit(code = 0) {
  await Promise.allSettled([...sdkRuntimes.values()].map((rt) => rt.shutdown()));
  sdkRuntimes.clear();
  sessionToRuntimeKey.clear();
  process.exit(code);
}

stdinRl.on("close", () => {
  cleanupAndExit(0);
});
process.on("SIGINT", () => {
  cleanupAndExit(0);
});
process.on("SIGTERM", () => {
  cleanupAndExit(0);
});
