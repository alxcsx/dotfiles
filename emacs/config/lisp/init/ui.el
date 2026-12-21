;;; ui.el ---  -*- lexical-binding: t; -*-
;;; Commentary:
;;;   Modern UI configuration for Emacs 30+
;;;   Optimized for performance and stability
;;; Code:

(require 'init/modeline)

;; General Settings
(setq-default fill-column 80
              truncate-string-ellipsis "…"
              auto-revert-check-vc-info nil
              truncate-lines t)

(setopt mouse-wheel-scroll-amount-horizontal 4
        hscroll-step 1
        hscroll-margin 2
        window-divider-default-places t
        window-divider-default-right-width 6
        window-divider-default-bottom-width 4
        window-combination-resize nil)

(context-menu-mode 1)
(window-divider-mode 1)

;; Cursor & Focus
(setq-default cursor-type '(hbar . 2)
              cursor-in-non-selected-windows nil
              focus-follows-mouse t
              mouse-autoselect-window nil)
(blink-cursor-mode -1)
(pixel-scroll-precision-mode 1)
(keymap-global-set "<pinch>" #'ignore)
(keymap-global-set "C-<wheel-up>" #'ignore)
(keymap-global-set "C-<wheel-down>" #'ignore)

;; Font Configuration
(defconst my/ui-font-mono "JetBrains Mono")
(defconst my/ui-font-italic "JetBrains Mono")
(defconst my/ui-font-height 140)

(defun my/ui-apply-fonts (&optional frame)
  "Apply default fonts to FRAME (or globally if FRAME is nil)."
  (when (or (null frame) (display-graphic-p frame))
    (set-face-attribute 'default frame
                        :family my/ui-font-mono
                        :height my/ui-font-height
                        :weight 'regular)
    (set-face-attribute 'bold frame
                        :family my/ui-font-mono
                        :weight 'bold)
    (set-face-attribute 'italic frame
                        :family my/ui-font-italic
                        :weight 'regular
                        :slant 'italic)
    (set-face-attribute 'bold-italic frame
                        :family my/ui-font-mono
                        :weight 'bold
                        :slant 'italic)))

(unless (daemonp)
  (my/ui-apply-fonts))

;; Theme
(defun my/ui--safe-color (color &optional fallback)
  (if (and (stringp color)
           (not (string-prefix-p "unspecified" color)))
      color
    fallback))

(defconst my/ui--theme-palettes
  '((vscode-dark-plus
     (divider-bg . "#2d2d2d")
     (mode-line . ((background . "#252526") (foreground . "#cccccc")))
     (mode-line-active . ((background . "#252526") (foreground . "#cccccc")))
     (mode-line-inactive . ((background . "#1e1e1e") (foreground . "#858585")))
     (eldoc-box-body-bg . "#252526")
     (eldoc-box-border-bg . "#454545"))
    (gruber-darker
     (divider-bg . "#282828")
     (mode-line . ((background . "#282828") (foreground . "#ffffff")))
     (mode-line-active . ((background . "#282828") (foreground . "#ffffff")))
     (mode-line-inactive . ((background . "#181818") (foreground . "#52494e")))
     (eldoc-box-body-bg . "#202020")
     (eldoc-box-border-bg . "#453d41")))
  "Per-theme face colors used by `my/ui-refresh-theme-faces'.")

(defun my/ui-refresh-theme-faces ()
  (let* ((default-bg (my/ui--safe-color (face-background 'default nil 'default) "#181818"))
         (mode-line-bg (my/ui--safe-color (face-background 'mode-line nil 'default)))
         (mode-line-active-bg (my/ui--safe-color (face-background 'mode-line-active nil 'default)))
         (theme (seq-find #'custom-theme-enabled-p (mapcar #'car my/ui--theme-palettes)))
         (palette (alist-get theme my/ui--theme-palettes))
         (divider-bg (or (alist-get 'divider-bg palette)
                         mode-line-active-bg mode-line-bg default-bg)))
    ;; Frame background.
    (setq default-frame-alist (cons
                               (cons 'background-color default-bg)
                               (assq-delete-all 'background-color default-frame-alist)))

    (dolist (frame (frame-list))
      (when (display-graphic-p frame)
        (set-frame-parameter frame 'background-color default-bg)))

    ;; Flatten mode-line, but keep theme colors.
    (dolist (face '(mode-line mode-line-active mode-line-inactive))
      (when (facep face)
        (set-face-attribute face nil
                            :box nil
                            :overline nil
                            :underline nil)))

    (if palette
        (dolist (face '(mode-line mode-line-active mode-line-inactive))
          (let ((spec (alist-get face palette)))
            (set-face-attribute face nil
                                :background (alist-get 'background spec)
                                :foreground (alist-get 'foreground spec))))
      (when (and (facep 'mode-line-active) mode-line-bg)
        (set-face-background 'mode-line-active mode-line-bg)))

    ;; Fringe matches editor background so gutter blends cleanly.
    (when (facep 'fringe)
      (set-face-attribute 'fringe nil
                          :background default-bg
                          :foreground nil))

    ;; Separators and window dividers.
    (dolist (face '(window-divider
                    window-divider-first-pixel
                    window-divider-last-pixel
                    vertical-border))
      (when (facep face)
        (set-face-background face divider-bg)
        (set-face-foreground face divider-bg)))

    ;; Eldoc-box childframe faces.
    (when (facep 'eldoc-box-body)
      (set-face-attribute 'eldoc-box-body nil
                          :background (or (alist-get 'eldoc-box-body-bg palette) divider-bg)
                          :foreground (my/ui--safe-color (face-foreground 'default nil 'default) "#e4e4ef")))
    (when (facep 'eldoc-box-border)
      (set-face-attribute 'eldoc-box-border nil
                          :background (or (alist-get 'eldoc-box-border-bg palette) divider-bg)))))


(add-hook 'enable-theme-functions (lambda (_theme) (my/ui-refresh-theme-faces)))


;; Themes

(use-package vscode-dark-plus-theme
  :defer t)

(defvar my/theme-primary 'gruber-darker
  "Primary color theme.")

(defvar my/theme-secondary 'vscode-dark-plus
  "Secondary color theme.")

(keymap-global-set "C-c T" #'my/toggle-theme)

(load-theme my/theme-primary t)

;; Refresh correctly for emacsclient frames

(defun my/ui-refresh-client-frame (frame)
  "Ensure themes and custom faces render cleanly on newly created client frames."
  (with-selected-frame frame
    (when (display-graphic-p frame)
      (my/ui-apply-fonts frame)
      (my/ui-refresh-theme-faces))))

(add-hook 'after-make-frame-functions #'my/ui-refresh-client-frame)

;; Faces
(defface my/ui-faded-face
  '((t :inherit shadow))
  "Face for faded UI elements.")

(defface my/ui-pill-face
  '((t :inherit font-lock-keyword-face
       :inverse-video t))
  "A native pill tag.")

;; Icons & Marginalia
(use-package nerd-icons
  :custom
  (nerd-icons-font-family "Symbols Nerd Font Mono"))

;; Display Table
(setq standard-display-table
      (or standard-display-table (make-display-table)))

(set-display-table-slot standard-display-table 'truncation
                        (make-glyph-code ?… 'my/ui-faded-face))

(set-display-table-slot standard-display-table 'wrap
                        (make-glyph-code ?↩ 'my/ui-faded-face))

;; Uniquify Buffer Names
(use-package uniquify
  :ensure nil
  :custom
  (uniquify-buffer-name-style 'forward)
  (uniquify-separator "/")
  (uniquify-after-kill-buffer-p t)
  (uniquify-ignore-buffers-re "^\\*"))

;;  Line Numbers
(setq-default display-line-numbers-type t)
(setq-default display-line-numbers-width 3)
(add-hook 'prog-mode-hook #'display-line-numbers-mode)
(add-hook 'conf-mode-hook #'display-line-numbers-mode)
(add-hook 'text-mode-hook #'display-line-numbers-mode)

;;  Minibuffer & Misc
(setq use-dialog-box nil)
(setq use-short-answers t)
(set-face-attribute 'minibuffer-prompt nil
                    :weight 'bold
                    :height 1.2)

;;  Window Management
;; Never auto-split windows on clicks/selections; manual splits (C-x 2 / C-x 3) remain opt-in.
(setq split-height-threshold nil
      split-width-threshold nil)

;; Keep auxiliary tools (terminal, compilation, help, diagnostics, grep) in the bottom panel.
(add-to-list 'display-buffer-alist
             '("\\`\\*\\(?:vterm\\|compilation\\|Help\\|helpful\\|Flymake diagnostics\\|grep\\|xref\\|Occur\\|Embark\\)"
               (display-buffer-reuse-window display-buffer-in-side-window)
               (side . bottom)
               (slot . 0)
               (window-height . 0.3)))

(keymap-global-set "M-o" #'other-window)
(keymap-global-set "C-c w" #'window-layout-transpose)
(keymap-global-set "C-c f" #'tear-off-window)

(defun my/toggle-theme ()
  "Toggle between `my/theme-primary' and `my/theme-secondary'."
  (interactive)
  (let* ((active (car custom-enabled-themes))
         (next (if (eq active my/theme-primary)
                   my/theme-secondary
                 my/theme-primary)))
    (mapc #'disable-theme custom-enabled-themes)
    (load-theme next t)
    (message "Switched to theme: %s" next)))

(provide 'init/ui)
;;; ui.el ends here
