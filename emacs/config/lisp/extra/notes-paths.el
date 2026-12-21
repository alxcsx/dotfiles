;;; notes-paths.el --- Shared Notes directory helpers -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(defvar my/notes-directory (expand-file-name "~/Notes")
  "Root directory for Denote / Obsidian Markdown notes.")

(defun my/notes-file-p (file)
  "Return non-nil if FILE is inside `my/notes-directory'."
  (and (stringp file)
       (string-prefix-p (file-name-as-directory (expand-file-name my/notes-directory))
                        (expand-file-name file))))

(provide 'extra/notes-paths)
;;; notes-paths.el ends here
