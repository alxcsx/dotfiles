;;; fennel.el --- Fennel defaults (Hyprland config is Fennel compiled at install) -*- lexical-binding: t; -*-
;;; Commentary:
;;; Language server: fennel-ls (optional; eglot starts only when it is on PATH).
;;; Code:

(require 'lang/core)

(defun my/fennel-eglot-maybe ()
  "Start eglot only when fennel-ls is installed."
  (when (executable-find "fennel-ls")
    (eglot-ensure)))

(use-package fennel-mode
  :mode "\\.fnl\\'"
  :interpreter "fennel"
  :hook ((fennel-mode . rainbow-delimiters-mode)
         (fennel-mode . puni-mode)
         (fennel-mode . my/fennel-eglot-maybe))
  :custom
  (fennel-eldoc-fontify-markdown t)
  :config
  (with-eval-after-load 'eglot
    (add-to-list 'eglot-server-programs '(fennel-mode . ("fennel-ls")))))

(provide 'lang/fennel)
;;; fennel.el ends here
