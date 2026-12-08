# MkPro v5.1.0 Release Notes

**Release Type:** Minor Release (`v5.1.0`)

---

## 🌟 Release Overview: MkPro 5.1.0 Release

We are excited to announce **MkPro v5.1.0**, a feature-rich release that transforms `mkpro` into a drop-in **vLLM / OpenAI & Anthropic-Compatible API Gateway** for external coding agents and IDEs, ships hardened **VM-First Computer Use & Set-of-Mark Browser Use**, and delivers key **Self-Healing `/verify`**, **Web UI JLine Terminal Capture**, and **Gemini Fallback** enhancements.

**MkPro 5.1.0** exposes its entire 15-agent software engineering team behind standard OpenAI Chat Completions, OpenAI Responses API, and Anthropic Messages protocols—verified live with **OpenAI Codex CLI (`0.174.0`)** in both Autonomous and Hybrid `:passthrough` modes—alongside full isolated virtual-desktop (`DISPLAY=:99`) automation, Set-of-Mark web browsing, interactive live VM screen control, and **764 passing JUnit 5 tests**.

---

## 🚀 Major Features & Architecture Enhancements

### 1. 🔌 vLLM / OpenAI & Anthropic-Compatible API Gateway

Expose `mkpro`'s Coordinator and 15 specialist agents—complete with tool execution, memory, and verification—to **OpenAI Codex CLI**, **Claude Code**, **Cursor**, **Cline**, **Open WebUI**, and official Python/Node SDKs. See **[docs/API_GATEWAY.md](docs/API_GATEWAY.md)** for full architecture, configuration flags, and client integration recipes.

- **Dual-Protocol Endpoints & Streaming (`com.mkpro.api.protocol.*`)**:
  - **OpenAI Chat Completions (`OpenAiChatAdapter`)**: `POST /v1/chat/completions` supporting sync JSON and SSE streaming (`stream: true`, `stream_options.include_usage`), multimodal inputs (`text`, `image_url`, `input_audio`), `reasoning_content` deltas, `tool_calls` yield, and `: keep-alive` heartbeats.
  - **OpenAI Responses API (`OpenAiResponsesAdapter`)**: Native `POST /v1/responses` and `GET /v1/responses/{id}` built for **Codex CLI** and Responses SDKs, supporting structured `input` item arrays (`message`, `function_call`, `function_call_output`, `input_text`, `output_text`, `input_image`, `input_audio`), `instructions`, `tools`, `previous_response_id` state chaining, and typed SSE events (`response.created`, `response.output_item.added`, `response.reasoning_summary_text.delta/.done`, `response.output_text.delta/.done`, `response.function_call_arguments.delta/.done`, `response.completed`).
  - **Anthropic Messages API (`AnthropicMessagesAdapter`)**: Native `POST /v1/messages` and zero-LLM-call `POST /v1/messages/count_tokens` built for **Claude Code** and Anthropic SDKs, implementing a strict SSE block state machine (`message_start`, `content_block_start`, `thinking_delta`, `text_delta`, `input_json_delta`, `content_block_stop`, `message_delta`, `message_stop`, `event: ping`). Automatically normalizes accidental `/v1/v1/` path prefixes.
  - **Discovery, Health & Tokenization (`ModelsAndHealthAdapter`)**: `GET /v1/models`, `GET /v1/models/{id}`, open `GET /health` liveness/readiness probe (`200` / `503`), and fast local `POST /tokenize` estimator.
- **Autonomous Single-Model & Hybrid `:passthrough` Modes (`VirtualModelRouter`, `ClientYieldToolBridge`)**:
  - **Autonomous Mode (Default)**: `mkpro-auto`, `mkpro-<agent>` (e.g., `mkpro-coder`, `mkpro-architect`), and vendor/Codex/Claude aliases (`gpt-*`, `o1*`, `o3*`, `o4*`, `codex-*`, `claude-*`, `gemini-*`) run end-to-end server-side multi-agent orchestration and return a single synthesized response.
  - **Hybrid Client-Tool Pass-Through Mode (`:passthrough` / `X-MkPro-Mode: passthrough`)**: Appending `:passthrough` (e.g., `mkpro-auto:passthrough`, `mkpro-coder:passthrough`) proxies client-declared JSON Schema tools into ADK tools via `ClientYieldToolBridge` alongside non-colliding read-only `mkPro` tools (`recall_memory`, `verify_fact`, `search_codebase`, `read_symbol_index`, `list_scripts`), cleanly halting execution to yield structured `tool_calls` / `function_call` / `tool_use` blocks back to the client.
  - **Automatic Fast-Path Routing (`FAST_UTILITY`)**: Routes lightweight IDE/CLI background utility prompts (title generation, topic classification, short Haiku/non-coding calls) directly to `BaseLlm` without invoking multi-agent orchestration (overridable via `X-MkPro-Fast-Path`).
- **Virtual-Thread Concurrency, Per-Turn Isolation & Session Continuity**:
  - **Virtual-Thread HTTP Concurrency**: Both standalone `ApiGatewayServer` and shared `WebChatServer` execute HTTP requests on `Executors.newVirtualThreadPerTaskExecutor()`, guarded by a bounded turn semaphore (default max `8` concurrent turns; HTTP `429` + `Retry-After: 5` on overflow).
  - **Per-Turn Context (`TurnExecutionContext`)**: Isolates approval policies, token usage rollups, modified file tracking, and immediate cancellation on SSE client disconnect across RxJava worker threads and delegated sub-agents.
  - **Isolated Session & Response State (`SessionBridge`, `ResponseStateStore`)**: Runs API turns in a dedicated `InMemorySessionService` (`appName = "mkpro-api"`, 256-session LRU, 30-minute idle TTL) with message-prefix sticky matching, fork/rewind detection, explicit `X-MkPro-Session-Id` pinning, and a 1,024-entry `ResponseStateStore` (30-minute TTL) for `previous_response_id` chaining—never mutating interactive CLI or Web UI sessions.
- **Headless Deployment, Security Policies & `/api-server` Command**:
  - **Deployment Modes**: Launch standalone headless via `--headless --api [port]` (default `11435`, `--api-host`, `--api-key`, `--api-mode`, `--api-approval`), mount automatically on the shared `--web [port]` server (default `8080`), or manage live inside the CLI via **`/api-server [status|on|off|mode|approval]`** (`ApiServerCommand`).
  - **Security & Approval Policies (`ApiAuthCorsFilter`, `ApprovalPolicy`)**: Loopback-first binding (`127.0.0.1`), constant-time `Bearer` / `x-api-key` auth, full CORS preflight handling, `16 MiB` payload limit (`413`), and deterministic headless tool policies (`auto_approve`, `read_only`, `fail_fast`) enforced across `EditApprovalService`, `MkProTools`, `ShellTools`, and `McpServerConnectTools`.
- **Codex CLI `0.174.0` Profile Note (`~/.codex/mkpro.config.toml`)**:
  - Verified with **OpenAI Codex CLI `0.174.0`** using a dedicated profile file (e.g., `~/.codex/mkpro.config.toml` or `~/.codex/config.toml`) configured with `model_provider = "mkpro"`, `wire_api = "responses"`, `base_url = "http://127.0.0.1:11435/v1"`, and `model = "mkpro-auto"` (Autonomous) or `model = "mkpro-auto:passthrough"` (Hybrid Pass-Through).

---

### 2. 🖥️ VM-First Computer Use & Set-of-Mark Browser Use

Full GUI desktop automation and visually grounded web browsing executed safely on an isolated remote virtual display (`DISPLAY=:99`) with hardened zero-sudo provisioning, interactive Web UI viewport control, and comprehensive architecture docs in **[docs/COMPUTER_AND_BROWSER_USE.md](docs/COMPUTER_AND_BROWSER_USE.md)**.

- **VM-First Sandbox & Rootless GUI Bootstrap Hardening (`VmDesktopSandbox`)**:
  - Runs `Xvfb :99` (`1280×800×24`) + `openbox` over persistent `SshSessionManager` sessions (with an optional `local` `java.awt.Robot` fallback protected by an **8px 4-corner emergency failsafe**).
  - **Rootless Zero-Sudo Provisioning**: Automatically falls back to extracting required `.deb` packages (`xvfb`, `openbox`, `libobt2v5`, `libobrender32v5`, `xdotool`, `libxdo3`, `maim`, `libslopy7.6`, `libglew2.2`, `scrot`, `xclip`) into `~/.local/mkpro_gui` via `apt-get download` + direct Ubuntu archive mirror fallback (`ports.ubuntu.com` for `arm64`/`aarch64`, `archive.ubuntu.com` for `amd64`) and `dpkg-deb -x`.
  - **Hardened X11 Runtime**: Prepends `VM_GUI_ENV_EXPORTS` (`PATH`, `LD_LIBRARY_PATH`, `DISPLAY`) to every remote X11 command, verifies display readiness via `/tmp/.X11-unix/X99` socket checks, detaches background processes cleanly via `setsid`, and captures frames using a resilient `maim` → `scrot -o` → `import` chain.
- **Visual Grounding (`ScreenGridAnnotator`)**:
  - Renders resolution-independent **`0..1000` normalized coordinate grids**, high-contrast **red click crosshairs + action-label pills**, and color-coded **Set-of-Mark `[1..N]` bounding boxes** directly onto PNG captures, attaching post-action frames inline to `AgentManager.currentTurnMediaParts` for closed-loop Vision LLM feedback.
- **Declarative Agent Tool Suites & `/computer` CLI**:
  - **`ComputerUseTools` (`computer_use`)**: `computer_init_vm`, `computer_screenshot`, `computer_click`, `computer_move_or_drag`, `computer_type` (Base64 clipboard paste + `ctrl+v`), `computer_key`, `computer_scroll`, `computer_launch_app`.
  - **`BrowserUseTools` (`browser_use`)**: Set-of-Mark DOM annotation (up to 80 visible interactive elements) with `browser_open`, `browser_snapshot`, `browser_act`, `browser_extract_markdown`, and `browser_close`.
  - Registered in `ToolRegistry`, enabled by default for `Coder`, `SysAdmin`, `Tester`, and `UbuntuOps` in `teams/default.yaml`, and controllable interactively via **`/computer status|init|mode|screenshot|click|type|key|launch|open`** (`ComputerCommand`).
- **Live VM Viewport & Interactive Click-Through in Web UI**:
  - Added the **`🖥️ VM Screen`** modal to both the **Academic Research View (`/`)** and **Classic View (`/classic`)**, featuring live auto-refreshing frames, hovered normalized coordinate readouts, direct interactive click-through (`Left Click`, `Double Click`, `Right Click`, `Move Only`), mode switching, URL opening, text typing, key shortcuts, and scrolling backed by `/api/computer/*`.

---

### 3. 🛡️ Self-Healing Verify & Web UI Terminal Enhancements

- **`VerifyCommand` (`/verify`) Wiring & Web UI Slash Palette**:
  - Registered `VerifyCommand` in `MkPro.registerCommands()` and fixed subcommand argument parsing (`args[0]`) so `/verify on`, `/verify off`, `/verify status`, and `/verify run` execute reliably from both the CLI and Web UI.
  - Moved `CommandRegistry` initialization earlier in `MkPro` startup and wired it directly into `WebChatServer` and `WebCommand` so `/api/command` has immediate access to every registered slash command.
  - Added `/verify` and `/computer` quick action buttons and expanded autocomplete slash command palettes across both `academic_view.html` and `index.html`.
- **JLine Terminal Output Capture in Web UI (`RestApiHandler`)**:
  - Upgraded `/api/command` execution in `RestApiHandler` to bind a temporary dumb JLine `Terminal` writer alongside `System.out` under `MkPro.STDOUT_CAPTURE_LOCK`, ensuring commands that write to `context.getTerminal().writer()` return complete formatted output in the Web UI without race conditions.
- **Gemini Direct HTTP Fallback Model Update**:
  - Updated direct Gemini REST fallback endpoints in `VisionTool` and `AudioTranscriptionTool` from `gemini-2.0-flash` to **`gemini-2.5-flash`**.

---

## 🌐 New & Updated API Endpoints in v5.1.0

| Method | Endpoint | Protocol / Scope | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/v1/models` & `/v1/models/{id}` | OpenAI / vLLM | Dynamic catalog of virtual models (`mkpro-auto`, `mkpro-auto:passthrough`, `mkpro-<agent>`) and configured provider models |
| `POST` | `/v1/chat/completions` | OpenAI / vLLM | Sync & SSE streaming chat completions with `reasoning_content`, multimodal inputs, `tool_calls` yield, and usage rollups |
| `POST` / `GET` | `/v1/responses` & `/v1/responses/{id}` | OpenAI Responses | Native Responses API for Codex CLI with typed SSE events, `function_call` yield, and `previous_response_id` state chaining |
| `POST` | `/v1/messages` | Anthropic | Sync & strict SSE block streaming Messages API for Claude Code (`thinking_delta`, `text_delta`, `input_json_delta`, `tool_use`) |
| `POST` | `/v1/messages/count_tokens` | Anthropic | Zero-LLM-call local token estimator across `system`, `messages`, `tools`, and image tile budgets |
| `GET` | `/health` | Gateway Probe | Unauthenticated liveness/readiness health endpoint (`200 ok` / `503 degraded`) with active turn & mode telemetry |
| `POST` | `/tokenize` | vLLM Utility | Fast local BPE-like token estimator accepting `prompt` or `messages` |
| `GET` / `POST` | `/api/computer/*` | Web UI REST | VM/Local Computer Use control endpoints (`status`, `init`, `screenshot`, `action`) |

---

## ✅ Test Verification & Live Compatibility

- **Automated Test Suite**: **764 JUnit 5 tests passing / 0 failures**, including comprehensive unit and HTTP wire-protocol contract coverage in `ApiGatewayUnitTest`, `ApiGatewayProtocolContractTest`, and updated `BrowserAndComputerUseTest`.
- **Live End-to-End Verification**: Verified live against **OpenAI Codex CLI (`0.174.0`)** over `/v1/responses` in both **Autonomous mode** (`mkpro-auto`) and **Hybrid Pass-Through mode** (`mkpro-auto:passthrough`).

---

## 📦 Upgrade & Compatibility Notes

- **Version Bump to `5.1.0`**: Updated `pom.xml`, `dependency-reduced-pom.xml`, and all **15 launcher scripts** (`mkpro.sh`, `mkpro.bat`, `mkpro-full.sh/.bat`, `mkpro-web.sh/.bat`, `mkpro-headless.sh/.bat`, `mkpro-scheduler.sh/.bat`, `mkpro-worker.sh/.bat`, `mkpro-mq-test.sh/.bat`, and `jlama-download.bat`) to target `target/mkpro-5.1.0.jar`.
- **Java 21+ Required**: Fully backward-compatible with existing `config.properties`, team YAML files, and MapDB stores from v5.0.0; no manual migration required.
- **Recommended Launch**:
  - Standalone Headless API Gateway: `./mkpro.sh --headless --api 11435 --api-key=sk-mkpro-local`
  - Interactive CLI + Web UI + Shared API Gateway (`:8080`): `./mkpro-web.sh` (Linux/macOS) or `mkpro-web.bat` (Windows)
  - Full Stack (Web + API Gateway + Scheduler + Worker): `./mkpro-full.sh` or `mkpro-full.bat`

---

# MkPro v5.0.0 Release Notes

**Release Type:** Major Release (`v5.0.0`)

---

## 🌟 Release Overview: MkPro 5.0.0 Major Release

We are thrilled to announce **MkPro v5.0.0**, a major milestone release that elevates `mkpro` into a self-verifying, concurrent, and deeply observable AI software engineering platform.

**MkPro 5.0.0** introduces an **Autonomous Self-Healing Verification Gate** (`AutoVerifyGate` & `/verify`), **Batch Diff Review & One-Click Turn Rollback**, an **Incremental Codebase Symbol Graph** (`SymbolIndexTool`), **Live Agent Telemetry & Cost/Latency Breakdown** (`📊 Telemetry`), **Parallel Sub-Agent Fan-Out** (`ask_parallel_agents`), **Persistent Scheduled & Event-Driven Background Jobs** (`🐇 Jobs` & `JobScheduleManager`), **VM-First Computer Use & Set-of-Mark Browser Use** (`VmDesktopSandbox`, `ScreenGridAnnotator`, `/computer`, & `🖥️ VM Screen`), **Auto-Updating `@[Task]` Lifecycle**, rich **LaTeX/KaTeX & Mermaid Diagram Rendering** across the Academic and Classic Web UIs, **Multi-Session Project Management**, and critical **Core Reliability & Provider Fixes** including native Gemini `/compact` context compaction.

---

## 🚀 Major Features & Architecture Enhancements

### 1. 🛡️ Autonomous Self-Healing Verification Gate (`AutoVerifyGate` & `/verify`)

`mkpro` now automatically validates source code changes immediately after any code-editing turn and triggers an autonomous self-healing repair loop when compilation or syntax errors are detected.

- **Multi-Language Compiler & Syntax Detection (`AutoVerifyGate`)**:
  - **Java / Maven**: Automatically runs `mvn test-compile -q` (detecting `pom.xml` or `mkpro/pom.xml`) or falls back to `javac` for standalone `.java` files.
  - **Python**: Validates modified `.py` files via `python -m py_compile <file>` (with `python3` fallback).
  - **Go**: Runs `go build ./...` across modified Go packages.
  - **TypeScript / Node.js**: Executes `tsc --noEmit` (when `tsconfig.json` is present) for `.ts`/`.tsx` files and `node --check <file>` for `.js` files.
- **Autonomous Self-Healing Repair Loops**:
  - Integrated across the **JLine CLI (`TerminalUI`)**, **WebSocket Streaming Chat (`WebChatServer`)**, and **REST Chat APIs (`/api/chat` & `/api/chat/stream`)**.
  - When verification fails after a turn that modified files, `mkpro` captures the compiler/syntax error output and automatically dispatches a self-healing follow-up turn to the active runner so the agent can fix the regression immediately.
- **Interactive `/verify` CLI Command & REST Endpoint (`/api/verify`)**:
  - `/verify on` | `/verify off` — Enable or disable automatic post-turn verification.
  - `/verify status` — Inspect current gate state (`ON`/`OFF`) and the last verification result summary (`PASSED`/`FAILED`).
  - `/verify run` — Manually trigger verification on files modified in the current turn (or the project build).
  - `GET / POST /api/verify` — Query verification status, toggle `autoVerify`, or trigger an on-demand verification check from the Web UI.

---

### 2. ⏪ Batch Diff Review & One-Click Turn Rollback

Review every file modified during an AI turn and revert individual files or entire turns with a single click.

- **Turn-Level File Edit Snapshots (`EditApprovalService`)**:
  - `EditApprovalService.beginTurn()` captures pre-turn baseline snapshots (`TurnFileSnapshot`) before the first modification to any file in a turn, tracking whether the file previously existed, its original content, line additions (`+`), line deletions (`-`), and modification count.
- **Granular & Batch Rollback APIs**:
  - `GET /api/edit/turn-summary` — Returns a complete summary of all files created or modified in the latest turn, including line delta counts (`addedLines`, `removedLines`), before/after content previews, and latest `AutoVerifyGate` status.
  - `POST /api/edit/revert-turn` — Atomically restores all files modified during the turn back to their pre-turn state (and deletes newly created files), invalidating stale symbol cache entries.
  - `POST /api/edit/revert` — Reverts a single specified file (`{"path": "..."}`) back to its pre-turn snapshot without losing other edits from the turn.
- **Floating Turn Change Summary Bar in Web UI**:
  - Both the **Academic Research View (`/`)** and **Classic View (`/classic`)** display a non-intrusive floating **Turn Change Summary Bar** above the chat composer whenever files are edited in a turn.
  - Shows total modified file count, `+added / -removed` line badges, auto-verify status badge, an interactive **Batch Diff Review Modal** (side-by-side / unified diff inspection per file with individual **Revert File** buttons), and a **Revert All (`⏪ Revert Turn`)** action.

---

### 3. 🧭 Incremental Codebase Symbol Graph (`SymbolIndexTool`)

Fast, zero-dependency AST regex symbol indexing and cross-reference lookup across polyglot repositories.

- **Multi-Language Symbol Extraction (`SymbolIndexTool`)**:
  - Indexes classes, interfaces, enums, records, structs, functions, and methods across **Java (`.java`)**, **Python (`.py`)**, **TypeScript/JavaScript (`.ts`, `.js`)**, and **Go (`.go`)**.
- **Three Declarative Agent Tools (`symbol_index` / `find_symbol` / `find_usages`)**:
  - `find_symbol`: Searches symbol definitions by exact or substring match, optional `kind` filter (`class`, `interface`, `enum`, `record`, `struct`, `method`, `function`), and optional `path_prefix`, returning file paths, 1-indexed line numbers, and signatures.
  - `find_usages`: Locates all word-boundary references and call sites of a symbol across the codebase with surrounding line context, distinguishing definitions from usages.
  - `symbol_index`: Combined entry point supporting `action="find_symbol"`, `action="find_usages"`, or `action="stats"` for index health diagnostics.
- **Incremental `lastModifiedTime` Cache & Automatic Invalidation**:
  - Maintains a thread-safe in-memory `ConcurrentHashMap<Path, CachedFileSymbols>` keyed by normalized file path and last-modified timestamp so unchanged files are never re-parsed.
  - Automatically invalidates cached file entries whenever files are modified via `write_file`, `safe_write_file`, `replace_in_file`, or reverted via `EditApprovalService`.

---

### 4. 📊 Live Agent Telemetry & Cost/Latency Breakdown (`/api/telemetry`)

Real-time observability into token consumption, response latency, call volume, and estimated USD cost across every specialist agent and LLM provider.

- **Comprehensive Telemetry Aggregation (`GET /api/telemetry`)**:
  - Aggregates live session metrics and historical `ActionLog` records per agent and per model (`provider`, `modelName`, `calls`, `inputTokens`, `outputTokens`, `totalTokens`, `totalDurationMs`, `avgLatencyMs`, `estimatedCostUsd`).
  - Built-in pricing estimator calculates USD cost across cloud and local providers (Gemini, OpenAI, Bedrock/Claude, Azure, Sarvam, and zero-cost local inference on Ollama, vLLM, and Jlama).
  - Includes real-time `SmartEventFilterPlugin` context compaction savings (filtered events, pruned tool outputs, and estimated tokens saved).
- **Interactive `📊 Telemetry` Modal in Web UI**:
  - Accessible directly from the header bar (`📊 Telemetry`) in both Academic and Classic views.
  - Displays top-level KPI cards (**Total Calls**, **Total Tokens**, **Avg Latency**, **Estimated Session Cost USD**) and a sortable per-agent / per-model breakdown table with token distribution bars.

---

### 5. ⚡ Parallel Sub-Agent Fan-Out (`ask_parallel_agents`)

Concurrent multi-agent execution enabling the `Coordinator` to fan out independent subtasks to multiple specialists simultaneously and synthesize their results.

- **Concurrent Fan-Out / Fan-In Tool (`ask_parallel_agents`)**:
  - Accepts a JSON array of parallel task specifications (`[{"agent": "SecurityAuditor", "task": "..."}, {"agent": "Tester", "task": "..."}, ...]`).
  - Executes up to **6 specialist sub-agents concurrently** on a bounded virtual/cached thread pool with a per-task timeout safeguard (180 seconds) and recursion depth protection (`MAX_DELEGATION_DEPTH`).
  - Automatically forwards multimodal attachments (images, audio, video) from the parent session to each participating sub-agent and aggregates all specialist outputs into a structured fan-in report for the `Coordinator`.
- **Peer Agent Consultation (`ask_peer_agent` & ` schedule_background_job`)**:
  - Specialist agents can consult peers directly via `ask_peer_agent` or enqueue asynchronous follow-up tasks via `schedule_background_job`.

---

### 6. 🐇 Live Queue, Background Worker & Scheduled/Event-Driven Jobs (`🐇 Jobs` & `JobScheduleManager`)

Full lifecycle management for asynchronous background workers, recurring interval schedules, and file-edit-triggered automation.

- **Persistent Scheduled & Event-Driven Jobs (`JobScheduleManager`)**:
  - **Interval-Triggered Jobs**: Run recurring background prompts (e.g., periodic static analysis, doc sync, or test suite checks) at configurable intervals (`intervalSeconds >= 10`).
  - **`onEdit` Event-Driven Jobs**: Automatically trigger background jobs whenever files are modified in a turn (`triggerOnEdit = true`), with built-in 15-second debounce protection to avoid queue storms during rapid editing.
  - **Project-Scoped Persistence**: All job definitions, run counts, and last-run timestamps are persisted per project in `CentralMemory` (`<projectPrefix>mq:schedules`) and automatically restored on startup.
  - **Auto-Start Worker Safeguard**: When a scheduled or `onEdit` job fires (or a job is submitted via `/api/mq/send`), `JobScheduleManager` automatically starts `RabbitMqWorkerService` in `AUTO` mode if it is not already running.
- **Web UI `🐇 Jobs` Drawer & Modal**:
  - Manage the MQ Worker (`ONLINE`/`OFFLINE`, `AUTO`/`INTERNAL`/`RABBITMQ` modes), inspect live queue depths (`pending`, `results`, `dlq`), dispatch one-off background tasks, create/toggle/delete recurring or `onEdit` scheduled jobs, and inspect recent worker execution results in real time.
- **Backing REST Endpoints**:
  - `GET /api/mq/status`, `POST /api/mq/control`, `POST /api/mq/send`, `GET /api/mq/results`, and `GET | POST | DELETE /api/mq/schedules`.

---

### 7. ✅ Auto-Updating `@[Task]` Lifecycle & Multi-Session Management

Seamless task state transitions and multi-session workspace organization.

- **Automatic `@[Task]` State Transitions (`TODO` → `IN_PROGRESS` → `DONE`)**:
  - Referencing a project task in a prompt via `@[Task: Title]`, `@slug`, or `@id` automatically transitions the task from `TODO` to `IN_PROGRESS` when the turn starts (`CentralMemory.resolveNoteMentions()`).
  - Upon successful completion of the agent turn, `CentralMemory.markTasksDone()` automatically transitions referenced tasks to `DONE` and refreshes the Web UI `📌 Notes & Tasks` drawer in real time.
- **Multiple Named Sessions per Project (`/session` & Web UI Session Switcher)**:
  - Create, switch, rename, and delete multiple named conversation sessions per project via `/session list`, `/session new [name]`, `/session switch <id|name>`, `/session rename <name>`, `/session delete <id>`, or the Web UI session selector dropdown (`/api/sessions/*`).
  - Each session maintains isolated runner state and per-session Web UI chat history (`CentralMemory`), while dynamically updating the browser document title to reflect the active project and session.

---

### 8. 🎓 Academic & Classic Web UI Enhancements

Publication-grade mathematical typesetting, resilient diagram visualization, and responsive layout ergonomics.

- **Full LaTeX / KaTeX Math & Matrix Rendering**:
  - Integrated client-side LaTeX math typesetting across both the **Academic Research View (`/`)** and **Classic View (`/classic`)**.
  - Supports inline math (`$...$` and `\(...\)`), display math blocks (`$$...$$` and `\[...\]`), and standalone LaTeX environments (`\begin{pmatrix}...\end{pmatrix}`, `bmatrix`, `vmatrix`, `align`, `aligned`, `equation`, `cases`, `gather`) while protecting code blocks from false-positive math parsing.
- **Automatic Mermaid Flowchart Detection, Syntax Sanitization & Visual Fallback**:
  - Automatically detects both explicit ```` ```mermaid ```` / ```` ```flowchart ```` blocks and untagged code blocks starting with Mermaid diagram headers (`graph TD`, `flowchart LR`, `sequenceDiagram`, `classDiagram`, `stateDiagram`, `erDiagram`, `gantt`, `pie`, `mindmap`, etc.).
  - Sanitizes common LLM Mermaid syntax pitfalls (unquoted node labels containing parentheses, brackets, colons, slashes, or HTML entities; malformed arrow tokens; and trailing semicolons) before rendering.
  - Includes a built-in **Visual Flowchart Fallback Renderer** that parses edges and renders a clean interactive SVG/HTML node-edge diagram alongside a collapsible raw source view if Mermaid syntax remains invalid.
- **Dynamic Floating Dock Clearance (`--dock-safe-offset` & `ResizeObserver`)**:
  - Uses a `ResizeObserver` on `.floating-dock` in `academic_view.html` to dynamically compute `--dock-safe-offset` and adjust `#chat-container` bottom padding, preventing the floating dock and Turn Change Summary Bar from overlapping chat messages or action buttons.
- **Hot-Reload Static Asset Serving**:
  - `WebChatServer` now resolves static web assets (`academic_view.html`, `index.html`, `db.html`, `knowledge.html`) from disk (`src/main/resources/web/` or `mkpro/src/main/resources/web/`) before falling back to the packaged classpath resource, enabling instant UI iteration without rebuilding the JAR.

---

### 9. 🔧 Core Reliability & Provider Fixes

- **Unified `Coordinator – Coder` Pair Restoration & Markov Routing Consolidation**:
  - Restored clean `Coordinator` and `Coder` team configurations in `teams/default.yaml` and `ToolRegistry`, ensuring `Coordinator` delegates coding tasks cleanly while `Coder` retains the full suite of file manipulation, `replace_in_file`, `symbol_index`, `codebase_search`, `graph_memory`, and scripting tools.
  - Consolidated legacy `CodeEditor` Markov transitions into `Coder` and anchored agent keyword boundaries in `FastRouteEvaluator` and `IntentClassifier` to eliminate false-positive substring routing matches.
- **Native Gemini Provider `/compact` Context Compaction Fix**:
  - Fixed a critical `400 Bad Request` / orphaned function response issue when running `/compact` with the native **GEMINI** provider.
  - `SmartEventFilterPlugin` now groups `FunctionCall` (model role) and `FunctionResponse` (user role) event pairs as atomic units within the same invocation turn, preserves Gemini `thought` and `thoughtSignature` metadata on compacted/pruned parts in `ToolOutputPruner`, and rebuilds the active runner session cleanly after `/compact`.
- **Thread-Safe Stdout Capture, WebSocket Sink Lifecycle Cleanup & CRLF Normalization**:
  - Fixed concurrent stdout capture races during command execution (`RestApiHandler` / `WebChatServer`).
  - Added proper WebSocket sink unregistration and resource cleanup when executing `/web off` (`WebCommand`).
  - Normalized `CRLF` / `LF` line endings in `replace_in_file` (`MkProTools`) so surgical multi-line replacements succeed reliably across Windows, macOS, and Linux workspaces.

---

### 10. 🖥️ VM-First Computer Use & Set-of-Mark Browser Use

Full GUI desktop automation and visually grounded web browsing executed safely on an isolated remote virtual display (`DISPLAY=:99`) with an optional local failsafe fallback — see **[docs/COMPUTER_AND_BROWSER_USE.md](docs/COMPUTER_AND_BROWSER_USE.md)** for full documentation.

- **VM-First Virtual Desktop (`VmDesktopSandbox`) & Zero-Sudo Provisioning**:
  - Runs `Xvfb :99` (`1280×800×24`) + `openbox` over persistent `SshSessionManager` sessions, with automatic **zero-sudo user-space provisioning** into `~/.local/mkpro_gui` via `apt-get download` + `dpkg-deb -x` (with Ubuntu archive mirror fallback) for `Xvfb`, `openbox`, `xdotool`, `maim`, `scrot`, and `xclip`.
  - Supports optional `"local"` mode via `java.awt.Robot` protected by an **8px 4-corner emergency failsafe**.
- **Visual Grounding (`ScreenGridAnnotator`)**:
  - Draws a resolution-independent **`0..1000` normalized coordinate grid** and high-contrast **red click crosshair** + action-label pill on desktop screenshots, and overlays numbered **Set-of-Mark `[1..N]`** bounding boxes on interactive browser DOM elements—automatically attaching annotated PNG frames inline for Vision-capable LLMs.
- **Declarative Agent Tool Suites (`computer_use` & `browser_use`)**:
  - **`ComputerUseTools`**: `computer_init_vm`, `computer_screenshot`, `computer_click`, `computer_move_or_drag`, `computer_type`, `computer_key`, `computer_scroll`, `computer_launch_app`.
  - **`BrowserUseTools`**: `browser_open`, `browser_snapshot`, `browser_act`, `browser_extract_markdown`, `browser_close`.
  - Enabled by default for `Coder`, `SysAdmin`, `Tester`, and `UbuntuOps` in `teams/default.yaml`.
- **Interactive `/computer` CLI, Live `🖥️ VM Screen` Modal & `/api/computer/*` REST API**:
  - Manage via `/computer status|init|mode|screenshot|click|type|key|launch|open`.
  - Open the **`🖥️ VM Screen`** modal in both Academic (`/`) and Classic (`/classic`) Web UIs for live auto-refreshing frames, interactive click-through (`Left`/`Double`/`Right`/`Move`), URL launching, text typing, key shortcuts, and scrolling.

---

## 🌐 New & Updated REST API Endpoints in v5.0.0

| Method | Endpoint | Description |
| :--- | :--- | :--- |
| `GET` | `/api/telemetry` | Live per-agent and per-model token usage, latency, call counts, compaction savings, and estimated USD cost |
| `GET` | `/api/edit/turn-summary` | Summary of all files modified/created in the latest turn with line deltas and auto-verify status |
| `POST` | `/api/edit/revert-turn` | One-click rollback of all file modifications made in the latest turn |
| `POST` | `/api/edit/revert` | Revert a single specified file (`{"path": "..."}`) to its pre-turn snapshot |
| `GET / POST` | `/api/verify` | Query `AutoVerifyGate` status, toggle `autoVerify`, or trigger an immediate verification run |
| `GET` | `/api/mq/status` | Live queue worker status, active mode (`AUTO`/`INTERNAL`/`RABBITMQ`), and queue depths |
| `POST` | `/api/mq/control` | Start or stop the background queue worker (`action: "start" \| "stop"`, `mode`) |
| `POST` | `/api/mq/send` | Enqueue an asynchronous task prompt for background worker execution |
| `GET` | `/api/mq/results` | Fetch recent completed/failed background worker task results |
| `GET / POST / DELETE` | `/api/mq/schedules` | List, create, toggle, trigger, or delete recurring interval and `onEdit` background job schedules |
| `GET / POST` | `/api/sessions` | List project sessions or create/switch/rename/delete named sessions (`/api/sessions/new`, `/switch`, `/rename`, `/delete`) |
| `GET` | `/api/computer/status` | Query VM/Local Computer Use status, Xvfb state, last action, and latest Base64 frame |
| `POST` | `/api/computer/init` | Provision (zero-sudo if needed) and start remote `Xvfb :99` (`1280×800×24`) + `openbox` |
| `GET / POST` | `/api/computer/screenshot` | Capture an annotated `0..1000` coordinate grid screenshot and return Base64 frame |
| `POST` | `/api/computer/action` | Execute desktop/browser actions (`mode`, `click`, `double_click`, `right_click`, `move`, `drag`, `type`, `key`, `scroll`, `launch`, `open_url`) |

---

## 📦 Upgrade Notes

- **Java 21+ Required**: No breaking changes to existing `config.properties` or MapDB stores.
- **Automatic Schema & Store Migration**: Existing project sessions, sticky notes, tasks, and model configurations in `CentralMemory` upgrade seamlessly on startup.
- **Recommended Launch**:
  - Interactive CLI + Web UI: `./mkpro-web.sh` (Linux/macOS) or `mkpro-web.bat` (Windows)
  - Full Stack (Web + Scheduler + Worker): `./mkpro-full.sh` or `mkpro-full.bat`
