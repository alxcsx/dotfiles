# AI

This group contains the coding-agent setup and the local llama.cpp server. You can install either module on its own.

## Layout

| Module | Purpose |
|---|---|
| [Agents](agents/README.md) | Coding-agent CLIs, shared rules, permissions and task delegation |
| [Local AI](local/README.md) | Local model router, hardware presets, model downloads and optional Tailnet access |

## Usage

From the repository root, install the module you need:

```sh
./dotsh install ai/agents
./dotsh install ai/local
```

Install both if you want the coding agents to delegate to local models. See [Local AI](local/README.md) to configure the model files and start the router, and [Agents](agents/README.md) to configure model roles.

## Licence

[AGPL-3.0](../LICENSE). Software, skills and models fetched from other projects retain their upstream licences.
