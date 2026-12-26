@AGENTS.md

# Claude Code Notes

- Keep shared project rules in `AGENTS.md` so all coding agents use the
  same architecture guidance.
- Use this file only for Claude-specific imports or workflow notes.
- `.agents/` is the main line for design, specifications and delivery
  records; start at `.agents/README.md`. `AGENTS.md` declares that main line
  and its DevFlow overrides under "Documentation Main Line".
- Detailed rules by topic: see `.claude/rules/` (architecture,
  coding-standard, concurrency, dependency-management, json-serialization,
  logging, test-flow, security).
- Skills for workflow guides: see `.claude/skills/`
  (using-devflow, devflow-specify/design/tdd/clean-code/review/fix/ship,
  team-skill-creator). Read them when a `.agents` page or the task points
  there.
- Skills for deep operational guides: see `.claude/skills/`
  (coding-standard-full, performance-tuning, jvm-troubleshoot, refactor-guide,
  agent-team-guide, workflow-guide).
- Templates for new code/tests: see `.claude/templates/`; regression net
  scenarios: `.claude/test-scenarios/`.
- Permissions, env vars, and model defaults: see `.claude/settings.json`.
