;;; git.el --- Git configuration -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

;; Git Gutter (diff-hl updates live and integrates with Magit and Dired)
(use-package diff-hl
  :hook
  ((dired-mode . diff-hl-dired-mode)
   (magit-pre-refresh . diff-hl-magit-pre-refresh)
   (magit-post-refresh . diff-hl-magit-post-refresh))
  :config
  (global-diff-hl-mode 1)
  (diff-hl-flydiff-mode 1))

(use-package magit-todos
  :after magit
  :bind
  (("C-c m t" . magit-todos-list))
  :config
  (magit-todos-mode 1))

(provide 'extra/git)
;;; git.el ends here
