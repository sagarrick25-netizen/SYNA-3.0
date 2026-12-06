# Accessibility Automation Flow

Updated 2026-12-06.

## Task-level permission

`ActionApprovalManager` distinguishes ordinary task actions (`open_app`, inspect, tap, type, swipe, system navigation) from always-sensitive actions (calls, SMS, delete, purchase/payment, security changes). A task grant carries task ID, target-app hint, grant time, and expiry. It expires after the configured ten-minute task TTL; approvals time out after 90 seconds. Sensitive actions keep a separate prompt.

`CognitiveBrain` identifies common target app names and requests task authorization for automation-class requests before tool execution. `open_app` is also authorization-gated at `ToolRegistry.execute`, so an unclassified request cannot launch first and ask later. App names shown for approval are hints; the package returned by Android after launch is the authoritative target.

## Current window and action execution

`SynaAccessibilityService` stores expected target package only for the active task. Every inspect/action is synchronized and calls `acquireFreshRoot()`; the root is never reused across tool calls. A missing root is retried for up to four seconds. A temporary SYNA window is allowed only during that bounded transition; a different external package is rejected immediately. The service never acts on SYNA's own view when a task expects another app.

`dumpScreenElements` returns only current visible node descriptions/bounds for the current call. Click and text actions use fresh nodes. `typeText` captures the original tree before text mutation. `submit_search` prefers the focused editor's Android IME-enter action and falls back only to a fresh accessible Search/Submit/Go node; it waits boundedly and verifies a changed target window with the query visible. Coordinate gestures wait for platform completion, then compare the resulting UI tree. Results include `accepted`, `verified`, `state`, package and latency. An accepted Android API call without evidence of resulting UI change is `unverified` and not `ok`.

## Task identity and cleanup

Task ID is created by `CognitiveBrain`, passed to `ToolRegistry`, and attached to accessibility diagnostic records. `releaseTask()` revokes authorization and clears the expected package in a `finally` path. Action diagnostics include accepted/verified status and latency, not screen contents.

## Known limitations

UI-tree change is a generic best-effort verification, not proof of semantic success in every app. The prompt instructs the agent to inspect results before choosing an actual result; playback is reported only if YouTube exposes accessible play/pause controls. App loading timing, gesture behavior and the full “YouTube open → Search → enter text → result → playback” acceptance scenario require physical-device testing. No success claim should be made for unverified/not-observable states.
