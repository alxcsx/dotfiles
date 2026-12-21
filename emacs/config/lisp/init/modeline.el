;;; modeline.el --- Custom mode line  -*- lexical-binding: t; -*-
;;; Commentary:
;;;   Mode-line configuration and helpers.
;;; Code:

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

(defvar my/modeline--git-icon nil)

(defun my/modeline-git-icon ()
  "Return cached git branch icon for the mode-line."
  (or my/modeline--git-icon
      (setq my/modeline--git-icon
            (propertize (concat (or (and (fboundp 'nerd-icons-octicon)
                                         (ignore-errors (nerd-icons-octicon "nf-oct-git_branch")))
                                    "")
                                " ")
                        'face 'my/ui-faded-face))))

(defun my/ui-open-buffer-list (event)
  "Open a buffer list from the mode line."
  (interactive "e")
  (select-window (posn-window (event-start event)))
  (if (fboundp 'consult-buffer)
      (call-interactively #'consult-buffer)
    (call-interactively #'list-buffers)))

(defvar my/ui-buffer-name-map
  (let ((map (make-sparse-keymap)))
    (define-key map [mode-line down-mouse-1] #'my/ui-open-buffer-list)
    map)
  "Keymap for the mode-line buffer name.")

(provide 'init/modeline)
;;; modeline.el ends here
