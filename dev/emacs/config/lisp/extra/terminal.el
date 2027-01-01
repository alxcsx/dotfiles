;;; terminal.el --- terminal config -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(require 'project)
(defun my/toggle-terminal ()
  "Toggle a project- and TRAMP-aware vterm terminal window.
In a remote buffer, vterm starts the shell there through TRAMP."
  (interactive)
  (let* ((remote (file-remote-p default-directory))
         (proj (unless remote (project-current)))
         (start-dir (cond
                     (remote default-directory)
                     ((eq major-mode 'dashboard-mode) "~/")
                     (proj (project-root proj))
                     (t default-directory)))
         (name (cond
                (remote)
                (proj (file-name-nondirectory (directory-file-name start-dir)))))
         (buf-name (if name (format "*vterm*<%s>" name) "*vterm*"))
         (existing-win (get-buffer-window buf-name)))
    (cond
     (existing-win (delete-window existing-win))
     ((get-buffer buf-name) (pop-to-buffer buf-name))
     (t (let ((default-directory start-dir)
              (switch-to-buffer-obey-display-actions t))
          (save-window-excursion (vterm buf-name))
          (pop-to-buffer buf-name))))))

(use-package vterm
  :custom
  ;; Tell vterm to kill the buffer when the background shell exits
  (vterm-kill-buffer-on-exit t)
  :bind
  (("C-c t" . my/toggle-terminal)))

(provide 'extra/terminal)
;;; terminal.el ends here
