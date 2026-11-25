# vLLM / OpenAI & Anthropic API Gateway

`mkpro` includes an embedded, dual-protocol **OpenAI / vLLM & Anthropic API Gateway** that exposes its 15-agent software engineering team—along with tool execution, session memory, and verification—behind standard LLM wire protocols. Connect **OpenAI Codex CLI**, **Claude Code**, **Cursor**, **Cline**, **Open WebUI**, or official **OpenAI / Anthropic SDKs** directly to `mkpro` as a drop-in model server, either on a dedicated standalone port (`11435`) or shared on the Web UI port (`8080`).

---

## 1. Architecture & Execution Modes

```mermaid
graph LR
    Clients["Clients<br/>Codex CLI • Claude Code • Cursor<br/>Cline • Open WebUI • Python SDKs"] --> Auth["ApiAuthCorsFilter<br/>Bearer / x-api-key • CORS • 16 MiB Cap"]
    Auth --> Adapters["Protocol Adapters<br/>OpenAiChat • OpenAiResponses<br/>AnthropicMessages • ModelsAndHealth"]
    Adapters --> Router["VirtualModelRouter<br/>mkpro-auto • mkpro-&lt;agent&gt; • Vendor Aliases<br/>:passthrough • Fast-Path Detection"]
    Router --> Exec["ApiTurnExecutor<br/>Semaphore (max 8) • TurnExecutionContext<br/>SessionBridge (Isolated LRU + 30m TTL)"]
    Exec -->|"COORDINATOR / SPECIALIST<br/>(Autonomous Mode)"| ADK["mkPro Multi-Agent Team<br/>Coordinator + 15 Specialists<br/>Server Tools &amp; ApprovalPolicy"]
    Exec -->|"HYBRID_PASSTHROUGH<br/>(:passthrough / X-MkPro-Mode)"| Yield["ClientYieldToolBridge<br/>Client JSON-Schema Proxy Tools<br/>+ Safe Read-Only mkPro Tools"]
    Exec -->|"FAST_UTILITY<br/>(Utility / X-MkPro-Fast-Path)"| Direct["Direct BaseLlm<br/>Single-Shot Fast Response"]
    Yield -->|"Yields tool_calls / function_call / tool_use"| Clients
```

### Execution Modes (`GatewayMode`)

| Mode | Activation | Behavior | Best For |
| :--- | :--- | :--- | :--- |
| **`AUTONOMOUS` (Default)** | Default (`mkpro-auto`, `mkpro-coder`, vendor aliases, or `X-MkPro-Mode: autonomous`) | **Autonomous Single-Model Mode**: `mkPro` owns the entire multi-agent orchestration loop—routing across the Coordinator and 15 specialists, invoking server-side tools (files, shell, git, search, SSH, computer/browser use), managing memory, and verifying results. Server-side tool invocations stream as reasoning deltas (`[Calling <tool>]`), and the client receives a single final assistant response. | Open WebUI, chat frontends, CI automation, and clients where `mkPro` should execute workspace tasks end-to-end. |
| **`HYBRID_PASSTHROUGH`** | Append `:passthrough` to model ID (e.g., `mkpro-auto:passthrough`, `mkpro-coder:passthrough`), set header `X-MkPro-Mode: passthrough`, or configure `--api-mode passthrough` | **Hybrid Tool Pass-Through Mode**: Converts client-declared JSON Schema tools into ADK `BaseTool` proxies via `ClientYieldToolBridge` alongside non-colliding read-only `mkPro` tools (`recall_memory`, `verify_fact`, `search_codebase`, `read_symbol_index`, `list_scripts`). When the model invokes a client tool, `mkPro` halts the loop cleanly and yields structured **`tool_calls`** (OpenAI Chat), **`function_call`** items (OpenAI Responses), or **`tool_use`** blocks (Anthropic Messages) back to the caller with protocol-matched IDs (`call_*` / `toolu_*`). | Agentic IDEs & CLIs (Codex CLI, Claude Code, Cline, Cursor) that need to execute local tools on the client side while leveraging `mkPro`'s routing and knowledge. |

### Session & Concurrency Isolation
- **Isolated API Sessions (`SessionBridge`)**: API turns run against a dedicated `InMemorySessionService` (`appName = "mkpro-api"`, bounded LRU of 256 sessions with 30-minute idle TTL) and a dedicated `SmartEventFilterPlugin`, never mutating or blocking interactive CLI / Web UI sessions.
- **Sticky Sessions & Fork Detection**: Multi-turn stateless clients are matched automatically via message prefix hashing (with automatic fork/rewind isolation), explicit `X-MkPro-Session-Id` headers, or OpenAI `previous_response_id` chains.
- **Per-Turn Context (`TurnExecutionContext`)**: Propagates approval policies, token rollups, modified file lists, and cancellation signals safely across RxJava worker threads and delegated sub-agents. Closing an SSE stream immediately cancels upstream execution.

---

## 2. Supported Endpoints

All `/v1/*` and `/tokenize` routes accept standard path normalization: trailing slashes and accidental duplicate `/v1/v1/` prefixes (for example, if a client sets `ANTHROPIC_BASE_URL=.../v1` and the SDK appends `/v1/messages`) are automatically normalized.

### OpenAI / vLLM Protocol

| Method | Endpoint | Auth | Streaming / Details |
| :--- | :--- | :--- | :--- |
| `GET` | `/v1/models` | Required* | Returns OpenAI/vLLM-compatible model list (`mkpro-auto`, `mkpro-auto:passthrough`, `mkpro-<agent>` for all loaded agents, and configured underlying provider models) with `max_model_len` (`128000`). |
| `GET` | `/v1/models/{id}` | Required* | Returns a single model object (supports virtual IDs, `:passthrough`, and vendor aliases) or OpenAI `404` (`model_not_found`). |
| `POST` | `/v1/chat/completions` | Required* | Sync JSON and SSE streaming (`stream: true`, `stream_options.include_usage: true`). Supports string and multimodal content (`text`, `image_url`, `input_audio`), `reasoning_content` deltas/field, `tool_calls` yield, `: keep-alive` SSE heartbeats, and rolled-up `usage`. |
| `POST` | `/v1/responses` | Required* | Native **OpenAI Responses API** for Codex CLI and Responses SDKs. Accepts string or structured `input` item arrays (`message`, `function_call`, `function_call_output`, `input_text`, `output_text`, `input_image`, `input_audio`), `instructions`, `tools`, and `previous_response_id` chaining (`ResponseStateStore`: 1,024-entry LRU, 30-minute TTL). Emits typed SSE events (`response.created`, `response.in_progress`, `response.output_item.added`, `response.reasoning_summary_text.delta/.done`, `response.content_part.added/.done`, `response.output_text.delta/.done`, `response.function_call_arguments.delta/.done`, `response.output_item.done`, `response.completed`, `response.failed`). |
| `GET` | `/v1/responses/{id}` | Required* | Retrieves a previously stored `/v1/responses` snapshot by ID (or OpenAI `404` if expired/unknown). |
| `GET` | `/health` | Open | Liveness & readiness probe. Returns HTTP `200` (`{"status":"ok","ready":true,"models":...,"active_turns":...,"max_concurrent_turns":...,"mode":...,"approval_policy":...}`) when the runner is ready, or HTTP `503` (`"status":"degraded","ready":false`) when uninitialized. |
| `POST` | `/tokenize` | Required* | Fast local BPE-like token estimator accepting `{"prompt": "..."}` or `{"messages": [...]}`. Returns `{"count": N, "max_model_len": 128000, "tokens": [...]}` with zero LLM calls. |

### Anthropic Protocol

| Method | Endpoint | Auth | Streaming / Details |
| :--- | :--- | :--- | :--- |
| `POST` | `/v1/messages` | Required* | Sync JSON and strict Anthropic SSE block state machine (`message_start`, `content_block_start`, `content_block_delta` with `thinking_delta`, `text_delta`, and `input_json_delta`, `content_block_stop`, `message_delta`, `message_stop`, `event: ping` heartbeats, and `error`). Supports `system`, `messages` (`text`, `image`, `thinking`, `tool_use`, `tool_result`), and `tools` (`input_schema`). |
| `POST` | `/v1/messages/count_tokens` | Required* | Fast zero-LLM-call local token estimator over `system`, `messages`, `tools`, and image tile budgets (`512–2048` tokens, default `1600`). Returns `{"input_tokens": N}`. |

*\*Authentication is enforced whenever an API key is configured (`--api-key` / `MKPRO_API_KEY`); when unconfigured on loopback (`127.0.0.1`), local clients connect without a key.*

---

## 3. Starting the Gateway

### Option A: Standalone Headless Daemon (`--headless --api`)
Run `mkpro` as a dedicated background OpenAI/vLLM & Anthropic server with no interactive terminal UI:

```bash
# Linux / macOS (default standalone port: 11435)
./mkpro.sh --headless --api 11435 --api-key=sk-mkpro-local --api-approval=auto_approve

# Windows
mkpro.bat --headless --api 11435 --api-key=sk-mkpro-local --api-approval=auto_approve

# Read-only code analysis server on default port 11435
./mkpro.sh --headless --api --api-approval=read_only
```

### Option B: Shared Web UI Port (`--web`)
When the Web UI is enabled, the API Gateway automatically mounts on the same HTTP server port (default `8080`) using Java virtual threads, coexisting cleanly with the Web UI and `/api/*` REST endpoints:

```bash
# Interactive CLI + Web UI + API Gateway on http://127.0.0.1:8080
./mkpro.sh --web 8080

# Headless Web UI + API Gateway
./mkpro.sh --headless --web 8080
```

- OpenAI / vLLM Base URL: `http://127.0.0.1:8080/v1`
- Anthropic Base URL: `http://127.0.0.1:8080` *(without `/v1`)*

### Option C: Interactive Slash Command (`/api-server`)
Toggle and reconfigure the API Gateway live from an active `mkpro` CLI session (`ApiServerCommand`):

```bash
# Show gateway status, base URLs, endpoints, mode, approval policy, active turns & sessions
/api-server
/api-server status

# Start standalone API gateway (default port 11435; alias: /api-server start [port])
/api-server on
/api-server on 11435

# Stop standalone API gateway (alias: /api-server stop)
/api-server off

# Switch default execution mode live (updates standalone & shared gateways)
/api-server mode autonomous
/api-server mode passthrough

# Switch approval policy live (updates standalone & shared gateways)
/api-server approval auto_approve
/api-server approval read_only
/api-server approval fail_fast
```

### CLI Flags, Environment Variables & JVM Properties

CLI flags support both space-separated (`--flag value`) and equals (`--flag=value`) syntax and override environment variables and JVM system properties (`ApiGatewayConfig`):

| CLI Flag | Environment Variable | JVM Property | Default | Description |
| :--- | :--- | :--- | :--- | :--- |
| `--api [port]` | — | — | `11435` | Enable standalone API Gateway (optional port argument). |
| `--api-port <port>` | `MKPRO_API_PORT` | `-Dmkpro.api.port` | `11435` *(standalone)* / `8080` *(shared)* | HTTP listen port. |
| `--api-host <host>` | `MKPRO_API_HOST` | `-Dmkpro.api.host` | `127.0.0.1` | Bind address (`127.0.0.1`, `localhost`, `0.0.0.0`, etc.). |
| `--api-key <key>` | `MKPRO_API_KEY` | `-Dmkpro.api.key` | *(unset)* | Shared secret required via `Authorization: Bearer` or `x-api-key`. |
| `--api-mode <mode>` | `MKPRO_API_MODE` | `-Dmkpro.api.mode` | `autonomous` | Default execution mode: `autonomous` (`auto`, `server`, `mkpro`) or `passthrough` (`hybrid`, `hybrid_passthrough`, `client`). |
| `--api-approval <policy>` | `MKPRO_API_APPROVAL` | `-Dmkpro.api.approval` | `auto_approve` | Tool/edit approval policy: `auto_approve`, `read_only`, or `fail_fast`. |
| — | `MKPRO_API_MAX_CONCURRENT_TURNS` | `-Dmkpro.api.maxConcurrentTurns` | `8` | Maximum concurrent active turns (overflow returns HTTP `429` + `Retry-After: 5`). |
| — | `MKPRO_API_STEP_TIMEOUT_SEC` | `-Dmkpro.api.stepTimeoutSec` | `120` | Per-step execution timeout in seconds. |
| — | `MKPRO_API_TURN_TIMEOUT_SEC` | `-Dmkpro.api.turnTimeoutSec` | `600` | End-to-end turn timeout in seconds. |
| — | `MKPRO_API_MAX_BODY_BYTES` | `-Dmkpro.api.maxBodyBytes` | `16777216` (16 MiB) | Maximum incoming JSON request payload size (returns HTTP `413` if exceeded). |
| — | `MKPRO_API_HEARTBEAT_SEC` | `-Dmkpro.api.heartbeatSec` | `15` | SSE keep-alive heartbeat interval in seconds (`: keep-alive` or Anthropic `event: ping`). |
| — | `MKPRO_API_REQUIRE_KEY_NON_LOOPBACK` | `-Dmkpro.api.requireKeyOnNonLoopback` | `false` | If `true`, refuses to start on non-loopback hosts unless an API key is configured. |

---

## 4. Virtual Models, Aliases & Fast-Path Routing

`VirtualModelRouter` dynamically maps incoming `model` names to execution targets:

### Virtual Models & Specialist Targeting

| Model ID / Pattern | Target | Description |
| :--- | :--- | :--- |
| `mkpro-auto` *(aliases: `mkpro`, `mkpro/coordinator`, `mkpro-coordinator`, `coordinator`, `default`)* | `COORDINATOR` | Full multi-agent `Coordinator` orchestrating all 15 specialists in Autonomous mode. |
| `mkpro-auto:passthrough` | `HYBRID_PASSTHROUGH` | `Coordinator` in Hybrid Client-Tool Pass-Through mode. |
| `mkpro-coder`, `mkpro-architect`, `mkpro-tester`, `mkpro-sysadmin`, `mkpro-security-auditor`, `mkpro-doc-writer`, `mkpro-ubuntu-ops`, `mkpro-git-agent`, `mkpro-database-admin`, `mkpro-dev-ops`, `mkpro-data-analyst`, ... | `SPECIALIST` | Direct dispatch to a specific specialist agent (`mkpro-<agent>` or `mkpro/<agent>`). Append `:passthrough` (e.g., `mkpro-coder:passthrough`) to run that specialist in Hybrid Pass-Through mode. |
| Configured provider model IDs (e.g., `google/gemma-4-31B-it-qat-w4a16-ct`, `gemini-2.5-pro`) | `COORDINATOR` | Underlying models from active `AgentConfig` entries are listed in `GET /v1/models` and routed through `mkPro`. |
| **Vendor / Codex / Claude Aliases**: `gpt-*`, `o1*`, `o3*`, `o4*`, `codex-*`, `claude-sonnet-*`, `claude-opus-*`, `claude-haiku-*`, `claude-3-*`, `claude-4-*`, `gemini-*` | `COORDINATOR` *(or `FAST_UTILITY`)* | Seamless drop-in compatibility for clients that send hardcoded OpenAI, Codex, Anthropic, or Gemini model identifiers. |

### Custom Request Headers

| Header | Values | Purpose |
| :--- | :--- | :--- |
| `X-MkPro-Session-Id` | Any session string (e.g., `workspace-42`) | Pins requests to an explicit isolated API session (`hdr-<sanitized>`), sending only delta messages across turns and resetting cleanly if history forks. |
| `X-MkPro-Mode` | `autonomous` \| `passthrough` | Overrides the default gateway mode and any `:passthrough` model suffix for the current request. |
| `X-MkPro-Fast-Path` | `true` \| `false` | `true` forces `FAST_UTILITY` single-shot `BaseLlm` execution (bypassing multi-agent orchestration); `false` disables automatic fast-path detection. |

### Automatic Fast-Path Routing (`FAST_UTILITY`)
To prevent background IDE/CLI helper calls (such as conversation title generation or topic classification) from triggering full multi-agent orchestration, `VirtualModelRouter` automatically routes requests directly to `BaseLlm` when no multimodal media is present and any of these rules match (unless overridden by `X-MkPro-Fast-Path: false`):
1. **Utility Prompt Detection**: System/user text matches title or classification markers (e.g., `"generate a concise title"`, `"is_new_topic"`, `"classify the following"`, `"output only json"`) with no tools or `max_tokens <= 256`.
2. **Short Bounded Non-Coding Prompts**: No tools, `max_tokens <= 128`, user prompt `<= 400` chars, and no coding task keywords (`refactor`, `implement`, `run tests`, `git diff`, etc.).
3. **Lightweight Haiku Calls**: Model starts with `claude-haiku-*`, no tools, `max_tokens <= 256`, user prompt `<= 300` chars, and non-coding.

---

## 5. Quickstart Client Recipes

All examples below assume the standalone gateway is running on `127.0.0.1:11435` (replace `11435` with `8080` if using the shared `--web` port).

### OpenAI Codex CLI
Add a custom provider profile to `~/.codex/config.toml` targeting `POST /v1/responses`:

```toml
model_provider = "mkpro"
model = "mkpro-auto:passthrough" # Use "mkpro-auto" for full server-side Autonomous mode

[model_providers.mkpro]
name = "mkPro API Gateway"
base_url = "http://127.0.0.1:11435/v1"
env_key = "MKPRO_API_KEY"
wire_api = "responses"
```

```bash
export MKPRO_API_KEY="sk-mkpro-local"   # Any non-empty placeholder if auth is disabled locally
codex "Inspect ApiGatewayServer.java and summarize all supported routes"
```

### Claude Code
Point Claude Code at the gateway root URL—**note that `ANTHROPIC_BASE_URL` should omit `/v1`** (because the Anthropic SDK appends `/v1/messages` automatically; however, if `/v1` is accidentally included, `mkpro` normalizes `/v1/v1/` safely):

```bash
export ANTHROPIC_BASE_URL="http://127.0.0.1:11435"
export ANTHROPIC_AUTH_TOKEN="sk-mkpro-local"   # Or ANTHROPIC_API_KEY="sk-mkpro-local"
export ANTHROPIC_MODEL="mkpro-auto:passthrough" # Or "mkpro-auto" for Autonomous mode

claude
```

### Python OpenAI SDK (Chat Completions & Responses API)
```python
from openai import OpenAI

client = OpenAI(
    base_url="http://127.0.0.1:11435/v1",
    api_key="sk-mkpro-local",
)

# 1. Streaming Chat Completions with reasoning_content & usage
stream = client.chat.completions.create(
    model="mkpro-coder",
    messages=[{"role": "user", "content": "Explain VirtualModelRouter routing priority."}],
    stream=True,
    stream_options={"include_usage": True},
    extra_headers={"X-MkPro-Session-Id": "demo-session-1"},
)
for chunk in stream:
    if chunk.choices and chunk.choices[0].delta.content:
        print(chunk.choices[0].delta.content, end="", flush=True)

# 2. Responses API with previous_response_id chaining
r1 = client.responses.create(
    model="mkpro-auto",
    input="List the files in src/main/java/com/mkpro/api.",
)
print(r1.output_text)

r2 = client.responses.create(
    model="mkpro-auto",
    previous_response_id=r1.id,
    input="Which class handles CORS and authentication?",
)
print(r2.output_text)
```

### Python Anthropic SDK
```python
import anthropic

client = anthropic.Anthropic(
    base_url="http://127.0.0.1:11435",  # Without /v1 (SDK appends /v1/messages)
    api_key="sk-mkpro-local",
)

# Fast local token estimation (zero LLM calls)
tokens = client.messages.count_tokens(
    model="mkpro-architect",
    messages=[{"role": "user", "content": "Review our API Gateway security boundaries."}],
)
print("Estimated input tokens:", tokens.input_tokens)

# Streaming Messages API (thinking_delta + text_delta)
with client.messages.stream(
    model="mkpro-architect",
    max_tokens=2048,
    messages=[{"role": "user", "content": "Review our API Gateway security boundaries."}],
) as stream:
    for text in stream.text_stream:
        print(text, end="", flush=True)
```

### Cursor, Cline & Open WebUI
- **Open WebUI**:
  - Add an **OpenAI-compatible** connection with Base URL `http://127.0.0.1:11435/v1` (or `http://host.docker.internal:11435/v1` from Docker when bound with `--api-host 0.0.0.0 --api-key=...`).
  - Select `mkpro-auto` (or any specialist like `mkpro-coder`, `mkpro-architect`) from the dynamically populated `/v1/models` dropdown.
- **Cursor**:
  - Go to **Settings → Models → OpenAI API Key**, enable **Override OpenAI Base URL**, and set `http://127.0.0.1:11435/v1`.
  - Add custom model `mkpro-auto` (Autonomous) or `mkpro-auto:passthrough` (if you want Cursor to execute its own workspace tool calls).
- **Cline**:
  - Select API Provider **OpenAI Compatible** (or **Anthropic** with Custom Base URL `http://127.0.0.1:11435`).
  - For OpenAI Compatible, set Base URL `http://127.0.0.1:11435/v1`, API Key `sk-mkpro-local`, and Model ID `mkpro-auto:passthrough` (recommended so Cline's own diff/terminal tools execute via pass-through) or `mkpro-auto`.

---

## 6. Security & Approval Policies

### Headless Tool & File-Edit Approval Policies (`ApprovalPolicy`)
Because API clients cannot answer interactive CLI or Web UI approval prompts, every API turn enforces a deterministic `ApprovalPolicy` bound to `TurnExecutionContext`:

| Policy | File Writes / Edits (`write_file`, `safe_write_file`, `replace_in_file`) | Image Crops & MCP Component Saves | Shell Execution (`run_shell` / `ShellTools`) | Recommended Use |
| :--- | :--- | :--- | :--- | :--- |
| **`auto_approve` (Default)** | Allowed (automatic backup via `Maker.backItUp`, symbol index invalidation, tracked per-turn) | Allowed | Allowed *(governed by standard shell allowlist)* | Trusted local developer workflows and autonomous coding daemons. |
| **`read_only`** | **Blocked** (`Blocked by API READ_ONLY policy`) | **Blocked** | **Blocked** (`shell execution is disabled in READ_ONLY mode`) | Safe code review, Q&A, architecture audits, and untrusted read-only API clients. |
| **`fail_fast`** | **Rejected immediately** (`Blocked by API FAIL_FAST policy`) | **Blocked** | Allowed *(governed by standard shell allowlist)* | Non-destructive diagnostics and test/verification runs that must never modify workspace files. |

### Network Binding, Authentication & CORS
- **Loopback-First Binding**: Defaults to **`127.0.0.1`**. Binding to a non-loopback address (e.g., `--api-host 0.0.0.0`) without an API key emits a prominent startup warning—or aborts startup outright when `MKPRO_API_REQUIRE_KEY_NON_LOOPBACK=true` (`-Dmkpro.api.requireKeyOnNonLoopback=true`).
- **Constant-Time API Key Verification**: Supports both `Authorization: Bearer <key>` and `x-api-key: <key>`, validated via constant-time `MessageDigest.isEqual` comparison to prevent timing side-channels. Unauthorized requests receive protocol-native `401` JSON envelopes (OpenAI format on `/v1/chat/completions`, `/v1/responses`, `/v1/models`, `/tokenize`; Anthropic format on `/v1/messages*`).
- **Payload & Concurrency Guardrails**: Enforces a `16 MiB` maximum request body limit (`413 payload_too_large`) and a semaphore limit of `8` concurrent turns (`429 rate_limit_exceeded` with `Retry-After: 5`).
- **Full Browser & SDK CORS Support**: Responds to `OPTIONS` preflight requests with HTTP `204` (`Access-Control-Max-Age: 86400`), `Access-Control-Allow-Origin: *`, `Access-Control-Allow-Methods: GET, POST, OPTIONS`, and allows `Authorization`, `Content-Type`, `x-api-key`, `anthropic-version`, `anthropic-beta`, `anthropic-dangerous-direct-browser-access`, `OpenAI-Beta`, `x-stainless-*`, `X-MkPro-Session-Id`, `X-MkPro-Mode`, and `X-MkPro-Fast-Path`.
