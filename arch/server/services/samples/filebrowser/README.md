# File Browser template

A rootless Podman Quadlet for File Browser, with a loopback port and instance-specific storage mounts.

## Layout

[`filebrowser.container`](filebrowser.container) pins the image by digest, uses `UserNS=keep-id` and maps `127.0.0.1:58111` to container port `8080`.

## Usage

In a [service instance](../../../README.md#service-standard), link the template as `units/<name>.container`. Create `units/<name>.container.d/10-instance.conf` with a `[Container]` section and `Volume=` entries for the files, database and configuration directories at `/srv`, `/database` and `/config`, respectively.

The default `ContainerName` is `files`. Set a distinct `ContainerName` and host port for additional instances. To replace the default port mapping, first clear `PublishPort=` in the drop-in, then add the new mapping. Update `PORTS` in `service.conf` to match your host port and scope.

Run `svc link <name>` and `svc up <name>` to link and start the instance.

## Licence

[AGPL-3.0](../../../../../LICENSE) for the template. The container image has its own licence.
