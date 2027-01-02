# Base development tools

What every host gets: Git, containers, search tools and the everyday language toolchains, mostly
through `mise`. Asks for your Git name and email if unset. If `~/.gitconfig` exists and
`~/.config/git/config` does not, install moves `~/.gitconfig` to `~/.config/git/config`; an
existing target wins and the old file stays where it is. See [module.clj](module.clj).
