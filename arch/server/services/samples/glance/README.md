# Glance template

A rootless Podman Quadlet for the Glance dashboard. It uses host networking, so the bind address comes from the dashboard configuration.

## Layout

[`glance.container`](glance.container) pins the image version and mounts the user's Podman socket for the containers widget. The [Jellyfin template](../jellyfin/jellyfin.container) is a separate sample.

## Usage

In a [service instance](../../../README.md#service-standard), link the template as `units/glance.container`. In `units/glance.container.d/10-instance.conf`, set `Volume=<config dir>:/app/config` under `[Container]`. Set `server.host: 127.0.0.1` in `glance.yml` and declare the dashboard port in `service.conf` before running `svc link glance` and `svc up glance`.

The socket at `%t/podman/podman.sock` gives the dashboard control of Podman as the host user. If you do not use the containers widget, clear the template's mounts with `Volume=` before adding the configuration mount. If you do use it, ensure the user Podman socket is running.

## Licence

[AGPL-3.0](../../../../../LICENSE) for the template. The container image has its own licence.
