;; Cluster and task tools.
(dot.module/defmodule dev.devops
  {:needs [dev/base]
   :after [core/zsh]
   :os #{:linux :macos}})

(install
  (mise "just")
  (mise "tilt")
  (mise "kubectl")
  (mise "minikube")
  (mise "kustomize"))
