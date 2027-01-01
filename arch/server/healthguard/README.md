# healthguard

Restarts running containers labelled `io.server.healthguard=true` whose healthcheck is `unhealthy`,
because containers restart on exit but not on a failed healthcheck. A timer runs it. Restarts are
capped per container, after which it only logs an alert to the journal. Set `HEALTHGUARD_NOTIFY_CMD`
to receive the alert text on stdin. The limits and state location are in [healthguard](healthguard).
