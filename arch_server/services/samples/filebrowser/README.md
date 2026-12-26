# filebrowser (template)
Link `units/files.container -> filebrowser.container` is NOT how it works: name the link after the service
(`units/<name>.container -> here`), set `ContainerName` and `PublishPort` in the drop-in if they must differ,
and add the three `Volume=` lines in `units/<name>.container.d/10-instance.conf`.
