;;; dashboard.el --- splash screen-*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(defun my/dashboard--recent-notes (limit)
  "Return up to LIMIT most recently modified Markdown/Org notes in `~/Notes'."
  (let ((dir (expand-file-name (if (boundp 'my/notes-directory)
                                 my/notes-directory
                                 "~/Notes"))))
    (when (file-directory-p dir)
      (let* ((files (directory-files dir t "\\.\\(md\\|org\\)\\'" t))
              (sorted (sort files
                        (lambda (a b)
                          (time-less-p
                            (file-attribute-modification-time (file-attributes b))
                            (file-attribute-modification-time (file-attributes a)))))))
        (seq-take sorted limit)))))

(defun my/dashboard--note-label (file)
  "Format a readable label for note FILE (prettifying Denote filenames)."
  (let ((base (file-name-base file)))
    (if (string-match "\\`[0-9T]+--\\([^_]+\\)\\(?:__\\(.+\\)\\)?\\'" base)
      (let ((title (replace-regexp-in-string "-" " " (match-string 1 base)))
             (tags (match-string 2 base)))
        (if tags
          (format "%s  [%s]" title (replace-regexp-in-string "_" ", " tags))
          title))
      (file-name-nondirectory file))))

(defun my/dashboard--insert-sync-status ()
  "Insert the Notes sync indicator and actions."
  (when (bound-and-true-p my/notes-sync-status)
    (insert "    "
            (propertize my/notes-sync-status
                        'face (if (bound-and-true-p my/notes-sync-needed) 'warning 'shadow)))
    (dolist (action '(("[Sync now]" . my/notes-sync)
                      ("[Force sync…]" . my/notes-sync-force)))
      (let ((command (cdr action)))
        (insert "  ")
        (widget-create 'item
          :tag (car action)
          :action (lambda (&rest _) (call-interactively command))
          :mouse-face 'highlight
          :button-prefix ""
          :button-suffix ""
          :format "%[%t%]")))
    (insert "\n")))

(defun my/dashboard-insert-notes (list-size)
  "Insert a Notes section with up to LIST-SIZE recently modified notes."
  (let ((notes (my/dashboard--recent-notes list-size))
         (icon (and (bound-and-true-p dashboard-display-icons-p)
                 (bound-and-true-p dashboard-set-heading-icons)
                 (fboundp 'nerd-icons-mdicon)
                 (nerd-icons-mdicon "nf-md-note_text" :face 'dashboard-heading))))
    (dashboard-insert-heading "Notes:" "n" icon)
    (when (fboundp 'dashboard-insert-shortcut)
      (dashboard-insert-shortcut 'notes "n" "Notes:"))
    (insert "\n")
    (my/dashboard--insert-sync-status)
    (if notes
      (dolist (file notes)
        (insert "    ")
        (when (and (bound-and-true-p dashboard-display-icons-p)
                (bound-and-true-p dashboard-set-file-icons)
                (fboundp 'nerd-icons-icon-for-file))
          (insert (nerd-icons-icon-for-file file) " "))
        (let ((target file))
          (widget-create 'item
            :tag (my/dashboard--note-label file)
            :action (lambda (&rest _) (find-file target))
            :mouse-face 'highlight
            :button-prefix ""
            :button-suffix ""
            :format "%[%t%]"))
        (insert "\n"))
      (insert "    ")
      (widget-create 'item
        :tag "+ Create your first note (C-c n n)"
        :action (lambda (&rest _) (call-interactively #'denote))
        :mouse-face 'highlight
        :button-prefix ""
        :button-suffix ""
        :format "%[%t%]")
      (insert "\n"))))

(defun my/dashboard-open-if-no-files ()
  "Initialize and display dashboard only if no file arguments were given."
  (when (and (null command-line-args-left)
          (not noninteractive))
    (dashboard-insert-startupify-lists)
    (dashboard-initialize)))

(defun my/dashboard-filter-recents (orig-fn &rest args)
  "Hide files inside `~/Notes' from the dashboard Recents section."
  (let* ((notes-dir (file-name-as-directory
                      (expand-file-name (if (boundp 'my/notes-directory)
                                          my/notes-directory
                                          "~/Notes"))))
          (recentf-list (seq-remove (lambda (f)
                                      (and (stringp f)
                                        (string-prefix-p notes-dir (expand-file-name f))))
                          recentf-list)))
    (apply orig-fn args)))

(use-package dashboard
  :init
  (setq dashboard-startup-banner 'logo
    dashboard-center-content t
    dashboard-items '((projects . 5)
                       (notes . 5)
                       (recents . 10))
    dashboard-icon-type 'nerd-icons
    dashboard-display-icons-p t
    dashboard-set-file-icons t
    dashboard-set-heading-icons t
    dashboard-projects-backend 'project-el
    dashboard-projects-switch-function 'dired)
  :config
  (add-to-list 'dashboard-item-generators '(notes . my/dashboard-insert-notes))
  (add-to-list 'dashboard-item-shortcuts '(notes . "n"))
  (advice-add 'dashboard-insert-recents :around #'my/dashboard-filter-recents)
  (add-hook 'elpaca-after-init-hook #'my/dashboard-open-if-no-files)
  (dashboard-setup-startup-hook))

(setq initial-buffer-choice
  (lambda ()
    (if (or (daemonp) (null command-line-args-left))
      (get-buffer-create "*dashboard*")
      (current-buffer))))

(provide 'init/dashboard)
;;; dashboard.el ends here
