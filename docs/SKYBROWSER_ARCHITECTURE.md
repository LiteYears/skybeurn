# SkyBrowser AI — Hybrid Architecture

**App Name:** SkyBrowser  
**Base Repository:** `LiteYears/GoufyBrowser`  
**Branch:** `feature/skybrowser-ai-agent` (branched from `feature/ai-hybrid-shizuku` at `519be87f`)

## Architecture Overview

```mermaid
flowchart TD
    U["User Chat / Live Sheet"] --> A["AI Agent Core (AiProviderClient)"]
    A --> P["Task Planner + Persistent State (AgentTaskRunner + TaskCheckpointStore)"]
    P --> R["Hybrid Action Router (HybridActionRouter)"]
    R --> W["Browser Agent (BrowserAutomationEngine)"]
    R --> S["Shizuku Device Agent (ShizukuDeviceAgent)"]
    W --> D["WebView / DOM / JS (DomObserver)"]
    W --> G["Visual Grounding (VisionEngine)"]
    S --> B["Shizuku Binder Service (ShizukuConnection)"]
    B --> OS["Android System APIs"]
    D --> V["Observation Engine"]
    OS --> V
    V --> C["Result Verification (ResultVerifier)"]
    C --> P
    C --> A
    A --> U
    P --> N["Background Service (AgentForegroundService)"]
```

## Module Map (`de.baumann.browser.ai`)

| Blueprint Module | Implementation |
| --- | --- |
| `browser-core` | Existing `BrowserActivity` + `NinjaWebView` + `BrowserTabBridge` |
| `ai-agent` | `agent/AiProviderClient.kt`, `agent/AgentPromptPolicy.kt`, `agent/AgentConfigStore.kt` |
| `agent-runtime` | `runtime/AgentTaskRunner.kt`, `runtime/TaskCheckpointStore.kt`, `runtime/AgentForegroundService.kt`, `SkyBrowserApp.kt` |
| `web-automation` | `browser/DomObserver.kt`, `browser/BrowserAutomationEngine.kt`, `browser/BrowserTabBridge.kt` |
| `shizuku-bridge` | `shizuku/ShizukuConnection.kt` (Binder lifecycle, permissions, UID 0/2000 detection) |
| `device-agent` | `shizuku/ShizukuDeviceAgent.kt` (allow-listed Android operations, no arbitrary shell) |
| `vision-engine` | `vision/VisionEngine.kt` (viewport screenshots + Set-of-Mark overlays) |
| `verification` | `verification/ResultVerifier.kt` (DOM & device postcondition checks) |
| `agent-ui` | `ui/AgentBottomSheetDialog.kt`, `ui/AgentSettingsDialog.kt`, `ui/AgentAdapters.kt`, `ui/AgentOverlayBinder.kt` |

## Security Model

1. **No arbitrary shell or model-generated JS**: Only typed, allow-listed actions are routed. DOM arguments are escaped via `JSONObject.quote()`.
2. **Mandatory local confirmation**: `CHANGE_APPROVED_SETTING` always requires explicit user approval via the inline approval card — the model cannot bypass `DeviceCapabilityPolicy`.
3. **Sensitive data redaction**: Password, OTP, and payment card fields are excluded from DOM snapshots and masked in step logs.
4. **Prompt-injection fencing**: Page content is wrapped inside `<untrusted_page_data>...</untrusted_page_data>` and explicitly treated as untrusted data.
5. **URL & package validation**: Blocks non-`http`/`https` schemes (e.g., `javascript:`, `file:`) and validates Android package names before execution.

## AI Provider Configuration

Defaults to **NVIDIA NIM** (`https://integrate.api.nvidia.com/v1`, `meta/llama-3.3-70b-instruct`), with one-tap presets for **OpenAI** and any **Custom OpenAI-compatible** endpoint (Ollama, vLLM, LM Studio, OpenRouter, etc.). Supports structured tool calling and SSE streaming with automatic non-streaming fallback.

## Background Execution

Enabled by default and toggleable in **SkyBrowser AI Settings**. `AgentForegroundService` runs with `foregroundServiceType="dataSync"` and provides a live ongoing notification with **Pause / Resume** and **Stop** actions.
