# glance (template)
Generic Quadlet. A private service links it (`units/glance.container -> here`) and adds
`units/glance.container.d/10-instance.conf` with `Volume=<config dir>:/app/config`. Set `server.host: 127.0.0.1` in glance.yml.
