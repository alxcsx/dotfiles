(dot.module/defmodule extra.mntssh
  {:needs [dev/base] ; the script runs on bb
   :packages ["arch:sshfs" "macos:cask:macfuse" "macos:gromgit/fuse/sshfs-mac"]})

(install
  (mkdir (bin) (home "mnt"))
  (link "bin/mntssh" :into (bin)))
