# Local AI

`llamacpp-daemon.service` runs `llama-server` as a model router behind [llama-proxy.ts](llamacpp/llama-proxy.ts).
Local clients use `http://127.0.0.1:58000/v1`. `llama-server` itself stays on `127.0.0.1:58001`.
The module also installs presets for the host or hardware profile and a model downloader.

## Install

```sh
./dotsh install ai/local
```

The install asks and changes:

1. **Hardware profile** (`llama-profile`): `gpu-16gb`, `gpu-8gb` or `cpu`, asked only when there
   is no host `preset.ini` and no `~/.config/llamacpp/models-preset.ini`. The
   default is detected from `nvidia-smi` VRAM: 14000 MB or more is `gpu-16gb`, 7000 MB or more is
   `gpu-8gb`, otherwise `cpu`.
2. **Preset**: copies `ai/local/profiles/<profile>.ini` (or the host's `preset.ini`) to
   `~/.config/llamacpp/models-preset.ini`, replacing `__MODELS_DIR__` with
   `~/.config/llamacpp/models`. If the installed preset differs, it shows the diff and asks
   before replacing it, keeping a `.bak-<timestamp>` copy.
3. **Model download** (`llama-models`, default no): asks whether to download the profile's
   missing models now. It checks for about the model size plus 8 GB free space.
4. **Files and units**: links `llama-router.sh` and `llama-proxy.ts` into
   `${XDG_CONFIG_HOME:-~/.config}/llamacpp`, links `local-ai-pull` and `local-ai-key` into
   `~/.local/bin`, and on Linux links `gpu-mode` plus `llamacpp-daemon.service` and
   `gpu-mode.service` into `~/.config/systemd/user/`.
5. **Services on Linux**: asks whether to enable and start `llamacpp-daemon.service` now
   (`llamacpp-daemon`, default no), and enables and starts `gpu-mode.service`.

Packages: `llama-cpp` on Arch or `llama.cpp` on macOS, `deno`, `jq`, `curl`; `uv` installs
`huggingface-hub`. Models go in `~/.config/llamacpp/models` unless `LLAMACPP_MODELS_DIR` is set.

## Models

The module's [models.manifest](models.manifest) is empty; this repo's global list is
[overrides/ai/local/models.manifest](../../overrides/ai/local/models.manifest), with columns
`alias|profiles|hf_repo|filename|approx_gb`. The hardware profiles are `gpu-16gb`, `gpu-8gb` and
`cpu`.

| Alias | Profiles | Approximate size |
|---|---|---|
| `local-code` | `gpu-16gb` | 35 GB |
| `local-code` | `gpu-8gb` | 6 GB |
| `local-read` | `gpu-16gb` | 17 GB |
| `local-read` | `gpu-8gb` | 5 GB |
| `local-general` | `gpu-16gb` | 9 GB |
| `local-general` | `gpu-8gb` | 6 GB |
| `local-fast` | `gpu-16gb`, `gpu-8gb`, `cpu` | 3 GB |

A host manifest in `hosts/<host>/ai/local/models.manifest` replaces the global list for that host.
Its columns are `alias|hf_repo|remote_filename|local_filename|approx_gb`; it maps a model from
`hf_repo` to a different local filename, and can add extra entries such as the `mmproj` file.
For example, `janga` downloads about 70 GB across four aliases, while `derby` uses one 5 GB model
for all aliases plus a 1 GB `local-read-mmproj` file.

Download models with `local-ai-pull`:

```sh
local-ai-pull --list                  # global manifest
local-ai-pull --profile gpu-16gb      # global models matching a profile
local-ai-pull local-read              # one or more aliases
local-ai-pull --host [name] --list    # a host manifest, default this host
local-ai-pull --host janga            # download this host's host manifest
```

Add `--dry-run` to print the commands. The downloader uses `hf`, `huggingface-cli`, or falls back to
`curl`, skips files that already exist and are non-empty, and checks free space before downloading.

## Adding a host

Create `hosts/<host>/ai/local/models.manifest` in the host format above, and a matching
`hosts/<host>/ai/local/preset.ini` with the same local filenames (keep `__MODELS_DIR__` placeholders).
Then:

```sh
local-ai-pull --host <host> --list
local-ai-pull --host <host>
./dotsh install ai/local
```

The host `preset.ini` replaces the hardware-profile question, and the host manifest replaces the
global list. `overrides/ai/local/hosts/janga/` and `overrides/ai/local/hosts/derby/` are working examples.

## Running

On Linux, start it with `systemctl --user start llamacpp-daemon.service`. On macOS, run
`${XDG_CONFIG_HOME:-$HOME/.config}/llamacpp/llama-router.sh` with `deno` and `llama-server` on `PATH`.

Test the proxy without models or `llama-server`, from the repo root:

```sh
deno test --allow-net=127.0.0.1 --allow-run=deno ai/local/test/llama-proxy.test.ts
```

## GPU sharing (Linux)

`gpu-mode.service` stops the local AI while a Steam game, Blender or Unity runs, and starts it again 30 seconds after.
`gpu-mode gaming` holds the GPU free by hand, `gpu-mode halt` also stops the extra runner unit listed in
`units` in `ai/local/src/ai/local/gpu_mode.clj` and its jobs,
`gpu-mode auto` returns to detection and `gpu-mode status` shows the state.

`GPU_MODE_APPS` (comma-separated program names) in the service replaces the default watched apps
`blender` and `Unity`; Steam games are always watched. The unit list for `halt` is in `units` in
`ai/local/src/ai/local/gpu_mode.clj`.

```text
usage: gpu-mode [status|gaming|halt|auto|watch]
  gaming  free the GPU until `auto` (stops the local AI)
  halt    gaming, and stop the extra runner unit and its jobs
  auto    follow running games and renders (the default)
  watch   the loop gpu-mode.service runs
```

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
