# healthguard

Restarts running containers labelled `io.server.healthguard=true` whose healthcheck is `unhealthy`
(containers restart on exit, not on unhealthy). Capped at 3 restarts per container per hour
(`CAP`), then it only logs an alert to the journal. State in `${XDG_STATE_HOME:-~/.local/state}/healthguard`.
Optional `HEALTHGUARD_NOTIFY_CMD` receives alert text on stdin. Runs every minute via `healthguard.timer`.
