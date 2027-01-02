# glance (template)

Generic Quadlet. A private service links it (`units/glance.container -> here`) and adds
`units/glance.container.d/10-instance.conf` with `Volume=<config dir>:/app/config`. Set
`server.host: 127.0.0.1` in `glance.yml`.

[glance.container](glance.container) uses host networking (`Network=host`) and mounts the user's
Podman socket (`%t/podman/podman.sock`) for the containers widget. That socket is root-equivalent
for the user; drop the socket `Volume=` line if the widget is unused. With host networking, Glance
must bind to loopback in `glance.yml` (service standard rule 2, `127.0.0.1:<PORT>`, unless
`PORTS` declares a wider scope).

The sibling `jellyfin.container` template has no README of its own. It publishes
`127.0.0.1:8096:8096` (loopback, matching rule 2). To widen it, reset `PublishPort=` in a drop-in
and set the new `PublishPort=`, and declare the scope in `service.conf` `PORTS`.
