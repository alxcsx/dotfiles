;;; terminal.el --- terminal config -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(require 'project)
(require 'tramp)

(defun my/toggle-terminal ()
  "Toggle a project- and TRAMP-aware vterm terminal window."
  (interactive)
  (let* ((remote (file-remote-p default-directory))
         (tramp-vec (when remote (tramp-dissect-file-name default-directory)))
         (host (when tramp-vec (tramp-file-name-host tramp-vec)))
         (user (when tramp-vec (tramp-file-name-user tramp-vec)))
         (remote-dir (when tramp-vec (tramp-file-name-localname tramp-vec)))
         (proj (unless remote (project-current)))
         (start-dir (cond
                     (remote (expand-file-name "~/"))
                     ((eq major-mode 'dashboard-mode) "~/")
                     (proj (project-root proj))
                     (t default-directory)))
         (proj-name (when proj (file-name-nondirectory (directory-file-name start-dir))))
         (buf-name (cond
                    (host (format "*vterm*<%s>" host))
                    (proj (format "*vterm*<%s>" proj-name))
                    (t "*vterm*")))
         (existing-win (get-buffer-window buf-name)))
    (cond
     (existing-win (delete-window existing-win))
     ((get-buffer buf-name) (pop-to-buffer buf-name))
     (t (let ((default-directory start-dir)
              (switch-to-buffer-obey-display-actions t))
          (save-window-excursion (vterm buf-name))
          (when host
            (let ((target (if user (format "%s@%s" user host) host)))
              (with-current-buffer buf-name
                (vterm-send-string
                 (format "ssh -t %s %s\n"
                         (shell-quote-argument target)
                         (shell-quote-argument
                          (format "cd %s && exec $SHELL -l"
                                  (shell-quote-argument (or remote-dir "~")))))))))
          (pop-to-buffer buf-name))))))

(use-package vterm
  :custom
  ;; Tell vterm to kill the buffer when the background shell exits
  (vterm-kill-buffer-on-exit t)
  :bind
  (("C-c t" . my/toggle-terminal)))

(provide 'extra/terminal)
;;; terminal.el ends here
