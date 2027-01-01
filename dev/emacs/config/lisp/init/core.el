;;; core.el ---  -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(defun my/load-mise-env ()
  "Load mise environment variables and shims into Emacs without an interactive shell."
  (when-let* ((mise-bin (or (executable-find "mise")
                            (expand-file-name "~/.local/bin/mise")))
              (json (ignore-errors
                      (with-temp-buffer
                        (when (zerop (call-process mise-bin nil t nil "env" "--json"))
                          (goto-char (point-min))
                          (json-parse-buffer :object-type 'alist))))))
    (dolist (pair json)
      (let ((var (symbol-name (car pair)))
            (val (cdr pair)))
        (setenv var val)
        (when (string= var "PATH")
          (setq exec-path (append (parse-colon-path val) (list exec-directory))))))))

(my/load-mise-env)

(use-package exec-path-from-shell
  :if (or (daemonp) (memq window-system '(mac ns x pgtk)))
  :demand t
  :custom
  (exec-path-from-shell-arguments '("-l"))
  (exec-path-from-shell-variables '("PATH" "MANPATH" "MISE_SHELL" "MISE_DATA_DIR" "DOTNET_ROOT" "DOTNET_CLI_HOME"))
  :config
  (exec-path-from-shell-initialize)
  (my/load-mise-env))

(use-package envrc
  :hook (after-init . envrc-global-mode))

(use-package no-littering
  :config
  (no-littering-theme-backups)
  (setq version-control t
        kept-new-versions 10
        kept-old-versions 2
        delete-old-versions t
        backup-by-copying t
        auto-save-file-name-transforms
        `((".*" ,(no-littering-expand-var-file-name "auto-save/") t))))

;; Auto-save on window/buffer/focus switch (not mid-typing)
(use-package super-save
  :custom
  (super-save-auto-save-when-idle nil)
  (super-save-remote-files nil)
  (super-save-silent t)
  :config
  (super-save-mode 1))

(keymap-global-set "C-x S" #'my/save-all-buffers)

;; disable network lock-files
(setq create-lockfiles nil
      ring-bell-function 'ignore
      confirm-kill-processes nil)


;; Restore normal GC thresholds after startup
(add-hook 'emacs-startup-hook
          (lambda ()
            (setq gc-cons-threshold (* 64 1024 1024)
                  gc-cons-percentage 0.1)))

(use-package recentf
  :ensure nil
  :after no-littering
  :config
  (recentf-mode 1)
  :custom
  (recentf-auto-cleanup 'never)
  (recentf-max-saved-items 100)
  (recentf-exclude '("\\`/ssh:" "\\`/sudo:")))

(use-package savehist
  :ensure nil
  :after no-littering
  :config
  (savehist-mode 1))

(use-package tramp
  :ensure nil
  :after no-littering
  :custom
  (tramp-default-method "ssh")
  (tramp-connection-timeout 10)
  (tramp-use-connection-share t)
  (tramp-use-ssh-controlmaster-options nil)
  (remote-file-name-inhibit-locks t)
  (remote-file-name-inhibit-auto-save-visited t)
  (tramp-auto-save-directory (no-littering-expand-var-file-name "tramp-auto-save/"))
  :config
  (defvar my/tramp-tailscale-auth-regexp
    "https://login\\.tailscale\\.com/[^ \t\r\n]+")
  (defun my/tramp-action-tailscale-auth (_proc _vec)
    "Open Tailscale SSH check-mode re-authentication URL in the browser."
    (when-let* ((url (match-string 0)))
      (delete-region (match-beginning 0) (match-end 0))
      (message "Opening Tailscale SSH auth URL: %s" url)
      (browse-url url)))
  (with-eval-after-load 'tramp-sh
    (add-to-list 'tramp-actions-before-shell
                 '(my/tramp-tailscale-auth-regexp my/tramp-action-tailscale-auth)))
  ;; Run remote async processes (Magit, rg, Eglot, compile) directly over SSH
  (connection-local-set-profile-variables
   'remote-direct-async-process
   '((tramp-direct-async-process . t)))
  (connection-local-set-profiles
   '(:application tramp :protocol "ssh")
   'remote-direct-async-process))

(use-package trust-manager
  :config
  (trust-manager-mode 1))

;; Auto-kill old buffers
(use-package midnight
  :ensure nil
  :config
  (midnight-mode 1)
  (setq clean-buffer-list-delay-general 3))


;; System clipboard integration (supports GUI and terminal/emacs -nw)
(setq select-enable-clipboard t
      save-interprogram-paste-before-kill t)

(use-package xclip
  :config
  (xclip-mode 1))

;; Performance
(setq inhibit-compacting-font-caches t)
(global-so-long-mode 1)

(defun my/save-all-buffers ()
  "Save all modified file-visiting buffers without prompting."
  (interactive)
  (save-some-buffers t)
  (message "Saved all modified buffers"))

;; Under systemd, `restart-emacs' re-executes a process that systemd is already
;; stopping, so it hangs and is killed 90s later. Exit with a failure code
;; instead: Restart=on-failure starts a fresh daemon.
(defun my/kill-emacs-restart-via-systemd (args)
  "Turn a restart in `kill-emacs' ARGS into a failing exit."
  (if (cadr args) '(75) args))

(when (equal (getenv "SYSTEMD_EXEC_PID") (number-to-string (emacs-pid)))
  (advice-add 'kill-emacs :filter-args #'my/kill-emacs-restart-via-systemd))


(provide 'init/core)
;;; core.el ends here
