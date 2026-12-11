# dsh-mcp

Local zero-dependency MCP (Model Context Protocol) stdio server wrapping the local `@deepseek-ai/dsh` (DeepSeek Harness) CLI for OpenCode.

## Exposed Tools

| Tool | Underlying `dsh` Mode | Purpose |
| --- | --- | --- |
| `run_task` | `dsh --profile headless "<task>"` | Run a one-shot task using your configured default model and tools in `~/.dsh`. |
| `chat` | `dsh --profile sdk` (JSON-RPC stdio) | Multi-turn persistent conversation with session continuity via `session_id`. |
| `close_session` | `shutdown` on active SDK runtime | Gracefully stop one or all persistent `dsh --profile sdk` runtimes. |
| `cli` | `dsh <args...>` | Run non-interactive CLI subcommands (`--version`, `--dump-config`, `--help`, `plugin ...`). |

## Configuration

Registered project-locally in `opencode.jsonc` under `mcp.servers.dsh`.

Optional environment variables:
- `DSH_BIN_JS`: Explicit path to `@deepseek-ai/dsh/lib/bin.js` if auto-detection does not find your global install.
- `DSH_NO_COMPAT_PATCH`: Set to `1` to skip automatically applying `tools/dsh-mcp/compat.patch.yml` (which disables desktop-only plugins such as `tool-cordis` on CLI profiles without touching `~/.dsh/cordis.patch.yml`).
