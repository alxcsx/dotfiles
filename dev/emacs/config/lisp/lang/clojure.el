;;; clojure.el --- Clojure and Babashka defaults -*- lexical-binding: t; -*-
;;; Commentary:
;;; Babashka scripts (`.bb', `#!/usr/bin/env bb') are plain Clojure.
;;; Language server: clojure-lsp (bundles clj-kondo linting and cljfmt formatting).
;;; Code:

(require 'lang/core)

(use-package clojure-ts-mode
  :mode ("\\.\\(clj\\|cljs\\|cljc\\|cljd\\|bb\\|edn\\)\\'"
         "/bb\\.edn\\'"
         "/\\(deps\\|shadow-cljs\\)\\.edn\\'")
  :interpreter ("bb" "nbb")
  :hook (clojure-ts-mode . eglot-ensure)
  :custom
  (clojure-ts-indent-style 'fixed)
  :config
  (add-to-list 'treesit-language-source-alist
               '(clojure "https://github.com/sogaiu/tree-sitter-clojure"))
  (with-eval-after-load 'eglot
    (add-to-list 'eglot-server-programs
                 '((clojure-ts-mode clojure-mode) . ("clojure-lsp")))))

;; REPL: `C-c M-J' (cider-jack-in-universal) and pick `babashka' for scripts,
;; or `C-c M-j' inside a project with deps.edn.
(use-package cider
  :hook (clojure-ts-mode . cider-mode)
  :custom
  (cider-repl-display-help-banner nil)
  (cider-repl-pop-to-buffer-on-connect 'display-only)
  (cider-eldoc-display-for-symbol-at-point nil) ; leave eldoc to eglot
  (cider-font-lock-dynamically '(macro core function var)))

(provide 'lang/clojure)
;;; clojure.el ends here
