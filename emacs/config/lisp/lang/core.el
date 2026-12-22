;;; core.el --- core defaults for language settings-*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:


;;Syntax-Highlighting configuration

(use-package treesit
  :ensure nil
  :custom
  (treesit-font-lock-level 4)
  :config
  (when (boundp 'treesit-auto-install-grammar)
    (setq treesit-auto-install-grammar 'always)))

;; LSP Client

;; async formatting (deferred until a prog-mode buffer opens)
(use-package apheleia
  :hook (prog-mode . apheleia-mode))

(setq eldoc-idle-delay 1.0
      eldoc-echo-area-use-multiline-p nil)

(use-package eglot
  :ensure nil
  :init
  (advice-add 'eglot-ensure :before-until #'my/eglot-skip-network-mount-p)
  :custom
  (eglot-autoshutdown t)
  (eglot-sync-connect 0)
  (eglot-events-buffer-config '(:size 0))
  :bind
  (:map eglot-mode-map
        ("C-c l r" . eglot-rename)
        ("C-c l a" . eglot-code-actions)
        ("C-c l f" . apheleia-format-buffer)
        ("C-c l d" . eglot-find-declarations)
        ("C-c l i" . eglot-inlay-hints-mode)
        ("M-."     . xref-find-definitions)
        ("M-?"     . xref-find-references)
        ("C-c a" . eglot-code-actions))
  :config
  (set-face-attribute 'eglot-inlay-hint-face nil
                      :inherit 'shadow
                      :height 0.85
                      :slant 'italic))

(defun my/eglot-skip-network-mount-p ()
  "Non-nil when the buffer lives under ~/mnt (sshfs mounts from mntssh).
Eglot watches every project folder synchronously, which freezes Emacs there.
`M-x eglot' still starts a server on demand."
  (string-prefix-p (expand-file-name "~/mnt/")
                   (expand-file-name (or buffer-file-truename default-directory))))

(use-package eldoc-box
  :hook (eglot-managed-mode . eldoc-box-hover-mode)
  :bind (("C-c l h" . eldoc-box-help-at-point))
  :custom
  (eldoc-box-clear-with-C-g t)
  (eldoc-box-max-pixel-width 600)
  :config
  ;; A `defvar' upstream, so `:custom' would be silently ignored.
  (setq eldoc-box-position-function #'my/eldoc-box-position-right-corner)
  (when (fboundp 'my/ui-refresh-theme-faces)
    (my/ui-refresh-theme-faces)))

(setq-default eglot-workspace-configuration '())

;; improve performance by converting JSON payloads into native bytecote (uses a rust service in the background)
(use-package eglot-booster
  :ensure (eglot-booster :host github :repo "jdtsmith/eglot-booster")
  :if (executable-find "emacs-lsp-booster") ;; You need to install it to make it work.
  :after eglot
  :init
  ;; Emacs 30+ has native JSON parsing; avoid corrupting jsonrpc with bytecode translation
  (setq eglot-booster-io-only t)
  :config
  (eglot-booster-mode))

;; Inline Linter
(use-package flymake
  :ensure nil
  :hook (prog-mode . flymake-mode)
  :bind
  (:map flymake-mode-map
        ("M-n" . flymake-goto-next-error)
        ("M-p" . flymake-goto-prev-error)
        ("C-c l e" . flymake-show-buffer-diagnostics)))

;; Code Folding
(use-package hideshow
  :ensure nil
  :hook (prog-mode . hs-minor-mode)
  :bind
  (:map hs-minor-mode-map
        ("C-c TAB" . hs-toggle-hiding)
        ("<backtab>" . hs-toggle-hiding)))

(defun my/eldoc-box-position-right-corner (width height)
  "Position `eldoc-box' in the upper-right or lower-right corner based on cursor Y."
  (pcase-let* ((`(,_offset-l ,offset-r ,offset-t) eldoc-box-offset)
               (frame (selected-frame))
               (frame-w (frame-inner-width frame))
               (frame-h (frame-inner-height frame))
               (minibuffer-h (window-pixel-height (minibuffer-window frame)))
               (usable-h (- frame-h minibuffer-h))
               (x (max offset-t (- frame-w width offset-r)))
               (cursor-y (or (when-let* ((pos (posn-at-point))
                                         (xy (posn-x-y pos)))
                               (+ (nth 1 (window-inside-pixel-edges))
                                  (cdr xy)))
                             0))
               (y (if (< cursor-y (/ usable-h 2))
                      (max offset-t (- usable-h height offset-t))
                    offset-t)))
    (cons x y)))

(defun my/eglot-merge-workspace-config (key val)
  "Incrementally merge KEY and VAL into `eglot-workspace-configuration`."
  (setq-default eglot-workspace-configuration
                (plist-put (default-value 'eglot-workspace-configuration) key val)))


(provide 'lang/core)
;;; core.el ends here
