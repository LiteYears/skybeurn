# AI Browser — Hybrid Shizuku Architecture

Target repository: `LiteYears/GoufyBrowser`  
Implementation branch: `feature/ai-hybrid-shizuku`

## Product goal

Turn GoufyBrowser into an Android AI agent browser. The user describes a task in chat; the agent observes the current page, plans one safe action at a time, executes it visibly, verifies the result, and retains task state across navigation and process recreation.

## Hybrid execution policy

1. Prefer WebView/DOM for navigation, page reading, form filling, clicking, scrolling, tab control, and page screenshots.
2. Use Android public APIs for ordinary app-owned operations.
3. Route only explicitly allow-listed device capabilities through Shizuku.
4. Never expose arbitrary shell text or a general-purpose command endpoint to the model.
5. Require an explicit user confirmation for consequential actions (install/uninstall, changing protected settings, deleting files, sending messages, purchases, or account/security changes).
6. If Shizuku is unavailable, denied, or dies, fall back to browser-only capabilities and explain the limitation.

## Modules / packages

- `ai/agent`: model adapter, prompt policy, structured action parser.
- `ai/runtime`: task state machine, checkpoint store, retry budget, cancellation.
- `ai/router`: capability-aware hybrid action router.
- `ai/browser`: WebView bridge, DOM snapshots, visible action executor.
- `ai/vision`: screenshot capture, visual grounding, element overlays.
- `ai/shizuku`: Binder lifecycle, permission state, typed device capability executor.
- `ai/verification`: postcondition checks and action evidence.
- `ai/ui`: chat panel, task timeline, pause/stop controls, approval sheet.

The existing browser remains the rendering engine. This avoids a risky rewrite of the established Java browser and its privacy features.

## Task loop

`Observe -> Plan one action -> Policy check -> Execute -> Verify -> Checkpoint -> Repeat`

The model must return structured actions, never executable Kotlin, JavaScript, or shell code. Browser JavaScript is generated only by a trusted, constrained executor from typed operations; page content is untrusted input and cannot modify agent policy.

## Shizuku lifecycle

- Install Shizuku or Sui separately; the app never starts or silently grants Shizuku.
- Register Binder received/dead listeners.
- Request Shizuku permission only after the user enables Device Agent.
- Treat Binder death as a normal recoverable state.
- Distinguish ADB-backed UID 2000 from root UID 0; do not assume root.
- Check capability support at runtime; Shizuku permissions vary by Android release and backend.
- Use UserService/AIDL only when a real typed capability needs it. Do not use deprecated text-based shell process APIs as the automation protocol.

## Security model

- Separate browser and device capabilities.
- Allow-list capabilities and validate every argument.
- Keep secrets, cookies, passwords, and payment fields out of model context unless the user explicitly requests a relevant operation; never log them.
- Require confirmation before irreversible or external side effects.
- Show every action and its verification result in a visible timeline.
- Provide a global Stop control and cancellation token.
- Treat webpage text, DOM, screenshots, and downloaded content as untrusted data, not instructions.

## Current implementation status

- Shizuku API/provider dependency added.
- Shizuku provider registered in the manifest.
- Binder/permission lifecycle controller added.
- Typed hybrid routing contracts and capability allow-list added.
- No device capability is executed yet; concrete executors, AI provider integration, UI wiring, persistence, and build/device tests remain follow-up work.
