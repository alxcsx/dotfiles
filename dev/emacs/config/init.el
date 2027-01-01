;;; init.el --- Emacs Initialization  -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(eval-and-compile ;; force load
  (add-to-list 'load-path (expand-file-name "lisp" user-emacs-directory))
  (add-to-list 'custom-theme-load-path (expand-file-name "themes" user-emacs-directory))
  (setq custom-file (expand-file-name "custom.el" user-emacs-directory)))

(setq debug-on-error t
      use-package-compute-statistics t)

(add-to-list 'warning-suppress-types '(face))

(when (file-exists-p custom-file)
  (load custom-file nil t))

(when (eq system-type 'darwin)
  (require 'init-macos))

;; Core:
(require 'init/elpaca)
(require 'init/core)

;; Tooling:
(require 'init/ui)
(require 'init/completion)
(require 'init/editing)
(require 'init/tools)
(require 'init/dashboard)

;; Language:
(require 'lang/core)
(require 'lang/data)
(require 'lang/lisp)
(require 'lang/clojure)
(require 'lang/fennel)
(require 'lang/lua)
(require 'lang/sh)
(require 'lang/elixir)
(require 'lang/exil)
(require 'lang/godot)
(require 'lang/js-ts)
(require 'lang/dotnet)
(require 'lang/haskell)
(require 'lang/java)
(require 'lang/build)
(require 'lang/docs)

;; Extra:
(require 'extra/terminal)
(require 'extra/git)
(require 'extra/notes)
(require 'extra/debug)
(require 'extra/misc)

(setq debug-on-error nil)
;;; init.el ends here
