# Production Computer Use & Set-of-Mark Browser Use

`mkpro` provides production-grade **Computer Use** (pluggable GUI desktop automation) and **Set-of-Mark (SoM) Browser Use** (visually grounded web automation) built on a **VM-First, fail-closed** security architecture. AI agents execute against an isolated remote SSH VM or local Docker desktop container by default—keeping the user's host desktop strictly untouched—with explicit opt-in local host control protected by a latched emergency kill-switch, tiered approvals, redaction, and true in-loop vision feedback.

---

## 1. Pluggable `DesktopBackend` Architecture

`VmDesktopSandbox` (`com.mkpro.infra.computer.VmDesktopSandbox`) is the unified, safety-enforced facade delegating GUI operations to pluggable `DesktopBackend` (`com.mkpro.infra.computer.DesktopBackend`) implementations:

```mermaid
graph LR
    Entry["CLI (/computer) / Web UI / Agents / v7 API Gateway"] --> Sandbox["VmDesktopSandbox<br/>(KillSwitch • SafetyPolicy • Approval • Audit)"]
    Sandbox -->|"VM_ONLY (default)"| SSH["SshX11Backend (ssh_x11)<br/>Remote Ubuntu Xvfb :99 + Openbox"]
    Sandbox -->|"VM_ONLY (zero-SSH)"| Docker["DockerDesktopBackend (docker_x11)<br/>Isolated Docker X11 Container"]
    Sandbox -->|"Explicit Opt-In Local"| Local["LocalDesktopBackend (local)<br/>DPI-Aware Robot + Win32 / UIAutomation SoM"]
    Entry -->|"SoM Web Automation"| Browser["BrowserUseTools<br/>Headless Selenium / Remote VM Browser"]
    SSH --> Pipeline["ScreenRedactor → ScreenGridAnnotator<br/>(0..1000 Grid + Crosshair / SoM [1..N])"]
    Docker --> Pipeline
    Local --> Pipeline
    Browser --> Pipeline
    Pipeline --> Vision["In-Loop Vision Callback<br/>(beforeModelCallbackSync • Sliding Window ≤ 2 PNGs)"]
    Pipeline --> WS["WebSocketSink<br/>(Live computer_frame Push)"]
```

### Supported Backends

| Backend | ID | Target Environment | Capabilities & Provisioning |
| :--- | :--- | :--- | :--- |
| **`SshX11Backend`** | `ssh_x11` | Remote Ubuntu VM over `SshSessionManager` (`DISPLAY=:99`, `1280×800×24`) | `Xvfb` + `openbox` + `xdotool` + `xclip` + `maim`/`scrot` via shell-safe `X11CommandBuilder`. Supports **Zero-Sudo user-space provisioning** into `~/.local/mkpro_gui` when root/sudo is unavailable. |
| **`DockerDesktopBackend`** | `docker_x11` | Zero-SSH isolated local Linux GUI container (`docker exec -e DISPLAY=:99 <container>`) | Default image `dorowu/ubuntu-desktop-lxde-vnc`, default container `mkpro-desktop` (`--shm-size=512m`). Shares the same shell-safe `X11CommandBuilder` as `SshX11Backend`. |
| **`LocalDesktopBackend`** | `local` | Native host desktop (explicit opt-in via `LOCAL_SUPERVISED` or `LOCAL_AUTONOMOUS`) | DPI-aware `java.awt.Robot`, clipboard save/restore around Unicode typing (with cleanup for `secret=true`), latched 8px corner failsafe, **Windows Win32 window control** (injection-safe PowerShell) & **UIAutomationClient Desktop Set-of-Mark (`[1..N]`)**, plus macOS (`osascript`) and Linux (`xdotool`) fallbacks. |

### Zero-Sudo User-Space Provisioning (SSH VM)
`VmDesktopSandbox.initVmDesktop(alias)` bootstraps the remote Ubuntu X11 stack idempotently without requiring root privileges:
1. Checks for `Xvfb`, `openbox`, `xdotool`, `maim`, and `xclip`; attempts `sudo -n apt-get install` / `apt-get install` if available.
2. When root access is unavailable, downloads `.deb` packages (`xvfb`, `openbox`, `xdotool`, `maim`, `scrot`, `xclip` and shared libraries) into `/tmp/mkpro_debs` via `apt-get download` (or `curl` fallback to Ubuntu `arm64`/`amd64` archive mirrors) and extracts them into `~/.local/mkpro_gui` with `dpkg-deb -x`.
3. Automatically exports `PATH` and `LD_LIBRARY_PATH` prefixes alongside validated `DISPLAY` (`^:[0-9]+(\.[0-9]+)?$`), launches `Xvfb :99 -screen 0 1280x800x24 -ac` + `openbox` detached via `setsid`, and transfers PNG captures via `maim` → `scrot -o` → `import -window root`.

---

## 2. True In-Loop Vision Feedback & Visual Grounding

### Bounded Sliding-Window Vision Callback (`beforeModelCallbackSync`)
Every post-action desktop or browser screenshot is automatically redacted, annotated, saved under `<mkpro-data-dir>/captures/`, broadcast over WebSocket (`computer_frame`), and enqueued for **in-loop multimodal feedback**:
- **ADK `beforeModelCallbackSync` Hook**: `AgentManager.createInLoopVisionCallback()` intercepts every outgoing `LlmRequest` before each model step and attaches up to **2 most recent post-action annotated PNGs** (`MAX_IN_LOOP_MEDIA_PARTS = 2`) with the header `[In-loop updated screen capture — latest N frame(s)]`.
- **Turn-Isolated Context Scoping**: During API Gateway execution, frames are buffered in `TurnExecutionContext.inLoopMediaParts` (`enqueueInLoopMediaPart`), eliminating cross-turn contention across concurrent requests. Interactive CLI and Web UI sessions use `AgentManager`'s bounded fallback queue.
- **Pixel Diff Telemetry**: Every screenshot computes `diff_percent` against the previous raw frame, allowing agents and `computer_wait` to detect UI transitions and screen stabilization reliably.

### Visual Grounding (`ScreenGridAnnotator`)
- **Normalized `[0..1000] × [0..1000]` Grid & Crosshair**: All pointer tools operate in resolution-independent normalized coordinates (`(0,0)` top-left, `(500,500)` center, `(1000,1000)` bottom-right). `annotateWithGridAndCrosshair()` draws dashed reference lines every 100 units with tick pills plus a high-contrast red crosshair and action label pill at the executed target.
- **Desktop Set-of-Mark (`[1..N]`)**: `computer_inspect_ui` queries the desktop Accessibility Tree (e.g., Windows `UIAutomationClient`), overlays numbered `[1..N]` bounding boxes onto the screenshot, caches `UiElementNode` bounds, and lets agents target controls directly via `computer_click(element_id=N)`.
- **Browser Set-of-Mark (`[1..N]`)**: `BrowserUseTools` injects `data-mkpro-som-id="1..N"` onto up to 80 visible interactive DOM elements and renders color-coded bounding boxes + structured element catalogs for `browser_act(element_id=N)`.

---

## 3. Complete 12-Tool Computer Use Suite & Browser Use Suite

Both suites are registered in `ToolRegistry` under `computer_use` (plus all 12 individual tool names) and `browser_use` (plus individual browser tool names), and are enabled by default in `teams/default.yaml` for **`Coder`**, **`SysAdmin`**, **`Tester`**, and **`UbuntuOps`**.

### `ComputerUseTools` (`computer_use` — 12 Tools)

| Tool | Parameters | Description |
| :--- | :--- | :--- |
| `computer_init_vm` | `alias`, `backend` *(`ssh`\|`docker`)*, `image`, `container` | Initializes the isolated remote Ubuntu VM desktop (`Xvfb :99` + `openbox`) over SSH, or starts an isolated Docker desktop container when `backend='docker'`. |
| `computer_screenshot` | `alias`, `show_grid` *(bool, default `true`)*, `crop` *(`'x1,y1,x2,y2'`)* | Captures a frame, optionally zooms into a normalized `[0..1000]` crop region, overlays the coordinate grid, injects into the Vision loop, and returns `diff_percent` and pixel dimensions. |
| `computer_click` | `x`, `y`, `element_id`, `button` *(`left`\|`middle`\|`right` or `1`\|`2`\|`3`)*, `click_count` *(`1`\|`2`\|`3`)*, `double_click`, `modifiers` *(e.g. `'ctrl,shift'`)*, `alias` | Clicks at normalized `[0..1000]` `(x, y)` or at a Desktop Set-of-Mark `element_id` `[1..N]` (from `computer_inspect_ui`) with button, multi-click, and modifier support; captures an annotated verification screenshot. |
| `computer_move_or_drag` | `action` *(`move`\|`hover`\|`drag`\|`mouse_down`\|`mouse_up`)*, `to_x` *(req)*, `to_y` *(req)*, `from_x`, `from_y`, `drag`, `button`, `steps` *(default `10`)*, `alias` | Moves/hovers the pointer, performs smooth stepped drag interpolation, or presses/releases a mouse button in normalized `[0..1000]` coordinates. |
| `computer_type` | `text` *(req)*, `press_enter` *(bool)*, `secret` *(bool)*, `alias` | Types Unicode text into the focused element (Base64 clipboard paste on X11; clipboard preserve/restore on local host). When `secret=true`, plaintext is never logged, overlaid, or persisted and clipboard is scrubbed. |
| `computer_key` | `key` *(req)*, `alias` | Sends a key or safe shortcut combo (`Return`, `Escape`, `Tab`, `BackSpace`, `ctrl+l`, `ctrl+shift+i`). Dangerous OS hotkeys are blocked by `ComputerSafetyPolicy`. |
| `computer_scroll` | `x`, `y`, `dx` *(horizontal)*, `dy` *(vertical)*, `direction` *(`up`\|`down`\|`left`\|`right`)*, `clicks` *(default `4`)*, `alias` | Scrolls horizontally (`dx`) and/or vertically (`dy`)—or via legacy `direction` + `clicks`—at normalized `(x, y)` and captures a screenshot. |
| `computer_launch_app` | `command` *(req)*, `alias` | Launches a GUI application without shell metacharacters (enforcing the local GUI app allowlist in local modes) and captures a screenshot. |
| `computer_wait` | `mode` *(`change`\|`stable`\|`sleep`)*, `timeout_ms` *(default `5000`, max `30000`)*, `threshold_percent` *(default `0.5`)*, `alias` | Waits for screen `diff_percent` to change (`change`), settle (`stable`), or sleep (`sleep`), then returns a fresh annotated screenshot. |
| `computer_window` | `action` *(req: `list`\|`focus`\|`minimize`\|`maximize`\|`restore`)*, `query`, `alias` | Lists visible desktop windows (read-only) or focuses/minimizes/maximizes/restores a window matching title substring `query`. |
| `computer_inspect_ui` | `alias` | Inspects the desktop Accessibility Tree (Windows UIAutomation, etc.), renders Desktop Set-of-Mark `[1..N]` badges onto the screenshot, injects into Vision, and returns the clickable element table. |
| `computer_macro` | `action` *(req: `record_start`\|`record_stop`\|`list`\|`replay`)*, `name`, `description`, `variables_json`, `alias` | Records, lists, and replays reusable JSON macros under `<mkpro-data-dir>/macros/<safeName>.json` with `{{var}}` template substitution. Redacts `secret=true` steps as `{{secret}}` and enforces kill-switch + safety checks on every replayed step. |

### `BrowserUseTools` (`browser_use` — 5 Tools)

| Tool | Parameters | Description |
| :--- | :--- | :--- |
| `browser_open` | `url` *(req)*, `target` *(`local`\|`vm`, opt)* | Validates URL scheme via `ComputerSafetyPolicy`, opens the URL in headless Selenium Chrome (`1280×800`) or remote VM browser, and returns a Set-of-Mark `[1..N]` snapshot. |
| `browser_snapshot` | *(none)* | Refreshes the Set-of-Mark `[1..N]` screenshot overlay and interactive DOM element catalog for the current page. |
| `browser_act` | `action` *(req: `click`\|`type`\|`press_enter`\|`scroll_down`\|`scroll_up`\|`back`\|`hover`)*, `element_id`, `text`, `press_enter`, `x`, `y` | Interacts with a DOM element by SoM `element_id` (or normalized `(x, y)` fallback), enforcing per-turn `ApprovalPolicy`, and returns a refreshed SoM snapshot. |
| `browser_extract_markdown` | *(none)* | Converts the active page DOM into clean Markdown (up to 16,000 chars), preserving headings, links, lists, and code blocks. |
| `browser_close` | *(none)* | Closes the active Selenium browser session and clears the SoM element map. |

---

## 4. Tiered Safety, Kill-Switch, Redaction & Audit

### Execution Modes (`ComputerUseMode`)

| Mode | Scope | Approval & Isolation Guarantee |
| :--- | :--- | :--- |
| **`VM_ONLY` (Default)** | Remote SSH X11 VM or isolated Docker X11 container | **Zero silent fallback**: if SSH or Docker is unavailable, commands fail cleanly and NEVER silently fall back to the local host desktop. |
| **`LOCAL_SUPERVISED`** | Local host desktop (`LocalDesktopBackend`) | **Fail-closed 30s approval** via `ComputerApprovalService` (`DEFAULT_APPROVAL_TIMEOUT_MS = 30_000L`). Every mutating action emits `computer_action_proposal` and **rejects automatically on timeout** (never auto-approves). |
| **`LOCAL_AUTONOMOUS`** | Local host desktop (`LocalDesktopBackend`) | Explicit opt-in autonomous local execution with optional TTL auto-expiration (`setLocalAutonomousTtlMs`) and strict local GUI application allowlist enforcement. |

### Latched Emergency Kill-Switch (`ComputerUseKillSwitch`)
- **Physical 8px Corner Failsafe**: During local host execution, moving the physical mouse cursor within **8 pixels** (`CORNER_FAILSAFE_MARGIN_PX = 8`) of any screen corner immediately latches the kill-switch (`TRIPPED`) and aborts execution.
- **Operator Controls**: Supports `trip(reason)`, `pause()`, `resume()`, and `reset()`. Once tripped, the latch remains active across all tool calls, API bridge actions, and macro replay steps until explicitly cleared via `/computer resume`, `POST /api/computer/resume`, or `POST /api/computer/control` (`resume`/`reset`).

### Safety Guardrails (`ComputerSafetyPolicy`)
- **Blocked Dangerous OS Hotkeys**: Canonicalizes modifier combinations and blocks `alt+ctrl+del`, `alt+ctrl+f1`..`alt+ctrl+f7`, `alt+ctrl+t`, `alt+f4`, `ctrl+esc+shift`, `super+l`, `super+r`, `super+space`, and `super+x`.
- **URL Scheme Guard**: Rejects `file://`, `javascript:`, `data:`, and `vbscript:` URLs across Computer Use and `BrowserUseTools`; permits only `http://`, `https://`, and `about:blank`.
- **App Launch Injection & Allowlist Guard**: Rejects shell metacharacters (`;`, `&`, `|`, `` ` ``, `>`, `<`, `$(`, CR/LF). In local modes (`LOCAL_SUPERVISED` / `LOCAL_AUTONOMOUS`), enforces a configurable executable allowlist (`notepad`, `calc`, `chrome`, `chromium`, `msedge`, `firefox`, `code`, `explorer`, `xterm`, `libreoffice`, `gedit`, `gnome-calculator`, `nautilus`, `textedit`, `calculator`, `safari`, `open`, etc.).
- **Rate Limiter & Loop Detector**: Enforces a sliding-window limit of **60 mutating actions/minute** (`DEFAULT_MAX_ACTIONS_PER_MINUTE`) and halts automation if the same action signature repeats **6 consecutive times** (`DEFAULT_MAX_IDENTICAL_ACTIONS`).
- **Per-Turn API Policy Enforcement**: Checks `TurnExecutionContext.current().getApprovalPolicy()`; under `READ_ONLY` or `FAIL_FAST`, mutating GUI and browser actions are blocked while read-only operations (`computer_screenshot`, `computer_window(action='list')`, `computer_inspect_ui`, `browser_snapshot`) remain allowed.

### Screen Redaction (`ScreenRedactor`) & Audit Trail (`computer_audit.jsonl`)
- **Sensitive Window Blackout**: Before screenshots are saved, broadcast, or sent to VLMs, `ScreenRedactor.redactSensitiveWindows()` paints solid black `[REDACTED]` boxes over any non-minimized window whose title or app name matches sensitive patterns (`1password`, `bitwarden`, `keepass`, `lastpass`, `keychain`, `credential`, `sign in`, `password`, `bank`, `authenticator`, `.env`).
- **Secret Text Masking**: `computer_type(..., secret=true)` formats overlay/log labels as `type(<N> chars)` via `ScreenRedactor.sanitizeTypeLabel()` and records `{{secret}}` in macros.
- **Structured JSONL Audit Log**: `ComputerApprovalService.logAudit()` appends every GUI action (`timestamp`, `epochMs`, `mode`, `backend`, `action`, `target`, `approved`, `status`, `detail`) to `<mkpro-data-dir>/computer_audit.jsonl` with sanitized targets—raw secrets are never written.

---

## 5. CLI Commands (`/computer`)

Manage backends, safety controls, window/UI inspection, and desktop/browser actions directly from the interactive terminal (`ComputerCommand`):

```bash
# Inspect mode, backend, SSH/Docker status, Xvfb state, kill-switch state, and last capture
/computer status [alias]

# Initialize remote SSH VM X11 desktop (:99) or local Docker desktop container
/computer init [alias]
/computer init docker [image] [container]

# Switch execution mode & backend
/computer mode <vm|docker|local_supervised|local_autonomous>

# Emergency kill-switch and operator pause/resume controls
/computer stop [reason]
/computer pause
/computer resume

# Desktop window list and Accessibility Tree / Set-of-Mark UI inspection
/computer windows [alias]
/computer inspect [alias]

# Capture an annotated 0..1000 grid screenshot (alias: /computer snap)
/computer screenshot [alias]

# Direct GUI & Browser actions
/computer click <normX> <normY> [alias]
/computer type <text>
/computer key <keyCombo>
/computer launch <command>
/computer open <url>
```

---

## 6. Real-Time Web UI & Hardened `/api/computer/*`

### Interactive `🖥️ Live VM / Desktop Viewport` Modal
Available from the header bar in both the **Academic Research View (`/`)** and **Classic View (`/classic`)**:
- **Real-Time WebSocket Events (`WebSocketSink`)**: Receives live server-pushed events without polling lag:
  - `computer_frame` (`frame_base64`, `action`, `diff_percent`, `mode`, `backend`, `width`, `height`, `ts`)
  - `computer_control_state` (`state`, `tripped`, `paused`, `mode`, `reason`, `ts`)
  - `computer_action_proposal` (`id`, `mode`, `backend`, `action`, `target`, `summary`, `ts`)
  - `computer_action_approved` / `computer_action_rejected` (`id`, `action`, `resolution`, `reason`, `ts`)
- **Safety & Inspection Bar**: Mode selector (`VM_ONLY`, `DOCKER`, `LOCAL_SUPERVISED`, `LOCAL_AUTONOMOUS`), inline **✓ Approve / ✕ Reject** approval bar for `LOCAL_SUPERVISED` proposals, **⏸ Pause / ▶ Resume**, **🛑 Emergency STOP**, **🔍 Inspect UI (SoM)**, and **⏺ Record Macro / ▶ Replay Macro** controls.
- **Direct Canvas Interaction**: Supports **Left / Double / Triple / Right / Middle Click**, **Move Only**, **click-and-drag (`🧲 Drag`)**, and **native mouse-wheel scrolling** directly on the rendered viewport image, plus quick URL, text typing, and key buttons.

### Hardened `/api/computer/*` REST Endpoints

All `/api/computer/*` endpoints return `Cache-Control: no-store` and enforce strict security checks in `RestApiHandler`:
- **Cross-Site Origin Protection**: Any cross-site `Origin` header is rejected immediately with `HTTP 403` on both reads and mutations.
- **Mutation Authentication**: `POST`/`PUT`/`DELETE` requests require either:
  1. A valid per-startup `X-MkPro-CSRF-Token` header (sent automatically by the Web UI),
  2. A valid `Authorization: Bearer <api-key>` or `x-api-key` header matching `ApiGatewayConfig`, or
  3. A same-host loopback request with no cross-site `Origin` header (for local `curl`/CLI workflows).

| Method | Endpoint | Body / Query | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/api/computer/status` | `?alias=default` | Returns mode, backend, SSH/Docker/Xvfb status, kill-switch state, `lastDiffPercent`, and `lastFrameBase64`. |
| `POST` | `/api/computer/init` | `{"alias": "default", "backend": "ssh\|docker", "image": "...", "container": "..."}` | Initializes SSH VM or Docker desktop backend, captures an initial frame, and returns status + `lastFrameBase64`. |
| `GET` / `POST` | `/api/computer/screenshot` | `?alias=default` or `{"alias": "default", "crop": "x1,y1,x2,y2"}` | Captures an annotated screenshot (optionally cropped) and returns status + `lastFrameBase64`. |
| `POST` | `/api/computer/action` | `{"alias": "default", "action": "...", ...}` | Dispatches a desktop/browser action and returns updated status + `lastFrameBase64`. |
| `POST` | `/api/computer/stop` | `{"reason": "..."}` | Trips the latched emergency kill-switch and broadcasts `computer_control_state` (`TRIPPED`). |
| `POST` | `/api/computer/resume` | `{}` | Clears kill-switch / pause state and broadcasts `computer_control_state` (`READY`). |
| `POST` | `/api/computer/control` | `{"command": "pause\|takeover\|resume\|stop\|reset", "reason": "..."}` | Fine-grained operator control state transitions (including human `takeover` and counter `reset`). |
| `GET` | `/api/computer/windows` | `?alias=default` | Lists visible desktop windows and bounds (read-only). |
| `POST` | `/api/computer/inspect` | `{"alias": "default"}` | Runs Desktop Set-of-Mark UI inspection and returns elements + annotated `lastFrameBase64`. |
| `GET` / `POST` | `/api/computer/macros` | `GET` lists macros; `POST` `{"action": "record_start\|record_stop\|list\|replay", "name": "...", "variables": {...}}` | Manages macro recording, listing, and parameterized replay. |
| `POST` | `/api/computer/approve` | `{"id": "cu-..."}` | Approves a pending `LOCAL_SUPERVISED` action proposal. |
| `POST` | `/api/computer/reject` | `{"id": "cu-...", "reason": "..."}` | Rejects a pending `LOCAL_SUPERVISED` action proposal. |

Supported `action` values for `POST /api/computer/action`:
`mode`, `click`, `double_click`, `triple_click`, `right_click`, `middle_click`, `move`, `drag`, `mouse_down`, `mouse_up`, `type`, `key`, `scroll`, `launch`, `wait`, `window_focus`, `window_minimize`, `window_maximize`, `window_restore`, `open_url`.

#### Example `curl` Workflow
```bash
# 1. Initialize an isolated Docker desktop container (or omit backend for SSH VM :99)
curl -X POST http://localhost:8080/api/computer/init \
  -H "Content-Type: application/json" \
  -d '{"backend": "docker"}'

# 2. Inspect visible UI controls (Desktop Set-of-Mark)
curl -X POST http://localhost:8080/api/computer/inspect \
  -H "Content-Type: application/json" \
  -d '{"alias": "default"}'

# 3. Click normalized (500, 320) or Desktop SoM element_id
curl -X POST http://localhost:8080/api/computer/action \
  -H "Content-Type: application/json" \
  -d '{"action": "click", "x": 500, "y": 320}'

# 4. Trigger Emergency STOP (or resume)
curl -X POST http://localhost:8080/api/computer/stop \
  -H "Content-Type: application/json" \
  -d '{"reason": "Operator halt"}'
```

---

## 7. Anthropic `computer_20250124` & OpenAI `computer_use_preview` Protocol Bridge

`ComputerUseProtocolBridge` (`com.mkpro.api.protocol.ComputerUseProtocolBridge`) integrates standard external Computer Use protocols into the **v7 API Gateway** (`AnthropicMessagesAdapter` and `OpenAiResponsesAdapter`):

### Bidirectional Wire Mapping
- **Anthropic Messages API (`computer_20250124` & `computer_20241022`)**:
  - Translates pixel coordinates (`display_width_px` × `display_height_px`, default `1280×800`) ↔ mkPro normalized `[0..1000]` coordinates (`translateAnthropicToCanonical` / `translateCanonicalToAnthropic`).
  - Maps `screenshot`, `left_click`, `double_click`, `triple_click`, `right_click`, `middle_click`, `mouse_move`, `left_click_drag`, `left_mouse_down`, `left_mouse_up`, `type`, `key`, `scroll`, `wait`, and `cursor_position`.
- **OpenAI Responses API (`computer_use_preview`)**:
  - Translates `computer_call` / `computer_call_output` items and pixel coordinates (`display_width` × `display_height`) ↔ mkPro canonical normalized actions (`translateOpenAiToCanonical` / `translateCanonicalToOpenAi`).
  - Maps `screenshot`, `click`, `double_click`, `move`, `drag` (`path` points), `scroll` (`scroll_x`/`scroll_y` pixel deltas ↔ wheel clicks), `type`, `keypress` (`keys` array), and `wait` (`duration_ms`).

### `:passthrough` Client-Yield & Sandbox Execution
- **Seamless `:passthrough` Support**: When a client declares a `computer_20250124`, `computer_20241022`, or `computer_use_preview` tool in a `:passthrough` API Gateway request, `ComputerUseProtocolBridge.toClientToolDefinition()` synthesizes a complete JSON Schema so `ClientYieldToolBridge` yields native `tool_use` (Anthropic) or `computer_call` (OpenAI Responses) payloads back to the caller and accepts client-provided screenshots in subsequent `tool_result` / `computer_call_output` turns.
- **Safety-Enforced Sandbox Execution**: `executeAnthropicAction()` and `executeOpenAiAction()` allow direct server-side execution against `VmDesktopSandbox` while enforcing `ComputerSafetyPolicy` (including per-turn `READ_ONLY`/`FAIL_FAST` policies and dangerous hotkey blocking) and `ComputerUseKillSwitch`.
