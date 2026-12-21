# Repository Guidelines

## Project Structure & Module Organization

This is a Micronaut Java project based on pinned upstream sources, built with Gradle Groovy DSL. The authoritative
project directory map and directory responsibilities are documented in
`docs/project-structure.md`.

AI agents must read `docs/project-structure.md` before adding, moving, or reviewing
project files. Do not duplicate a second directory map in `AGENTS.md`; update that
document when the project structure changes.

## Build, Test, and Development Commands

Use the Gradle wrapper for all local commands:

```bash
./gradlew classes jar verifyRuntimeIsolation
./gradlew :tooling:exportPluginSchemas -PschemaPlugins=/absolute/path/plugins
python3 verify-upstream.py
bash docs/harness/verify-flow.sh
```

The harness creates and cleans up a dedicated PostgreSQL container. Full module
regression uses `bash docs/harness/verify-flow.sh --full-regression` (`./gradlew test`
with isolated test databases). Direct Java usage, datasource configuration, migration, and lifecycle are documented in
`docs/harness/java-engine.md`.

## Coding Style & Naming Conventions

Use the JDK selected by the build environment or host Java configuration; see ADR 0125 for compatibility boundaries. Use `org.flow.*` Java packages, `org.flow` artifact coordinates and `flow.*` configuration keys. Implement runtime behavior in its owning native module; the root Java library aggregates these modules for direct use. Before changing architecture or applying an older Flow convention, read the current decision chain through ADR 0125 in `docs/architecture/decisions/README.md`. Upstream style and protocol exceptions are defined in `docs/standards/development.md`. Use 4-space indentation, descriptive class names, and standard Java naming: `PascalCase` for classes, `camelCase` for methods and fields, and uppercase names for constants. Prefer constructor injection for Micronaut beans. Keep configuration keys lowercase and hierarchical in YAML.

## Testing Guidelines

Tests use JUnit 5 with Micronaut Test. Name test classes with the `*Test` suffix and place them under `src/test/java` in the matching package. For Micronaut integration tests, use `@MicronautTest`. Run `./gradlew test` before submitting changes. Add focused tests for new services, configuration behavior, and HTTP endpoints.

Before writing or running UC tests, or validating a completed UC, read and follow
`docs/verification/uc-testing.md` and `.codex/agents/test/README.md`.
For orchestration regression and load-testing gates, follow `docs/verification/orchestration-gate.md`.

## Project Codex Agents

Project-scoped Codex agents are configured under `.codex/agents/`:

- Delegate confirmed-requirement UC creation, updates, and coverage audits to the
  `uc` agent.
- Delegate UC test creation, execution, validation, and test-report generation to
  the `test` agent.

When one request needs both roles, run them sequentially: wait for `uc` to finish
the confirmed UC before starting `test`. The primary agent owns task scoping,
coordination, user questions, and the final consolidated response.

Each Agent uses a top-level `<name>.toml` as the Codex entry and a same-name
directory as its documentation package. Read the package `README.md`, then follow
its task-specific pointers. The detailed role boundaries are authoritative in
`.codex/agents/uc/README.md` and `.codex/agents/test/README.md`.

## Documentation Workspace

The `docs` directory is the project memory used by both humans and AI agents. Before making non-trivial changes, inspect the relevant files under `docs` and follow the documented project conventions. If a change creates a reusable rule, validation scenario, harness, or architecture decision, update the matching document or add a new Markdown file.

Current documentation structure:

```text
docs/
  README.md            # Documentation index and dual-loop workflow (Feature vs Bugfix/RSI)
  project-structure.md # Authoritative project directory map and responsibilities
  standards/           # Reusable engineering & coding standards (development, modeling, schema, jOOQ)
  uc/                  # Pre-implementation descriptions of confirmed user scenarios
  verification/        # Orchestration gate standards, UC testing rules, and bounded recent reports
  architecture/        # ADR baseline (decisions/), architecture drift log, refactor proposals, references
  harness/             # Active execution guides, dependency/jOOQ runbooks, and verification scripts
  archive/             # Read-only historical migration records (excluded from routine lookups)
```

Use these directories as follows:

- `docs/standards/`: Store reusable development conventions and modeling methods that apply across multiple business objects or tasks. Do not place concrete Flow, Task, Execution, PAUSE, Data, State, module-shape, or runtime design choices here; those belong in `docs/architecture/decisions/`.
- `docs/uc/`: Store pre-implementation descriptions of user scenarios derived only from confirmed user requirements. UC documents describe user actions and observable results; they do not validate technical architecture. The authoritative creation, formatting, and validation rules are defined only by `.codex/skills/generate-uc/SKILL.md`. Execution evidence and counterexamples belong in `docs/verification/reports/`.
- `docs/verification/`: Store orchestration regression & performance gate standards (`orchestration-gate.md`), UC testing rules (`uc-testing.md`), and the bounded set of recent reports under `reports/`. Organize UC reports by UC domain and apply the rolling retention rule in `docs/verification/uc-testing.md` after every report run.
- `docs/architecture/`: Store the architecture baseline under `decisions/` (numbered ADRs, see `docs/architecture/decisions/README.md`), record intentional bugfix/emergency architectural compromises in `drift-log.md`, and propose structural refactors in `proposals/` once drift thresholds are reached.
- `docs/harness/`: Store active reusable execution and verification support, such as Java engine guides, dependency/jOOQ runbooks, and verification scripts.
- `docs/archive/`: Read-only historical migration artifacts kept for provenance.

AI agents should use this workflow:

1. Read `docs/project-structure.md` to identify the target module, directory
   responsibility, public entry point, and dependency direction.
2. Read `docs/standards/development.md`; it is mandatory for every
   development and code review task.
3. Check `.codex/agents/` to identify any matching project Agent; read its package
   `README.md` and the task-specific documents it points to.
4. Read relevant files in `docs/standards/` before implementing project-specific code.
5. Check `docs/architecture/decisions/` before changing architecture, data access patterns, module boundaries, or build conventions.
6. Use `docs/uc/` to identify the confirmed user scenarios and verification paths for a change. Invoke `$generate-uc` when creating or updating a UC.
7. Run the relevant gate level in `docs/verification/orchestration-gate.md` (via `docs/harness/verify-flow.sh`) before claiming completion.
8. For bugfixes that introduce temporary workarounds or deviate from ADRs, record the compromise in `docs/architecture/drift-log.md`; add an ADR in `docs/architecture/decisions/` when making or changing a significant technical decision.

## Commit & Pull Request Guidelines

Use conventional commit types with Chinese descriptions. Keep each commit focused on one change chain. Pull requests should include a short summary, testing performed, linked issue or task if available, and notes for configuration changes. Include screenshots only for user-visible UI changes.

## Security & Configuration Tips

Do not commit secrets, tokens, or environment-specific credentials. Prefer environment variables for deploy-time values such as `NODE_IP`. Treat `bootstrap.yaml` changes carefully because they affect configuration loading before the application starts.
