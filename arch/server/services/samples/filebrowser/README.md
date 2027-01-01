# filebrowser (template)

A private service links [filebrowser.container](filebrowser.container) as `units/<name>.container`, named after
the service. Add the `Volume=` lines in `units/<name>.container.d/10-instance.conf`, and override
`ContainerName` and `PublishPort` there if they must differ.
