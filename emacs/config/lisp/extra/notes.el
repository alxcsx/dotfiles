;;; notes.el --- Note-taking with Denote (Markdown + Obsidian-friendly) -*- lexical-binding: t; -*-
;;; Commentary:
;;; Plain-text Markdown notes with YAML front matter so the same ~/Notes
;;; folder works seamlessly in Emacs (Denote) and Obsidian, synced via rclone.
;;; Code:

(defvar my/notes-directory (expand-file-name "~/Notes")
  "Root directory for Denote / Obsidian Markdown notes.")

(defun my/notes-file-p (file)
  "Return non-nil if FILE is inside `my/notes-directory'."
  (and (stringp file)
       (string-prefix-p (file-name-as-directory (expand-file-name my/notes-directory))
                        (expand-file-name file))))

(defun my/notes-search ()
  "Full-text ripgrep search across `my/notes-directory'."
  (interactive)
  (consult-ripgrep my/notes-directory))

(defun my/notes-dired ()
  "Open `my/notes-directory' in Dired."
  (interactive)
  (make-directory my/notes-directory t)
  (dired my/notes-directory))

;; The dashboard is loaded before this file and only reads this variable.
(defvar my/notes-sync-status nil
  "Result of the last Notes sync or check, shown on the dashboard.")

(defun my/notes-sync--set-status (status)
  "Store STATUS, echo it and redraw the dashboard."
  (setq my/notes-sync-status
        (format "%s (%s)" status (format-time-string "%H:%M")))
  (message "Notes: %s" status)
  (when (and (get-buffer "*dashboard*") (fboundp 'dashboard-refresh-buffer))
    (save-window-excursion (dashboard-refresh-buffer))))

(defun my/notes-sync--run (args on-exit)
  "Run `notes-sync' with ARGS, then call ON-EXIT with the exit code and output."
  (let ((bin (or (executable-find "notes-sync")
                 (let ((local (expand-file-name "~/.local/bin/notes-sync")))
                   (and (file-executable-p local) local))))
        (buf (get-buffer-create "*notes-sync*")))
    (unless bin
      (user-error "notes-sync script not found in PATH or ~/.local/bin"))
    (when (get-buffer-process buf)
      (user-error "notes-sync is already running"))
    (with-current-buffer buf (erase-buffer))
    (make-process
     :name "notes-sync"
     :buffer buf
     :command (cons bin args)
     :sentinel (lambda (proc _event)
                 (when (memq (process-status proc) '(exit signal))
                   (funcall on-exit (process-exit-status proc)
                            (with-current-buffer buf (buffer-string))))))))

(defun my/notes-sync ()
  "Sync `my/notes-directory' with Google Drive asynchronously."
  (interactive)
  (message "Syncing notes...")
  (my/notes-sync--run
   nil
   (lambda (code _output)
     (my/notes-sync--set-status
      (if (zerop code) "synced" "sync failed, see *notes-sync*")))))

(defun my/notes-check ()
  "Report what differs between `my/notes-directory' and Google Drive."
  (interactive)
  (message "Checking notes...")
  (my/notes-sync--run
   '("--check")
   (lambda (code output)
     (let ((count (lambda (mark)
                    (seq-count (lambda (line) (string-prefix-p mark line))
                               (split-string output "\n")))))
       (let ((local (funcall count "+ "))
             (remote (funcall count "- "))
             (differ (funcall count "* ")))
         (my/notes-sync--set-status
          (cond ((zerop code) "up to date")
                ((zerop (+ local remote differ)) "check failed, see *notes-sync*")
                (t (format "out of sync: %d only local, %d only on Drive, %d differ"
                           local remote differ)))))))))

(defun my/denote-setup-new-note ()
  "Ensure newly created Markdown notes are editable and start with an H1 title."
  (when (derived-mode-p 'gfm-view-mode 'markdown-view-mode)
    (gfm-mode))
  (when (and (derived-mode-p 'markdown-mode)
             buffer-file-name)
    (let ((title (save-excursion
                   (goto-char (point-min))
                   (when (re-search-forward "^title:[ \t]*\"?\\(.*?\\)\"?[ \t]*$" nil t)
                     (match-string-no-properties 1)))))
      (when (and title (not (string-empty-p title)))
        (save-excursion
          (goto-char (point-min))
          (unless (re-search-forward "^# " nil t)
            (when (re-search-forward "^---\n\\(?:.*\n\\)*?---\n*" nil t)
              (insert "\n# " title "\n\n"))))
        (goto-char (point-max))))))

;; Open Markdown files inside ~/Notes in writable `gfm-mode' (not read-only
;; `gfm-view-mode') regardless of how they are opened (Denote, Dashboard,
;; consult-notes, find-file). Re-prepended on `elpaca-after-init-hook' because
;; Elpaca evaluates `markdown-mode' `:mode' entries asynchronously after init.
;; Press `C-c v' anytime to toggle into `gfm-view-mode'.
(defun my/notes-register-auto-mode ()
  "Prepend `~/Notes/*.md' -> `gfm-mode' ahead of generic `.md' view-mode rules."
  (let* ((notes-md-rx (concat "\\`"
                              (regexp-quote (file-name-as-directory
                                             (expand-file-name my/notes-directory)))
                              ".*\\.md\\'"))
         (entry (cons notes-md-rx #'gfm-mode)))
    (setq auto-mode-alist (cons entry (delete entry auto-mode-alist)))))

(my/notes-register-auto-mode)
(add-hook 'elpaca-after-init-hook #'my/notes-register-auto-mode)
(add-hook 'after-init-hook #'my/notes-register-auto-mode)

(with-eval-after-load 'markdown-mode
  (keymap-set markdown-mode-map "C-c C-x C-b" #'markdown-toggle-gfm-checkbox))

(defun my/notes-from-buffer (title keywords)
  "Create a Denote note with TITLE and KEYWORDS from the current buffer.
Use the active region instead of the whole buffer, if there is one."
  (interactive
   (progn (require 'denote)
          (list (denote-title-prompt) (denote-keywords-prompt))))
  (let ((text (if (use-region-p)
                  (buffer-substring-no-properties (region-beginning) (region-end))
                (buffer-substring-no-properties (point-min) (point-max)))))
    (denote title keywords)
    (goto-char (point-max))
    (insert text)
    (save-buffer)))

(use-package denote
  :hook
  ((dired-mode . denote-dired-mode)
   (denote-after-new-note . my/denote-setup-new-note))
  :bind
  (("C-c n n" . denote)
   ("C-c n t" . denote-template)
   ("C-c n w" . my/notes-from-buffer)
   ("C-c n o" . denote-open-or-create)
   ("C-c n l" . denote-link-or-create)
   ("C-c n b" . denote-backlinks)
   ("C-c n r" . denote-rename-file)
   ("C-c n R" . denote-rename-file-using-front-matter)
   ("C-c n d" . my/notes-dired)
   ("C-c n s" . my/notes-search)
   ("C-c n S" . my/notes-sync))
  :custom
  (denote-directory my/notes-directory)
  (denote-file-type 'markdown-yaml)
  (denote-yaml-front-matter
   "---\ntitle:      %s\ndate:       %s\ntags:       %s\nidentifier: %S\naliases:    []\n---\n\n")
  (denote-templates
   '((meeting   . "## Attendees\n- \n\n## Notes\n- \n\n## Action Items\n- [ ] \n")
     (project   . "## Goal\n\n## Tasks\n- [ ] \n\n## Notes\n\n")
     (reference . "## Source\n\n## Summary\n\n## Notes\n\n")))
  (denote-known-keywords '("work" "homelab" "emacs" "dev" "ideas" "reference"))
  (denote-infer-keywords t)
  (denote-sort-keywords t)
  (denote-prompts '(title keywords))
  (denote-save-buffers nil)
  :config
  (make-directory denote-directory t)
  (denote-rename-buffer-mode 1))

(use-package consult-notes
  :after (consult denote)
  :bind
  (("C-c n f" . consult-notes))
  :custom
  (consult-notes-file-dir-sources
   `(("Notes" ?n ,my/notes-directory)))
  :config
  (when (fboundp 'consult-notes-denote-mode)
    (consult-notes-denote-mode 1)))

(provide 'extra/notes)
;;; notes.el ends here
