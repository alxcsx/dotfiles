# healthguard

Restarts running containers labelled `io.server.healthguard=true` whose healthcheck is `unhealthy`,
because containers restart on exit but not on a failed healthcheck. Restarts are capped per
container (3 per hour by default, `CAP`), after which it only logs an alert to the journal. Set
`HEALTHGUARD_NOTIFY_CMD` to receive the alert text on stdin. The limits and state location are in
[healthguard](healthguard).

`./dotsh install arch/server` links `healthguard` into `~/.local/bin` and
`healthguard.service`/`healthguard.timer` into `~/.config/systemd/user/`, but does not enable the
timer. Enable it as the server user:

```sh
systemctl --user enable --now healthguard.timer
```

User timers keep running without a login only with linger: `loginctl enable-linger`.
