# Local AI

This module runs llama.cpp as a local model router. Clients use the OpenAI-compatible endpoint `http://127.0.0.1:58000/v1`; the proxy forwards requests to `llama-server` on `127.0.0.1:58001`. The module supplies hardware presets, a model downloader and optional Tailnet access.

## Layout

| Path | What it contains |
|---|---|
| [module.clj](module.clj) | Packages, preset installation and Linux user services |
| [profiles/](profiles/) | Presets for `gpu-16gb`, `gpu-8gb` and `cpu` |
| [models.manifest](models.manifest) | Empty default model list and the global manifest format |
| [llamacpp/](llamacpp/) | Router launcher, proxy and systemd units |
| [bin/](bin/), [src/](src/) | Model downloader, Tailnet key manager and Linux GPU switch |

## Usage

From the repository root on Arch Linux or macOS:

```sh
./dotsh install ai/local
```

The module depends on [dev/base](../../dev/base/README.md). It installs llama.cpp, Deno, `jq`, `curl` and the Hugging Face CLI package. If there is no host preset or installed `models-preset.ini`, install asks for a hardware profile. It defaults to `gpu-16gb` at 14000 MB of VRAM or more, `gpu-8gb` at 7000 MB or more, and `cpu` otherwise, using the first GPU reported by `nvidia-smi`.

Install copies the preset to `${XDG_CONFIG_HOME:-$HOME/.config}/llamacpp/models-preset.ini`. It replaces `__MODELS_DIR__` with the `models` subdirectory there. If the installed preset differs, install shows a diff and asks before replacing it; the previous file is kept as `models-preset.ini.bak-<timestamp>`. Install can also offer to download missing models.

### Choose and download models

The module lists no downloads by default. Put your checkout-wide list in `overrides/ai/local/models.manifest`. Each line has five pipe-separated fields: `alias|profiles|hf_repo|filename|approx_gb`. Separate multiple profiles with commas. Use filenames that match the chosen preset so `llama-server` can find the files.

For a host-specific setup, put `models.manifest` and `preset.ini` in `overrides/ai/local/hosts/<host>/`. Files in `hosts/<host>/ai/local/` take precedence. At install time, a host manifest replaces the checkout-wide list and a host preset skips the profile question. The host manifest format is `alias|hf_repo|remote_filename|local_filename|approx_gb`. Match the preset to the local filenames and keep `__MODELS_DIR__` in its paths.

```sh
local-ai-pull --list
local-ai-pull --profile gpu-8gb --dry-run
local-ai-pull --profile gpu-8gb
local-ai-pull --host --list
local-ai-pull --host
```

Without `--host`, the downloader uses the checkout-wide list; you can also pass one or more aliases from that list instead of a profile. `--host` uses the current host unless you pass a name. The downloader skips non-empty files and checks free space for each download, allowing roughly 8 GB of headroom. It uses `hf`, then `huggingface-cli`, then `curl`. `LLAMACPP_MODELS_DIR` changes the download destination only; adjust the preset if you store models elsewhere.

### Start the router

On Linux, install offers to enable and start `llamacpp-daemon.service`. To start it later:

```sh
systemctl --user start llamacpp-daemon.service
```

On macOS, ensure `deno` and `llama-server` are on `PATH`, then run:

```sh
"${XDG_CONFIG_HOME:-$HOME/.config}/llamacpp/llama-router.sh"
```

On Linux, install also enables `gpu-mode.service`. It stops the router when it detects a Steam game, Blender or Unity, then restarts it about 30 seconds after the last detection if it was running before. Set the service's `GPU_MODE_APPS` to a comma-separated list to replace the default Blender and Unity process names. Steam detection stays on. Use `gpu-mode gaming` to stop the router manually, `gpu-mode auto` to return to detection, and `gpu-mode status` to see the mode.

The proxy tests use a stub upstream and need no model files. From the repository root:

```sh
deno test --allow-net=127.0.0.1 --allow-run=deno ai/local/test/llama-proxy.test.ts
```

### Allow Tailnet clients

With no client keys, the proxy listens only on loopback and requires no authentication. Once you add a key, it also listens on the Tailscale IPv4 address. If the address is unavailable at startup, it retries every five seconds while loopback remains available. Use `http://<host>.<tailnet>.ts.net:58000/v1` with the machine's MagicDNS name (`Self.DNSName` in `tailscale status --json`). The proxy speaks plain HTTP and relies on Tailnet encryption. Do not forward this port outside the Tailnet.

```sh
local-ai-key add laptop
local-ai-key list
local-ai-key revoke laptop
```

`add` prints the new key once. Clients send it as `Authorization: Bearer <key>` or `X-Api-Key: <key>`. Replace a lost key by revoking and adding it again. Keys are stored in `${XDG_CONFIG_HOME:-$HOME/.config}/llamacpp/api-keys` with mode `0600`. Adding or revoking a key restarts a running systemd service and interrupts active requests. If you run the router directly, restart it yourself to apply the change.

The Tailnet listener exposes health, the model list, inference and tokenization. Only health is available without a key. The web UI and model management routes are blocked, but inference can still load a model and displace the one already loaded (`--models-max 1`). Model listings may show local paths and launch arguments. Loopback clients need no key at port 58000; requests to port 58001 need a key once Tailnet keys are configured.

The Linux service runs llama.cpp at `info` log level. The journal can include model names, local paths, launch arguments and request timings. The launcher does not enable prompt logging.

## Licence

[AGPL-3.0](../../LICENSE). llama.cpp and downloaded models retain their upstream licences.
