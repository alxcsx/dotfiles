# healthguard

healthguard restarts running Podman containers that have opted in and report an `unhealthy` health check.

## Layout

- [`healthguard`](healthguard) checks containers and records successful restarts.
- [`healthguard.service`](healthguard.service) runs one check. [`healthguard.timer`](healthguard.timer) schedules it about once a minute.

## Usage

Accept the healthguard option when running `./dotsh install arch/server`. The installer links the script and user units but leaves the timer disabled. Add the label `io.server.healthguard=true` to each container you want monitored, then run as the user who runs the containers:

```sh
systemctl --user enable --now healthguard.timer
journalctl --user -u healthguard.service
```

By default, the script allows three successful restarts per container in a rolling hour. A check that finds the container no longer unhealthy resets its restart count. At the cap, the script logs an alert instead of restarting; it also alerts if a restart fails. Set `CAP` to change the limit, `STATE` to change the state directory (default `$XDG_STATE_HOME/healthguard` or `~/.local/state/healthguard`), or `HEALTHGUARD_NOTIFY_CMD` to send alerts to a command on standard input. For the timer to run without a login, see [user services](../README.md#user-services).

## Licence

[AGPL-3.0](../../../LICENSE).
