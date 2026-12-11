# TRYST — AI-Assisted Diagnostics & Resolution Framework

## 1. Purpose

TRYST must not merely report that an operation failed. Every failure that reaches a user
surface must answer:

1. What happened (in plain language)?
2. What is the most likely root cause?
3. What evidence supports that diagnosis?
4. Which resolution options exist?
5. Which option is recommended?
6. Can the user apply it directly — and was the fix actually verified?

The framework turns TRYST from a passive error reporter into a collaborative engineering
environment. The AI Connectivity Test is the first fully implemented use case; the
framework is designed for reuse by provider/model discovery, inference, the execution
environment, harnesses, repositories, Git, sandboxes, task execution/recovery, resources
and build operations.

## 2. Layer map

| Layer | Bundle / package | Responsibility |
|---|---|---|
| Contracts | `eu.kalafatic.tryst.domain.diagnostics` | `Diagnostic`, `DiagnosticEvidence`, `ResolutionAction`, enums (`DiagnosticCategory`, `DiagnosticSeverity`, `RootCauseConfidence`, `ResolutionRisk`, `ResolutionActionType`, `DiagnosticStatus`) |
| Deterministic rules | `AiDiagnosticRules`, `GeneralDiagnosticRules` | Decide the diagnosis from facts only. No UI, no side effects. |
| Engine | `DiagnosticEngine` | Highest-priority applicable rule wins; explicit `UNKNOWN` fallback. A failing rule cannot break diagnosis. |
| Resolution execution | `ResolutionActionExecutor`, `AiResolutionActionExecutor` | Performs approved actions through the existing provider registry / resolver / configuration service. Separate from diagnosis. |
| Service | `DiagnosticService` | Diagnose → persist lifecycle → execute approved action. |
| Persistence | `DiagnosticRepository` (domain) → `SqliteDiagnosticRepository` (infrastructure), schema V23 `diagnostics` | Occurrence, evidence summary, recommended action and resolution history. |
| AI explanation (optional) | `AiDiagnosticExplainer` | Interprets the deterministic diagnosis and answers follow-up questions. Never the source of truth; returns empty when no provider is usable. |
| UI | `eu.kalafatic.tryst.ui.diagnostics.AiDiagnosticDialog` | Presentation and lifecycle states; approval prompts; verification rerun. |
| Wiring | `ApplicationLifecycleCoordinator` | Creates/registers the engine, service, executors and explainer; `TrystUiServices` exposes them. |

## 3. Diagnostic contract

`Diagnostic` carries: stable rule id, occurrence id, category, severity, title,
explanation, technical details, component, observed/expected state, root cause,
`RootCauseConfidence` (`CONFIRMED` / `PROBABLE` / `UNKNOWN`), evidence list, recommended
action id and the full action list, an approval requirement and a timestamp.

An assumption is never presented as a fact: rules that only observe a symptom report
`PROBABLE` or `UNKNOWN`.

## 4. Resolution contract

Every `ResolutionAction` declares: id, action type, title, description, expected effect,
risk (`LOW`/`MEDIUM`/`HIGH`), required permission, whether explicit confirmation is
mandatory, and parameters (provider/model).

Execution rules:

- nothing is applied silently — configuration-changing actions require explicit
  confirmation and are flagged `HIGH`/`MEDIUM` risk;
- actions are executed by an executor registered in `DiagnosticService`, not by the rules
  and not by the dialog;
- `ResolutionResult` reports success, whether a change was performed, and whether the
  failed operation must be re-run for verification;
- the caller re-runs the real operation (the AI Connectivity Test reruns real inference)
  and only that result may mark the diagnostic `RESOLVED`.

## 5. Lifecycle

```
DETECTED → (AWAITING_APPROVAL) → APPLYING → VERIFYING → RESOLVED | UNRESOLVED
```

The status and every transition are persisted and appended to the record's history.

## 6. AI Connectivity Test integration

On failure the page:

1. gathers facts (provider reachability, catalog discovery, provider-scoped model
   availability, model loading state, models available from the resolved provider and from
   other providers, the provider's technical response);
2. runs `DiagnosticEngine` (deterministic, works even when the provider is down);
3. persists the occurrence and opens `AiDiagnosticDialog`;
4. offers the recommended and alternative actions (select a provider-owned model, switch
   to the provider that owns the model, load the model when the provider supports explicit
   loading, refresh the catalog);
5. after an approved action, re-resolves the configuration and reruns real inference to
   verify the resolution.

For a configuration that pairs a provider with a model served by another provider, the
diagnosis is `AI_MODEL_BELONGS_TO_ANOTHER_PROVIDER` with `CONFIRMED` confidence: the
service is reachable, the model is absent from the resolved provider's catalog and present
in another provider's catalog. When the catalog is empty the diagnosis is
`AI_CATALOG_NOT_DISCOVERED`, and when a catalog model exists but the provider has not loaded
it the diagnosis is `AI_MODEL_NOT_LOADED` (with a one-click load).

Suggested replacement models are ordered by relevance: same engine family first, then
models whose name shares significant tokens with the requested identifier, then catalog
order. Name similarity is used only for *suggestion*; identifier resolution itself never
substitutes a different model.

The dialog bounds itself to the screen and scrolls its content vertically. The primary
actions (Apply Selected Solution, Re-run Verification, Ask AI, Close) live in the dialog
button bar, which is always visible regardless of the diagnosis length.

A provider that accepts the connection but does not answer within the configured timeout is
diagnosed as `AI_PROVIDER_TIMEOUT` with PROBABLE confidence. The explanation states that a
timeout is not proof of an unavailable model (a large model may still be loading), and the
resolution offers endpoint verification, retry, catalog refresh and — when the same model is
served by another provider — an approved provider switch.

The AI Connectivity Test detects a model that the provider has not loaded *before* sending
a request that is guaranteed to be rejected, and presents the `AI_MODEL_NOT_LOADED`
diagnosis with a one-click load. Applying it uses the provider's real lifecycle surface
(ENR: family load, falling back to the manager start API for installed-catalog models),
then re-runs real inference to verify the resolution. Model start requests use a dedicated
long timeout because loading a multi-gigabyte model can take minutes.

When a provider rejects loading the model (for example ENR's native loader supports only
`llama`, not Ollama-sourced `qwen3` artifacts), the failure triggers a fresh diagnosis
`AI_MODEL_LOAD_UNSUPPORTED` with CONFIRMED confidence. It recommends switching to a
provider that serves the same model. Providers expose one model under different identifiers
(ENR normalizes `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` to `Qwen-Qwen3-14B-GGUF:Q4_K_M`); the
conservative `ModelNameMatcher` (identical tag plus shared distinctive name tokens) is used
only to propose that switch, never to substitute a model automatically. The approved switch
is persisted in the unified configuration and verified by real inference through the new
provider.

## 7. Extension points

- Add a `DiagnosticRule` (stable id, priority, `applies`, `diagnose`) for a new subsystem
  and register it in the coordinator's rule list.
- Add a `ResolutionActionExecutor` for an automation the subsystem can perform safely and
  register it with `DiagnosticService`.
- Add UI entry points that build a `DiagnosticRequest` from observed facts and call
  `DiagnosticService.diagnoseAndRecord(...)`; reuse `AiDiagnosticDialog` for presentation.

## 8. Current limitations

- Automated resolution executors exist for AI provider/model actions only. Repository,
  Git, harness, sandbox, build and resource rules deliberately propose manual or retry
  actions; no destructive automation is performed.
- AI explanations depend on a reachable provider/model. They are optional and never block
  the deterministic diagnosis.
- The dialog is SWT/JFace code and is not exercised by headless automated tests; the
  domain contracts, rules, service and persistence are covered by tests.
