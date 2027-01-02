# Local AI

`llamacpp-daemon.service` runs `llama-server` as a model router behind [llama-proxy.ts](llamacpp/llama-proxy.ts).
Local clients use `http://127.0.0.1:58000/v1`. `llama-server` itself stays on `127.0.0.1:58001`.
The module also installs presets for the host or hardware profile and a model downloader.

## Running

On Linux, start it with `systemctl --user start llamacpp-daemon.service`. On macOS, run
`${XDG_CONFIG_HOME:-$HOME/.config}/llamacpp/llama-router.sh` with `deno` and `llama-server` on `PATH`.

Download models for the current host or for a hardware profile:

```sh
local-ai-pull --host
local-ai-pull --profile gpu-16gb
```

Test the proxy without models or `llama-server`, from the repo root:

```sh
deno test --allow-net=127.0.0.1 --allow-run=deno ai/local/test/llama-proxy.test.ts
```

## GPU sharing (Linux)

`gpu-mode.service` stops the local AI while a Steam game, Blender or Unity runs, and starts it again 30 seconds after.
`gpu-mode gaming` holds the GPU free by hand, `gpu-mode halt` also stops the alexshub runner and its jobs,
`gpu-mode auto` returns to detection and `gpu-mode status` shows the state.
Set `GPU_MODE_APPS` (comma-separated program names) in the service to watch others.

## Tailnet access

Off by default: with no client keys the router listens on loopback only, without authentication.
Once a client has a key, the proxy also listens on this machine's `tailscale ip -4` address, never on `0.0.0.0`.

**Address:** `http://<host>.<tailnet>.ts.net:58000/v1`, the machine's MagicDNS name (`tailscale status --json`, `Self.DNSName`).
If Tailscale is not up when the router starts, loopback works and the tailnet listener is retried every 5 seconds.

**Keys**, one per client (needs `./dotsh` to have linked `local-ai-key`):

```sh
local-ai-key add laptop     # prints the new key once
local-ai-key list           # client names, never keys
local-ai-key revoke laptop  # the key stops working
```

- The client sends it as `Authorization: Bearer <key>` or `X-Api-Key: <key>`. To replace a lost key, revoke and add again.
- Keys live in `$XDG_CONFIG_HOME/llamacpp/api-keys` (mode 0600, outside git), in llama.cpp's `--api-key-file` format.
- `add` and `revoke` restart a running `llamacpp-daemon`, which cuts off requests in progress. Without systemd (macOS),
  restart `llama-router.sh` yourself, or a revoked key keeps working.
- Local clients need no change: the proxy puts the `local` key on every loopback request. Anything calling port 58001 directly now needs a key.

**What a key allows:** health, model list, chat, completions, embeddings, `/v1/messages`, `/v1/responses` and `/tokenize`.
The UI, `/slots`, `/props`, `/models/load` and `/models/unload` are refused. Health needs no key.

- A key still **triggers model loads**: asking for a model loads it and unloads the one in use (`--models-max 1`).
- The model list shows each model's launch arguments and preset, including file paths on this machine.
- Browser pages cannot call the tailnet address cross-origin, as CORS preflights carry no key.

**Encryption** is Tailscale's (WireGuard). The proxy speaks plain HTTP; do not forward the port outside the tailnet.

**Loopback stays open to local processes**, including the per-model servers the router starts on random loopback ports without a key.

## Logging

Prompts and completions are not logged, and neither are keys. At the service's level the journal has startup and model
load details (model names, paths, launch arguments), token counts and timings per request, and `unauthorized: Invalid API Key`
for rejected requests, without the client or key.
`--log-prompts-dir` and `-v` would change this.
