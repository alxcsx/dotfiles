;; Game development: .NET with the C# and F# language servers, and the GDScript tools.
(dot.module/defmodule dev.gamedev
  {:needs [dev/base]
   :after [core/zsh]
   :os #{:linux :macos}
   :require [[babashka.fs :as fs]
             [dot.os :as os]
             [dot.pkg :as pkg]]})

(declare omnisharp-step)

(requires
  (uv "gdtoolkit==4.*"))

(install
  (mise "dotnet" "11")
  (pkg/dotnet-tool-step (ctx) "csharp-ls")
  (omnisharp-step)
  (pkg/dotnet-tool-step (ctx) "fsautocomplete"))

(defn- omnisharp-step []
  (let [os-target (case (:os (ctx))
                    "linux" "linux"
                    "darwin" "osx"
                    (throw (ex-info "Unsupported OS for OmniSharp" {:os (:os (ctx))})))
        machine (or (:arch (ctx)) (os/arch))
        arch-target (case machine
                      ("x86_64" "amd64") "x64"
                      ("aarch64" "arm64") "arm64"
                      (throw (ex-info "Unsupported architecture for OmniSharp" {:arch machine})))
        url (str "https://github.com/OmniSharp/omnisharp-roslyn/releases/latest/download/omnisharp-"
                 os-target "-" arch-target ".tar.gz")
        dest-dir (data "omnisharp")
        bin-dir (bin)
        omnisharp-bin (fs/path dest-dir "OmniSharp")
        links [(bin "omnisharp") (bin "OmniSharp")]]
    (step "Install or update OmniSharp language server"
      (fs/with-temp-dir [tmp {:prefix "omnisharp-"}]
        (let [archive (fs/path tmp "omnisharp.tar.gz")
              downloaded (sh {:out (fs/file archive)} "curl" "-sSL" url)]
          (if-not (zero? downloaded)
            downloaded
            (do
              (fs/create-dirs dest-dir)
              (fs/create-dirs bin-dir)
              (let [extracted (sh {:out :inherit}
                                  "tar" "-xzf" (str archive) "-C" (str dest-dir))]
                (if-not (zero? extracted)
                  extracted
                  (do
                    (fs/set-posix-file-permissions omnisharp-bin "rwxr-xr-x")
                    (when (fs/executable? omnisharp-bin)
                      (doseq [link-path links]
                        (fs/delete-if-exists link-path)
                        (fs/create-sym-link link-path omnisharp-bin)))
                    0))))))))))
