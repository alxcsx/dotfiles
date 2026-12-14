;;; ui.el ---  -*- lexical-binding: t; -*-
;;; Commentary:
;;;   Modern UI configuration for Emacs 30+
;;;   Optimized for performance and stability
;;; Code:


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

(defun my/ui-refresh-theme-faces ()
  (let* ((default-bg (my/ui--safe-color (face-background 'default nil 'default) "#181818"))
         (mode-line-bg (my/ui--safe-color (face-background 'mode-line nil 'default)))
         (mode-line-active-bg (my/ui--safe-color (face-background 'mode-line-active nil 'default)))
         (divider-bg (cond
                      ((custom-theme-enabled-p 'vscode-dark-plus) "#2d2d2d")
                      ((custom-theme-enabled-p 'gruber-darker) "#282828")
                      (t (or mode-line-active-bg mode-line-bg default-bg)))))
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

      (cond
       ((custom-theme-enabled-p 'vscode-dark-plus)
        (set-face-attribute 'mode-line nil :background "#252526" :foreground "#cccccc")
        (set-face-attribute 'mode-line-active nil :background "#252526" :foreground "#cccccc")
        (set-face-attribute 'mode-line-inactive nil :background "#1e1e1e" :foreground "#858585"))
       ((custom-theme-enabled-p 'gruber-darker)
        (set-face-attribute 'mode-line nil :background "#282828" :foreground "#ffffff")
        (set-face-attribute 'mode-line-active nil :background "#282828" :foreground "#ffffff")
        (set-face-attribute 'mode-line-inactive nil :background "#181818" :foreground "#52494e"))
       (t
        (when (and (facep 'mode-line-active) mode-line-bg)
          (set-face-background 'mode-line-active mode-line-bg))))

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
                          :background (cond
                                       ((custom-theme-enabled-p 'vscode-dark-plus) "#252526")
                                       ((custom-theme-enabled-p 'gruber-darker) "#202020")
                                       (t (or mode-line-active-bg mode-line-bg default-bg)))
                          :foreground (my/ui--safe-color (face-foreground 'default nil 'default) "#e4e4ef")))
    (when (facep 'eldoc-box-border)
      (set-face-attribute 'eldoc-box-border nil
                          :background (cond
                                       ((custom-theme-enabled-p 'vscode-dark-plus) "#454545")
                                       ((custom-theme-enabled-p 'gruber-darker) "#453d41")
                                       (t divider-bg))))))


(add-hook 'enable-theme-functions (lambda (_theme) (my/ui-refresh-theme-faces)))


;; Themes

(use-package vscode-dark-plus-theme
  :defer t)

(defvar my/theme-primary 'gruber-darker
  "Primary color theme.")

(defvar my/theme-secondary 'vscode-dark-plus
  "Secondary color theme.")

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

;; Buffer & Window Interaction
(defvar my/ui-buffer-name-map
  (let ((map (make-sparse-keymap)))
    (define-key map [mode-line down-mouse-1] #'my/ui-open-buffer-list)
    map)
  "Keymap for the mode-line buffer name.")

(defvar my/ui--window-indicator-active nil)
(defvar my/ui--window-indicator-inactive nil)

(defun my/ui-window-indicator ()
  "Return a cached circle indicating if the window is active."
  (if (mode-line-window-selected-p)
      (or my/ui--window-indicator-active
          (let ((icon (ignore-errors (nerd-icons-faicon "nf-fa-circle"))))
            (setq my/ui--window-indicator-active
                  (propertize (concat (or icon "◉") " ") 'face 'font-lock-keyword-face))))
    (or my/ui--window-indicator-inactive
        (let ((icon (ignore-errors (nerd-icons-faicon "nf-fa-circle_o"))))
          (setq my/ui--window-indicator-inactive
                (propertize (concat (or icon "○") " ") 'face 'shadow))))))

(defun my/ui-open-buffer-list (event)
  "Open a buffer list from the mode line."
  (interactive "e")
  (select-window (posn-window (event-start event)))
  (if (fboundp 'consult-buffer)
      (call-interactively #'consult-buffer)
    (call-interactively #'list-buffers)))

;; Uniquify Buffer Names
(use-package uniquify
  :ensure nil
  :custom
  (uniquify-buffer-name-style 'forward)
  (uniquify-separator "/")
  (uniquify-after-kill-buffer-p t)
  (uniquify-ignore-buffers-re "^\\*"))

;; Mode Line Configuration
(defvar-local my/modeline-project-name nil
  "Cached project name for the mode-line.")

(defun my/modeline-update-project-name ()
  "Cache the current buffer's project name for the mode-line."
  (setq my/modeline-project-name
        (when-let* ((proj (and (not (file-remote-p default-directory))
                               (fboundp 'project-current)
                               (project-current))))
          (project-name proj))))

(add-hook 'find-file-hook #'my/modeline-update-project-name)
(add-hook 'dired-mode-hook #'my/modeline-update-project-name)

(defvar my/modeline-left
  `(" "
    (:eval (my/ui-window-indicator))
    " "
    (:eval (when my/modeline-project-name
             (propertize (concat my/modeline-project-name " / ")
                         'face 'my/ui-faded-face)))
    (:eval (propertize (buffer-name)
                       'face (if (mode-line-window-selected-p) 'bold 'shadow)
                       'help-echo "Click to open buffer list"
                       'mouse-face 'highlight
                       'local-map my/ui-buffer-name-map))
    "  "
    (:eval (propertize (cond (buffer-read-only " RO ")
                             ((buffer-modified-p) " ** ")
                             (t " RW "))
                       'face 'my/ui-faded-face))
    "  "
    (:eval (propertize (format " %s " (format-mode-line mode-name))
                       'face 'my/ui-pill-face))
    "   "
    (:eval (if (use-region-p)
               (let* ((beg (region-beginning))
                      (end (region-end))
                      (chars (- end beg))
                      (lines (if (< chars 100000)
                                 (count-lines beg end)
                               "+")))
                 (propertize (format "%s:%d" lines chars) 'face 'font-lock-keyword-face))
             (propertize "%l:%c" 'face 'my/ui-faded-face)))))

(defvar my/modeline--git-icon nil)

(defun my/modeline-git-icon ()
  "Return cached git branch icon for the mode-line."
  (or my/modeline--git-icon
      (setq my/modeline--git-icon
            (propertize (concat (or (and (fboundp 'nerd-icons-octicon)
                                         (ignore-errors (nerd-icons-octicon "nf-oct-git_branch")))
                                    "")
                                " ")
                        'face 'my/ui-faded-face))))

(defvar my/modeline-right
  `(" "
    (:eval (when defining-kbd-macro
             (propertize "⏺ REC  " 'face '(:inherit warning :weight bold))))
    (:eval (when (and vc-mode (stringp vc-mode))
             (let ((branch (replace-regexp-in-string "^[ -]*[A-Za-z]+[-:]" "" (substring-no-properties vc-mode))))
               (concat (my/modeline-git-icon)
                       (propertize branch 'face 'my/ui-faded-face)))))
    " "))

(setq-default mode-line-format
              `("%e"
                ,@my/modeline-left
                mode-line-format-right-align
                ,@my/modeline-right))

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

(provide 'init/ui)
;;; ui.el ends here
