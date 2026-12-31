# Multi-Sandbox Fleet Management

`mkpro` supports managing a fleet of isolated **SSH VMs (`SSH_VM`)**, **Docker Desktop containers (`DOCKER`)**, and the built-in **Local Host (`LOCAL`)** simultaneously. Multiple users and parallel AI specialist agents can run shell commands, SFTP transfers, and GUI Computer Use sessions across different sandboxes at the same time without credential bleed, state collision, or viewport cross-talk.

---

## 1. Architecture & Isolation

`SandboxManager` (`com.mkpro.infra.sandbox.SandboxManager`) coordinates the fleet by pairing persistent profiles in `SandboxRegistry` with isolated per-sandbox runtimes in `DesktopBackendPool` and isolated SSH transports in `SshSessionManager`.

```mermaid
graph LR
    Entry["CLI (/sandbox, /ssh, /exec, /computer)<br/>Multi-Agent Tools & Parallel Fan-Out<br/>REST (/api/sandboxes/*) & Web UI"] --> Mgr["SandboxManager<br/>(Active Routing • Virtual-Thread Fan-Out & Health)"]
    Mgr --> Reg["SandboxRegistry<br/>(&lt;configDir&gt;/sandboxes.yaml)"]
    Mgr --> Vault["CentralMemory<br/>(AES-GCM sandbox_vault)"]
    Mgr --> Pool["DesktopBackendPool<br/>(Per-Sandbox SandboxRuntime)"]
    Pool --> RT1["SandboxRuntime [prod-vm]<br/>SshX11Backend • DesktopSessionState • ReentrantLock"]
    Pool --> RT2["SandboxRuntime [qa-docker]<br/>DockerDesktopBackend • DesktopSessionState • ReentrantLock"]
    Pool --> RT3["SandboxRuntime [local]<br/>LocalDesktopBackend • DesktopSessionState • ReentrantLock"]
    RT1 --> SSH["SshSessionManager<br/>(Isolated new JSch() per Session)"]
```

### Key Isolation Guarantees
- **Three Sandbox Types (`SandboxType`)**:
  - `SSH_VM` — Remote Linux/Ubuntu hosts over persistent SSH/SFTP with optional X11 desktop (`Xvfb` + `openbox`).
  - `DOCKER` — Isolated local Docker desktop containers (`docker exec -e DISPLAY=:99 <container>`, default image `dorowu/ubuntu-desktop-lxde-vnc`, default container `mkpro-<id>`).
  - `LOCAL` — Always-available built-in `"local"` host profile (`LocalDesktopBackend` + local `ShellExecutor`).
- **Per-Sandbox `SandboxRuntime`**: Each sandbox ID maps to its own `SandboxRuntime` containing its `SandboxProfile`, dedicated `DesktopBackend`, isolated `DesktopSessionState` (last screenshot, pixel diff %, dimensions, `DISPLAY`, `ComputerUseMode`, and Desktop SoM `[1..N]` element cache), and a dedicated **`ReentrantLock`**. Concurrent threads driving separate sandboxes never block or overwrite each other's frames or UI element maps.
- **Per-Session `JSch` Isolation**: `SshSessionManager.connect(...)` instantiates a fresh `new JSch()` per SSH session rather than sharing a global identity store, preventing cross-host key bleed and `"Too many authentication failures"` across multi-VM fleets.
- **Target Resolution Precedence (`SandboxManager.resolveSandboxId`)**:
  1. Explicit `sandbox` / `alias` / `sessionAlias` argument on the tool or command
  2. Per-turn `TurnExecutionContext.current().getSandboxId()` (bound via agent affinity or parallel task)
  3. Global `activeSandboxId` (set via `/sandbox use <id>`, `sandbox_use`, or `POST /api/sandboxes/{id}/use`)
  4. `"default"`
- **Java 21 Virtual-Thread Concurrency**: Startup `autoConnect`, multi-target command execution (`execOnMany`), and fleet-wide health checks (`checkAllHealth`) execute concurrently on virtual threads (`Executors.newVirtualThreadPerTaskExecutor()`).

---

## 2. Persistence & Security

### Non-Secret Registry (`<configDir>/sandboxes.yaml`)
`SandboxRegistry` stores fleet metadata in OS-standard config locations:
- **Windows**: `%APPDATA%\mkpro\sandboxes.yaml`
- **Linux / macOS**: `$XDG_CONFIG_HOME/mkpro/sandboxes.yaml` (or `~/.config/mkpro/sandboxes.yaml`)

Example `sandboxes.yaml`:
```yaml
version: 1
activeSandbox: staging-vm
sandboxes:
  - id: staging-vm
    name: Staging Ubuntu VM
    type: SSH_VM
    host: 10.0.1.42
    port: 22
    username: ubuntu
    authType: KEY_FILE
    privateKeyPath: ~/.ssh/staging_ed25519
    secretRef: vault:staging-vm
    display: ":99"
    defaultWorkdir: /opt/app
    tags: [staging, linux, web]
    autoConnect: true
  - id: qa-gui
    name: QA Docker Desktop
    type: DOCKER
    dockerImage: dorowu/ubuntu-desktop-lxde-vnc
    containerName: mkpro-qa-gui
    display: ":99"
    tags: [qa, gui]
    autoConnect: false
```

### Secret Hygiene & Encrypted `sandbox_vault`
- **Zero Plaintext Secrets in YAML**: `SandboxRegistry.save()` writes atomically (temp file + `ATOMIC_MOVE` with `REPLACE_EXISTING` fallback) and runs `assertNoPlaintextSecrets(...)` before writing, rejecting any payload containing PEM private key headers (`-----BEGIN ... PRIVATE KEY-----`) or secret keys (`password`, `passphrase`, `privateKeyContent`, `private_key_content`, `encryptedPassword`, `encryptedPassphrase`, `encryptedPrivateKeyContent`).
- **Strict Sandbox IDs**: IDs must match `^[a-zA-Z0-9._-]+$` and cannot contain `..`.
- **AES-GCM `sandbox_vault`**: `SandboxSecretBundle` (`password`, `passphrase`, `privateKeyContent`) is serialized and encrypted with **AES-GCM** (`CredentialCipher`) inside `CentralMemory`'s `sandbox_vault` MapDB store (`StoreKeys.SANDBOX_VAULT`). `SandboxSecretBundle.toString()` never logs secret values.
- **Environment Variable References**: Setting `secretRef: env:MY_SSH_PASSWORD` (or `--secret-ref env:MY_SSH_PASSWORD`) reads the SSH password from the environment at connect time without storing it in YAML or the vault.
- **Automatic Legacy Migration**: On startup (`SandboxManager.initialize`), `SandboxRegistry.migrateLegacyDefault(...)` idempotently migrates any legacy single-host `ssh_sandbox_config` (`"default"` or saved alias) from `CentralMemory` into `sandboxes.yaml` (tagged `legacy-migrated`) and `sandbox_vault`.

---

## 3. CLI Reference (`/sandbox`) & Command Integration

### `/sandbox` Subcommands

| Command | Description |
| :--- | :--- |
| `/sandbox` *(or `list`, `ls`, `status`)* | List all registered sandboxes (+ built-in `local`) with active `*` marker, type, host/container, tags, and connection status. |
| `/sandbox add ssh <id> <host> <user> [options]` | Register or update an `SSH_VM` sandbox and encrypt any provided secrets in `sandbox_vault`. |
| `/sandbox add docker <id> [options]` | Register or update a `DOCKER` desktop sandbox. |
| `/sandbox use <id>` | Switch the active default sandbox (persisted in `sandboxes.yaml`). |
| `/sandbox connect <id\|all>` | Connect one sandbox or all registered sandboxes. |
| `/sandbox disconnect <id\|all>` | Disconnect an SSH session, stop a Docker container, or disconnect all active sandboxes. |
| `/sandbox remove <id>` *(aliases: `rm`, `delete`)* | Disconnect, evict runtime, delete profile from `sandboxes.yaml`, and purge `sandbox_vault` secrets. Built-in `local` cannot be removed. |
| `/sandbox health [id]` | Probe connectivity, reachability, round-trip latency (`ms`), and X11 display readiness for one sandbox or all sandboxes concurrently. |
| `/sandbox exec <id\|all\|tag:...> <command...>` | Execute a shell command on one sandbox or concurrently across `all`, `tag:<tag>`, or comma-separated IDs (e.g., `box-a,box-b`). |
| `/sandbox help` | Show subcommand usage. |

#### Exact Flags for `/sandbox add`
Both `--flag value` and `--flag=value` forms are supported:
- **`/sandbox add ssh <id> <host> <user>`**: `--port <22>`, `--key <path>` *(alias `--private-key`)*, `--password <pwd>` *(alias `--pass`)*, `--passphrase <phrase>`, `--display <:99>`, `--workdir <dir>`, `--tags <a,b>`, `--name <label>`, `--notes <text>`, `--secret-ref <vault:id|env:VAR>`, `--autoconnect` *(alias `--auto-connect`)*.
- **`/sandbox add docker <id>`**: `--image <imgName>` *(default `dorowu/ubuntu-desktop-lxde-vnc`)*, `--container <name>` *(default `mkpro-<id>`)*, `--display <:99>`, `--workdir <dir>`, `--tags <a,b>`, `--name <label>`, `--notes <text>`, `--autoconnect` *(alias `--auto-connect`)*.

```bash
# Register SSH VMs and a Docker sandbox
/sandbox add ssh prod-1 10.0.1.10 ubuntu --key ~/.ssh/prod_ed25519 --workdir /srv/api --tags prod,api --autoconnect
/sandbox add ssh prod-2 10.0.1.11 ubuntu --key ~/.ssh/prod_ed25519 --workdir /srv/api --tags prod,api
/sandbox add docker qa-gui --image dorowu/ubuntu-desktop-lxde-vnc --display :99 --tags qa,gui

# Connect, verify health, switch active target, and fan-out commands
/sandbox connect all
/sandbox health
/sandbox use prod-1
/sandbox exec tag:prod "hostname && uptime"
/sandbox exec prod-1,qa-gui "uname -a"
```

### Active Sandbox Integration with `/ssh`, `/exec`, and `/computer`
- **`/ssh`**: Uses `activeSandboxId` as the default alias for `/ssh <command>`, `/ssh disconnect`, `/ssh transfer`, and `/ssh connect` (falling back to `"default"` if active is `"local"`). Running `/ssh connect` automatically syncs the profile and password into `SandboxRegistry` and `sandbox_vault`.
- **`/exec <command>`**: Routes directly to the active sandbox — runs inside the active `DOCKER` container if running, runs locally if active is `LOCAL`, or runs on the active `SSH_VM` session (honoring `defaultWorkdir`), falling back to local shell when no remote session is connected.
- **`/computer`**: Defaults the target sandbox on `status`, `init`, `screenshot`, `windows`, `inspect`, `click`, `type`, `key`, and `launch` to `activeSandboxId`, and reports `Active Sandbox` + `target=<sandbox_id>` in `/computer status`.

---

## 4. Multi-Agent Tools & Parallel Sandbox Affinity

### `SandboxTools` (6 ADK Tools)
Registered in `ToolRegistry` under `sandbox` / `sandbox_tools` (and each individual tool name), and enabled by default in `teams/default.yaml` for **`Coder`**, **`SysAdmin`**, **`Tester`**, **`DevOps`**, and **`UbuntuOps`**.

| Tool | Parameters | Description |
| :--- | :--- | :--- |
| `sandbox_list` | *(none)* | Lists all profiles with `id`, `name`, `type`, `endpoint`, `display`, `workdir`, `tags`, `connected`, `active`, and `active_sandbox`. |
| `sandbox_connect` | `sandbox` *(or `id`, opt)* | Connects a saved SSH VM, Docker, or Local sandbox using its profile and encrypted vault credentials. |
| `sandbox_disconnect` | `sandbox` *(or `id`, opt)* | Disconnects an active SSH session or stops a Docker desktop sandbox. |
| `sandbox_use` | `sandbox` *(or `id`, req)* | Switches the active default sandbox. |
| `sandbox_exec` | `command` *(req)*, `target` *(or `sandbox`/`id`, opt)*, `timeout_seconds` *(default `30`)* | Runs a shell command on one sandbox or concurrently across `all`, `tag:<tag>`, or comma-separated IDs. Blocked when `ApprovalPolicy.READ_ONLY` is active. |
| `sandbox_health` | `sandbox` *(or `id`, opt)* | Probes a single sandbox or all sandboxes concurrently for connection, reachability, latency, and X11 display readiness. |

> `SshTools` (`ssh_exec`, `ssh_file_transfer`, etc.) and `ComputerUseTools` (`computer_*`) also accept a `sandbox` parameter (resolution order: `sandbox` → `alias` → `sessionAlias` → `SandboxManager.resolveSandboxId(null)`).

### Dynamic `── AVAILABLE SANDBOXES ──` Context
Whenever at least one sandbox beyond the built-in `local` profile is registered, `AgentManager.buildAvailableSandboxesContext()` automatically appends a compact `── AVAILABLE SANDBOXES ──` summary block to sub-agent instructions listing each sandbox's ID, `[active]` badge, type, connection state, tags, and endpoint so specialists know which targets exist without extra discovery calls.

### Static Agent Affinity (`AgentDefinition.sandbox`)
Bind a specialist agent to a default sandbox in your team YAML (`teams/*.yaml`):

```yaml
agents:
  - name: UbuntuOps
    sandbox: prod-1
    tools: [ssh, shell, file_read, file_write, computer_use, browser_use, sandbox_tools]
```

Whenever `UbuntuOps` is invoked via Coordinator delegation, direct dispatch, or parallel fan-out (without a per-task override), `AgentManager` automatically binds its turn context to `prod-1`.

### Parallel Fan-Out Affinity (`ask_parallel_agents`) & Context Forking
The Coordinator can dispatch concurrent specialists to distinct sandboxes in a single `ask_parallel_agents` call using `"sandbox"` in `tasks_json` (or `sandbox_1` / `sandbox_2` / `sandbox_3`):

```json
{
  "tasks_json": "[{\"agent\":\"UbuntuOps\",\"instruction\":\"Check nginx logs and service status\",\"sandbox\":\"prod-1\"},{\"agent\":\"Tester\",\"instruction\":\"Open the staging UI and capture a screenshot\",\"sandbox\":\"qa-gui\"}]"
}
```

For every parallel or affinity-bound sub-agent, `AgentManager` calls **`TurnExecutionContext.forkForSubAgent(targetSandboxId)`**:
- **Shared with parent**: `requestId`, `sessionId`, `approvalPolicy`, token usage accumulators, initial `mediaParts`, `toolsUsed`, `modifiedFiles`, `cancelled` flag, and `liveEventSink`.
- **Isolated per child**: dedicated `sandboxId` (overriding `resolveSandboxId` only on that worker's execution) and an isolated `inLoopMediaParts` sliding window (`MAX_IN_LOOP_MEDIA_PARTS = 2`), guaranteeing concurrent agents never mix sandbox targets or post-action screenshots.

---

## 5. REST API (`/api/sandboxes/*`) & Web UI

### REST API Endpoints
Exposed alongside the Web UI (`--web`). Protected by the same `authorizeComputerRequest` security layer as `/api/computer/*`: cross-site `Origin` headers are rejected with HTTP `403`, and mutating requests (`POST`, `DELETE`) require a valid `X-MkPro-CSRF-Token`, Bearer / `x-api-key` matching `ApiGatewayConfig`, or a loopback origin without a cross-site `Origin`.

| Method | Endpoint | Description |
| :--- | :--- | :--- |
| `GET` | `/api/sandboxes` | List all sandboxes as safe DTOs (`connected`, `active`, `has_secret`, `endpoint`, `effectiveContainerName`; secrets never returned) + `active_sandbox`. |
| `POST` | `/api/sandboxes` | Create or update an `SSH_VM`, `DOCKER`, or `LOCAL` profile. Encrypts optional `password`, `passphrase`, `private_key_content`/`privateKeyContent` into `sandbox_vault`. Pass `"connect": true` to save and connect in one request. |
| `GET` | `/api/sandboxes/health` | Probe connectivity, latency, and X11 display readiness across all sandboxes concurrently. |
| `POST` | `/api/sandboxes/exec` | Execute `command` on `target` (`<id>`, `all`, `tag:<tag>`, or comma-separated IDs) with optional `timeout_seconds` (default `30`). |
| `GET` | `/api/sandboxes/{id}` | Fetch the safe DTO for a single sandbox. |
| `DELETE` | `/api/sandboxes/{id}` | Disconnect, evict runtime, delete profile, and purge `sandbox_vault` secrets (rejects `local` with HTTP `400`; switches active to `local` if the active sandbox was deleted). |
| `POST` | `/api/sandboxes/{id}/connect` | Connect an SSH VM, start/attach a Docker container, or ready the Local runtime. |
| `POST` | `/api/sandboxes/{id}/disconnect` | Disconnect an SSH session or stop a Docker container. |
| `POST` | `/api/sandboxes/{id}/use` | Set `{id}` as the active default sandbox. |
| `GET` | `/api/sandboxes/{id}/health` | Probe a single sandbox's health. |

```bash
# List fleet
curl http://localhost:8080/api/sandboxes

# Register & connect a Docker desktop sandbox
curl -X POST http://localhost:8080/api/sandboxes \
  -H "Content-Type: application/json" \
  -d '{"id":"qa-gui","type":"DOCKER","dockerImage":"dorowu/ubuntu-desktop-lxde-vnc","tags":["qa","gui"],"connect":true}'

# Fan-out command across all sandboxes tagged "prod"
curl -X POST http://localhost:8080/api/sandboxes/exec \
  -H "Content-Type: application/json" \
  -d '{"target":"tag:prod","command":"uptime","timeout_seconds":20}'

# Check fleet health
curl http://localhost:8080/api/sandboxes/health
```

### Web UI (Academic View `/` & Classic View `/classic`)
- **📦 Multi-Sandbox Fleet Manager Modal**: Open via the top-bar `📦 Sandbox` button. Displays the active sandbox badge, full fleet list with status indicators, tags, endpoints, and per-sandbox actions (**`★ Use`**, **`Connect`** / **`Disconnect`**, **`🩺 Health`**, **`🖥️ Viewport`**, **`🗑️ Delete`**), fleet-wide **`🩺 Check All Health`**, and a collapsible **`➕ Add / Update Sandbox Profile`** form supporting SSH VM (`PASSWORD`, `KEY_FILE`, `KEY_CONTENT`) and Docker Container profiles.
- **⚡ Fleet Quick-Exec**: Built into the Fleet Manager modal with a dynamic target selector (`Active`, `all`, every `tag:<tag>`, and each sandbox ID), command bar, and live output pane backed by `POST /api/sandboxes/exec`.
- **🖥️ Live Viewport Sandbox Switcher**: The `🖥️ VM Screen` modal includes a target sandbox dropdown (`vmScreenSandboxSelect`) showing active (`★`) and connection (`●`/`○`) indicators. Switching sandboxes loads `/api/computer/status?sandbox=<id>`, and the WebSocket handler (`handleComputerFrameWsEvent`) filters incoming `computer_frame` broadcasts by `sandbox_id` so simultaneous agent activity on other sandboxes never overwrites the currently viewed screen.
