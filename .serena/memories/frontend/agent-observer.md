# Agent observer (Observer skills' live watcher)

Code: `app.main.data.workspace.ai-panel` (watcher, semantic tick, Fix it now), fixed rules in `app.common.agent.read/audit-violations`, combined list in `refs/ai-panel-violations`.

- Two tiers. The fixed scan (`audit-violations`) re-runs on every commit while the panel is open. The semantic tick (Observer skills with `:detect "model"`, today only `penpot-rename-layers`) sends the dirty shapes to the helper model after 4 s idle, one request in flight at most. Its flags carry `:semantic true` and show with ✦.
- The tick sends only shapes a fixed rule cannot settle: `model-check-filters` maps a rule to a predicate (`layer-naming` → `car/layer-name-needs-model?`). Default names, HTML element or role names, PascalCase names (accepted on any layer, user decision 2026-12-18), text layers (Penpot names them after their content), component shapes and top-level boards never reach the model, and a verdict on them is dropped. Sending them made the model flag valid names (issue: observer false positives). Widen the fixed rule rather than the prompt when a valid name gets flagged.
- Every dirty id the tick takes counts as evaluated, sent or not: that is how a fixed or renamed shape loses its old ✦ flag. Keep that when changing what is sent.
- Fix it now: a ✦ flag is a model's opinion, so its message asks the agent to propose and wait for approval; only fixed-rule flags are applied directly. `penpot-rename-layers` itself forbids renaming a deliberate name without review.
- Model calls here obey `mem:frontend/agent-opt-out`.
