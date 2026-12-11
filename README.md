# maybe-singularity

A terminal chat agent that can read and edit its own source code, rebuild itself, and restart with the changes, all within the same session.

You steer it with plain-language instructions. It has tools to read, search, and edit files in this repository. When it changes its own code, it builds a new version and hands the conversation over to it. It does not change on its own: it acts on what you ask.

It talks to models through [OpenRouter](https://openrouter.ai), using Spring AI and Spring Boot.

## Requirements

- [mise](https://mise.jdx.dev/) (installs the Java 25 toolchain from `mise.toml`)
- An OpenRouter API key

## Setup

Create `config/application.properties` with your key (this file is git-ignored):

```properties
adapters.open-router.api-key=sk-or-v1-...
```

Optionally, set the model with the `OPENROUTER_MODEL` environment variable. The default is `anthropic/claude-haiku-5.5`.

## Running

```sh
mise run singularity
```

This builds the project (`./gradlew installDist`) and starts the CLI.

To build and run without mise:

```sh
./gradlew installDist
./build/install/maybe-singularity/bin/maybe-singularity
```

Run it from inside the repository. The launcher looks upward for `settings.gradle.kts` and `gradlew`, and uses that directory as the workspace.

### Keys

- `↑` / `↓`: scroll input history
- `Ctrl+C`: clear the current input
- `Ctrl+D`: exit

## Self-editing

Ask the agent to change its own code, for example "rename the banner tagline" or "add a tool that ...". It edits the source, builds a candidate version, and reloads itself. The conversation continues in the new version.

Changes to the worker code (`Main.kt` and the rest of the chat code) take effect on reload. Changes to the launcher (`Launcher.kt`) do not: the outer process keeps running its old code, so you need to exit with `Ctrl+D` and start the CLI again.

## Where things live

| Path | Purpose |
| --- | --- |
| `src/main/kotlin/.../Launcher.kt` | Outer process: builds candidates, supervises and restarts the worker |
| `src/main/kotlin/.../Main.kt` | Chat worker: CLI loop, model setup, startup |
| `src/main/kotlin/.../ReloadableChat.kt`, `ReloadHandoff.kt` | Conversation state and reload handoff |
| `src/main/kotlin/.../tools/` | Tools the agent can call (workspace file access, edits) |
| `config/application.properties` | Local secrets and settings (git-ignored) |
| `~/.local/state/maybe-singularity/` | Saved conversation and input history |

## Status

A research project for learning about AI agents and how to build them. Expect rough edges, and be careful when asking the agent to edit its own launcher or tools: a bad change can stop it from starting, and you may need to fix it by hand from a normal shell.
