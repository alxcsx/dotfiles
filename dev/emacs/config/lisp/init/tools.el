;;; tools.el --- Tools and Utilities -*- lexical-binding: t -*-
;;; Commentary:
;;; Code:


;;; Keybinding Discoverability
(use-package which-key
  :ensure nil
  :init
  (which-key-mode 1))

;;; Better Describe
(use-package helpful
  :bind
  (("C-h f" . helpful-callable)
   ("C-h v" . helpful-variable)
   ("C-h k" . helpful-key)
   ("C-h C" . helpful-command)
   ("C-c C-d" . helpful-at-point)))

;;; Magit
(use-package transient
  :defer t)

(use-package vc
  :ensure nil
  :custom
  (vc-handled-backends '(Git))) ; Ignore other backends

(use-package magit
  :after transient
  :bind
  (("C-x g" . magit-status)
   ("C-x M-g" . magit-dispatch))
  :config
  (defvar magit-format-file-function)
  (when (featurep 'nerd-icons) (setq magit-format-file-function 'magit-format-file-nerd-icons))
  :custom
  (magit-display-buffer-function #'magit-display-buffer-same-window-except-diff-v1)
  (magit-save-repository-buffers 'dontask))

;;; Pinentry
;; allow passphrase prompts inside of emacs instead of external popups.
(use-package pinentry
  :init
  (pinentry-start))

(use-package epa
  :ensure nil
  :custom
  (epa-pinentry-mode 'loopback))

;; Highlight symbols
(use-package idle-highlight-mode
  :hook ((prog-mode . idle-highlight-mode)
         (text-mode . idle-highlight-mode)))

;; Click to go to definition
(require 'ffap)
(keymap-global-set "C-<down-mouse-1>" #'ffap-at-mouse)

(use-package dumb-jump
  :custom
  (dumb-jump-force-searcher 'rg)
  :init
  (add-hook 'xref-backend-functions #'dumb-jump-xref-activate)
  :bind
  (("C-M-." . dumb-jump-go)
   ("C-M-," . dumb-jump-back)))


;; Mise (global shims loaded by my/load-mise-env; per-project mise on prog-mode)
(use-package mise
  :if (executable-find "mise")
  :hook (prog-mode . mise-mode))

;; Project Identification
(use-package project
  :ensure nil
  :custom
  (project-vc-extra-root-markers
   '(
     ".project"
     "mise.toml"
     ".mise.toml"
     ".tool-versions")))


;;; Compilation
(use-package compile
  :ensure nil
  :hook (compilation-filter . ansi-color-compilation-filter)
  :bind
  (("C-c c" . project-compile)
   ("C-c C" . recompile))
  :custom
  (compilation-scroll-output t)
  (compilation-ask-about-save nil))

;; Show the current file in the system file manager (Nemo, Finder, ...)
(defun my/reveal-in-file-manager ()
  "Select the Dired entry at point, or this buffer's file, in the file manager.
Without a file, open the current folder."
  (interactive)
  (let* ((file (if (derived-mode-p 'dired-mode)
                   (dired-get-filename nil t)
                 buffer-file-name))
         (path (expand-file-name (or file default-directory))))
    (when (file-remote-p path)
      (user-error "Remote files cannot be shown in the file manager"))
    (if (eq system-type 'darwin)
        (apply #'call-process "open" nil 0 nil
               (if file (list "-R" path) (list path)))
      (my/file-manager-show (if file "ShowItems" "ShowFolders") path))))

(keymap-global-set "C-c E" #'my/reveal-in-file-manager)

(defun my/file-manager-show (method path)
  "Call METHOD for PATH on the desktop's file manager over D-Bus."
  (require 'dbus)
  (require 'url-util)
  (dbus-call-method-asynchronously
   :session "org.freedesktop.FileManager1" "/org/freedesktop/FileManager1"
   "org.freedesktop.FileManager1" method nil
   (list :array (concat "file://" (url-hexify-string path url-path-allowed-chars)))
   ""))

(defun my/dirvish-open-at-point ()
  "Open entry at point using `my/dirvish-open-entry'."
  (interactive)
  (my/dirvish-open-entry (dired-get-filename nil t)))

(defun my/dirvish-open-at-mouse (event)
  "Open clicked entry using `my/dirvish-open-entry' without creating a split."
  (interactive "e")
  (let* ((posn (event-start event))
         (win (posn-window posn)))
    (when (window-live-p win)
      (with-current-buffer (window-buffer win)
        (goto-char (posn-point posn))
        (my/dirvish-open-entry (dired-get-filename nil t))))))

(defun my/dirvish-unlock-side-width (&rest _)
  "Allow dragging the divider or resizing the dirvish-side window."
  (when-let* ((win (and (fboundp 'dirvish-side--session-visible-p)
                        (dirvish-side--session-visible-p))))
    (set-window-parameter win 'preserve-size nil)
    (with-current-buffer (window-buffer win)
      (setq-local window-size-fixed nil))))

(use-package dired
  :ensure nil
  :hook
  (dired-mode . (lambda () (setq-local mouse-1-click-follows-link nil))))

(use-package dirvish
  :demand t
  :init
  (dirvish-override-dired-mode)
  :hook
  (dirvish-setup . my/dirvish-unlock-side-width)
  :custom
  (dired-listing-switches "-lAh --group-directories-first")
  (dired-kill-when-opening-new-dired-buffers t)
  (dirvish-attributes '(nerd-icons collapse subtree-state))
  (dirvish-side-width 38)
  (dirvish-side-auto-close t)
  (dirvish-side-display-alist '((side . left) (slot . -1)))
  (dirvish-hide-cursor t)
  :bind
  (("C-c e" . dirvish-side)
   :map dirvish-mode-map
   ("TAB" . dirvish-subtree-toggle)
   ("SPC" . dirvish-subtree-toggle)
   ("a"   . dirvish-layout-toggle)
   ("<backspace>" . dired-up-directory)
   ("RET" . my/dirvish-open-at-point)
   ("<return>" . my/dirvish-open-at-point)
   ("<mouse-1>" . my/dirvish-open-at-mouse)
   ("<double-mouse-1>" . ignore)
   ([remap dired-mouse-find-file-other-window] . my/dirvish-open-at-mouse))
  :config
  (advice-add 'dirvish-side :after #'my/dirvish-unlock-side-width))

;; Update Files when they change on disk
(use-package autorevert
  :ensure nil
  :custom
  (global-auto-revert-non-file-buffers t)
  (auto-revert-avoid-polling t)
  (auto-revert-verbose nil)
  :config
  (global-auto-revert-mode 1))

;; Remember cursor position across sessions
(save-place-mode 1)

(keymap-global-set "C-x k" #'my/kill-buffer-and-window)

(defun my/kill-buffer-and-window ()
  "Kill current buffer and close its window if others exist."
  (interactive)
  (let ((buf (current-buffer)))
    (call-interactively #'kill-buffer)
    (when (and (not (buffer-live-p buf))
               (> (length (window-list)) 1))
      (delete-window))))

;;; Dirvish
(defun my/main-window ()
  "Return the largest non-side window in the current frame."
  (let ((best nil)
        (best-size -1))
    (dolist (w (window-list nil 'no-minibuf))
      (unless (window-parameter w 'window-side)
        (let ((size (* (window-height w) (window-width w))))
          (when (> size best-size)
            (setq best w best-size size)))))
    (or best (selected-window))))

(defun my/dirvish-open-entry (file)
  "Toggle directory subtree in-place, or open FILE in the main window."
  (cond
   ((and file (file-directory-p file))
    (dirvish-subtree-toggle))
   (file
    (let ((buf (find-file-noselect file))
          (main (my/main-window)))
      (set-window-buffer main buf)
      (select-window main)
      (when (and (bound-and-true-p dirvish-side-auto-close)
                 (fboundp 'dirvish-side--session-visible-p))
        (when-let* ((side (dirvish-side--session-visible-p)))
          (when (window-deletable-p side)
            (delete-window side))))))))


(provide 'init/tools)
;;; tools.el ends here
