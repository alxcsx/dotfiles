# DevOps tools

Kubernetes and task tools for Linux and macOS: `kubectl`, Minikube, Kustomize, Tilt and `just`.

## Layout

- [module.clj](module.clj): installs the tools through `mise`.
- [shell/env.zsh](shell/env.zsh): config, cache and data paths for the cluster tools.

## Usage

From the repository root, run `./dotsh install dev/devops`. This also installs [dev/base](../base/README.md). With the shell settings loaded, `kubectl` reads `$XDG_CONFIG_HOME/kube/config`. Supply your own kubeconfig or start a local cluster; the module does not create one.

## Licence

[AGPL-3.0](../../LICENSE).
