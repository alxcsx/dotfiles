;;; docs.el --- Markdown, Org, and LaTeX configuration -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

;; Inline Mermaid PNG rendering & code-block borders in gfm-view-mode / markdown-view-mode
(defvar-local my/markdown-view-overlays nil)

(defun my/markdown-clear-view-overlays ()
  "Remove inline Mermaid and code-block overlays from the current buffer."
  (interactive)
  (mapc #'delete-overlay my/markdown-view-overlays)
  (setq my/markdown-view-overlays nil))

(defun my/markdown--find-mmdc ()
  "Return path to `mmdc' executable if available."
  (or (executable-find "mmdc")
      (let ((local (expand-file-name "~/.local/bin/mmdc")))
        (and (file-executable-p local) local))))

(defun my/markdown-mermaid--place-overlay (buf beg end png)
  "Overlay PNG image over BEG..END in BUF if still live and in view mode."
  (when (and (buffer-live-p buf) (file-exists-p png))
    (with-current-buffer buf
      (when (memq major-mode '(gfm-view-mode markdown-view-mode))
        (let ((ov (make-overlay beg end))
              (img (create-image png 'png nil :scale 0.5 :max-width 680 :max-height 500)))
          (overlay-put ov 'my/markdown-view t)
          (overlay-put ov 'my/mermaid t)
          (overlay-put ov 'my/mermaid-image img)
          (overlay-put ov 'display img)
          (push ov my/markdown-view-overlays))))))

(defun my/markdown-decorate-view ()
  "Render ```mermaid blocks as PNGs and add thin borders around fenced code blocks."
  (interactive)
  (my/markdown-clear-view-overlays)
  (let ((mmdc (and (image-type-available-p 'png) (my/markdown--find-mmdc)))
        (cache-dir (expand-file-name "emacs-mermaid-cache" temporary-file-directory))
        (buf (current-buffer)))
    (when mmdc (make-directory cache-dir t))
    (save-excursion
      (goto-char (point-min))
      (while (re-search-forward "^[ \t]*\\(`\\{3,\\}\\)[ \t]*\\([^ \t\n]*\\)[ \t]*$" nil t)
        (let* ((beg (match-beginning 0))
               (fence (match-string-no-properties 1))
               (lang (downcase (or (match-string-no-properties 2) "")))
               (body-beg (min (1+ (point)) (point-max))))
          (when (re-search-forward (concat "^[ \t]*" (regexp-quote fence) "[ \t]*$") nil t)
            (let* ((end (match-end 0))
                   (body-end (match-beginning 0))
                   (src (buffer-substring-no-properties body-beg body-end)))
              (if (and (string= lang "mermaid") mmdc)
                  (let* ((hash (sha1 src))
                         (in-file (expand-file-name (concat hash ".mmd") cache-dir))
                         (out-file (expand-file-name (concat hash ".png") cache-dir)))
                    (if (file-exists-p out-file)
                        (my/markdown-mermaid--place-overlay buf beg end out-file)
                      (with-temp-file in-file (insert src))
                      (make-process
                       :name (concat "mmdc-" hash)
                       :buffer (get-buffer-create " *mmdc-output*")
                       :command (list mmdc "-i" in-file "-o" out-file "-t" "dark" "-b" "transparent" "-s" "2")
                       :sentinel (lambda (proc _event)
                                   (when (eq (process-status proc) 'exit)
                                     (if (zerop (process-exit-status proc))
                                         (my/markdown-mermaid--place-overlay buf beg end out-file)
                                       (message "mmdc failed (exit %d); see buffer ' *mmdc-output*'"
                                                (process-exit-status proc))))))))
                ;; Thin top/bottom border + subtle card background on fenced code blocks
                (when (< body-beg body-end)
                  (let* ((top-end (save-excursion (goto-char body-beg) (line-end-position 1)))
                         (bot-beg (save-excursion (goto-char body-end) (forward-line -1) (line-beginning-position)))
                         (bg-ov (make-overlay body-beg body-end))
                         (top-ov (make-overlay body-beg (min (1+ top-end) body-end)))
                         (bot-ov (make-overlay (max body-beg bot-beg) body-end)))
                    (overlay-put bg-ov 'my/markdown-view t)
                    (overlay-put bg-ov 'face '(:background "#202020" :extend t))
                    (overlay-put top-ov 'my/markdown-view t)
                    (overlay-put top-ov 'face '(:overline "#3a3a3a" :extend t))
                    (overlay-put bot-ov 'my/markdown-view t)
                    (overlay-put bot-ov 'face '(:underline "#3a3a3a" :extend t))
                    (push bg-ov my/markdown-view-overlays)
                    (push top-ov my/markdown-view-overlays)
                    (push bot-ov my/markdown-view-overlays)))))))))))

(defun my/markdown-toggle-mermaid ()
  "Toggle Mermaid image/code (for the graph at point, or all graphs in the buffer)."
  (interactive)
  (if-let* ((ov (seq-find (lambda (o) (overlay-get o 'my/mermaid))
                          (overlays-at (point)))))
      (overlay-put ov 'display
                   (unless (overlay-get ov 'display)
                     (overlay-get ov 'my/mermaid-image)))
    (let* ((ovs (seq-filter (lambda (o) (overlay-get o 'my/mermaid))
                            my/markdown-view-overlays))
           (any-shown (seq-some (lambda (o) (overlay-get o 'display)) ovs)))
      (dolist (o ovs)
        (overlay-put o 'display (unless any-shown (overlay-get o 'my/mermaid-image)))))))

(defun my/markdown-toggle-wrap ()
  "Toggle line wrapping (useful for extra-wide Markdown tables)."
  (interactive)
  (if visual-line-mode
      (progn (visual-line-mode -1) (setq-local truncate-lines t))
    (setq-local truncate-lines nil)
    (visual-line-mode 1))
  (when (bound-and-true-p valign-mode)
    (valign-reset-buffer)))

(defun my/markdown-preview-browser ()
  "Render current Markdown buffer (with GFM tables & Mermaid) in the default browser."
  (interactive)
  (let* ((md (buffer-substring-no-properties (point-min) (point-max)))
         (title (or (and buffer-file-name (file-name-nondirectory buffer-file-name))
                    (buffer-name)))
         (out (expand-file-name (format "emacs-md-preview-%s.html" (sha1 title))
                                temporary-file-directory))
         (json-md (json-serialize md)))
    (with-temp-file out
      (insert (format "<!doctype html>
<html><head><meta charset='utf-8'><title>%s</title>
<style>
  body { background:#181818; color:#e4e4ef; font:15px/1.65 -apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif; max-width:960px; margin:2rem auto; padding:0 1.5rem; }
  pre, code { font-family:'JetBrains Mono',monospace; background:#242424; border-radius:4px; }
  code { padding:0.15em 0.35em; font-size:0.9em; }
  pre { padding:1rem; overflow-x:auto; }
  pre code { padding:0; background:none; }
  table { border-collapse:collapse; width:100%%; margin:1.25rem 0; font-size:0.92em; }
  th, td { border:1px solid #3a3a3a; padding:0.5rem 0.75rem; text-align:left; vertical-align:top; }
  th { background:#252526; font-weight:600; }
  tr:nth-child(even) td { background:#1e1e1e; }
  a { color:#96a6c8; }
  blockquote { border-left:3px solid #52494e; margin:1rem 0; padding:0.25rem 1rem; color:#b8b8c2; }
  .mermaid { background:#1e1e1e; padding:1rem; border-radius:6px; text-align:center; margin:1.25rem 0; }
</style>
<script src='https://cdn.jsdelivr.net/npm/marked/marked.min.js'></script>
<script src='https://cdn.jsdelivr.net/npm/mermaid/dist/mermaid.min.js'></script>
</head><body><div id='content'></div>
<script>
  const raw = %s;
  document.getElementById('content').innerHTML = marked.parse(raw);
  document.querySelectorAll('pre code.language-mermaid').forEach(el => {
    const div = document.createElement('div');
    div.className = 'mermaid';
    div.textContent = el.textContent;
    el.parentElement.replaceWith(div);
  });
  mermaid.initialize({ startOnLoad: true, theme: 'dark' });
</script></body></html>"
                      (replace-regexp-in-string "[<>&]" "" title)
                      json-md)))
    (browse-url (concat "file://" out))))

;; Markdown (default to GFM read-only view mode; press `e' to edit, `C-c v' to return to view)
(defun my/markdown-view-setup ()
  "Configure read-only Markdown view mode (hide line numbers, decorate blocks, realign tables)."
  (display-line-numbers-mode -1)
  (my/markdown-decorate-view)
  (when (bound-and-true-p valign-mode)
    (valign-reset-buffer)))

(use-package markdown-mode
  :mode (("README\\.md\\'" . gfm-view-mode)
         ("\\.md\\'"       . gfm-view-mode)
         ("\\.markdown\\'" . gfm-view-mode)
         ("\\.mdc\\'"      . gfm-view-mode)
         ("\\.mdx\\'"      . gfm-view-mode))
  :hook
  ((markdown-mode . visual-wrap-prefix-mode)
   (markdown-mode . my/markdown-clear-view-overlays)
   (gfm-view-mode . my/markdown-view-setup)
   (markdown-view-mode . my/markdown-view-setup))
  :bind
  (:map markdown-mode-map
        ("C-c v" . gfm-view-mode)
        ("C-c o" . consult-outline)
        ("C-c p" . my/markdown-preview-browser)
   :map gfm-view-mode-map
        ("o" . consult-outline)
        ("m" . my/markdown-toggle-mermaid)
        ("p" . my/markdown-preview-browser)
        ("w" . my/markdown-toggle-wrap)
   :map markdown-view-mode-map
        ("o" . consult-outline)
        ("m" . my/markdown-toggle-mermaid)
        ("p" . my/markdown-preview-browser)
        ("w" . my/markdown-toggle-wrap))
  :custom
  (markdown-header-scaling t)
  (markdown-fontify-code-blocks-natively t)
  (markdown-hide-urls t)
  :config
  ;; Compact fixed-pitch tables so they fit cleanly inside olivetti without wrapping
  (set-face-attribute 'markdown-table-face nil
                      :inherit 'fixed-pitch
                      :height 0.85)
  (dolist (spec '(("ts"   typescript typescript-ts-mode js-mode)
                  ("tsx"  tsx        tsx-ts-mode        js-mode)
                  ("js"   javascript js-ts-mode         js-mode)
                  ("jsx"  tsx        tsx-ts-mode        js-mode)
                  ("json" json       json-ts-mode       js-mode)
                  ("yaml" yaml       yaml-ts-mode       conf-mode)
                  ("yml"  yaml       yaml-ts-mode       conf-mode)
                  ("sh"   bash       bash-ts-mode       sh-mode)
                  ("bash" bash       bash-ts-mode       sh-mode)
                  ("zsh"  bash       bash-ts-mode       sh-mode)))
    (pcase-let ((`(,fence ,lang ,ts-mode ,fallback) spec))
      (add-to-list 'markdown-code-lang-modes
                   (cons fence (if (and (fboundp 'treesit-language-available-p)
                                        (treesit-language-available-p lang))
                                   ts-mode
                                 fallback))))))

;; Centered reading column for Markdown view modes
(use-package olivetti
  :hook ((gfm-view-mode . olivetti-mode)
         (markdown-view-mode . olivetti-mode))
  :custom
  (olivetti-body-width 115))

;; Render tables aligned (composition, no buffer rewriting), pipes as
;; full-height bars, and the separator row as a line.
(use-package valign
  :hook (markdown-mode . valign-mode)
  :custom
  (valign-fancy-bar t)
  :config
  ;; Upstream only accepts a separator when `-' or `:' directly follows the
  ;; bar, so the common `| :--- | :--- |' style gets no alignment at all.
  ;; ponytail: upstream bug, drop when valign fixes valign--separator-p.
  (defun my/valign-separator-p (orig &optional point)
    "Treat a whole `| :--- | :--- |' row as a separator."
    (or (funcall orig point)
        (save-excursion
          (beginning-of-line)
          (looking-at-p "[ \t]*|[ \t]*:?-+:?[ \t]*\\(|[ \t]*:?-+:?[ \t]*\\)*|?[ \t]*$"))))
  (unless (advice-member-p #'my/valign-separator-p 'valign--separator-p)
    (advice-add 'valign--separator-p :around #'my/valign-separator-p)))

;; Org Mode
(use-package org
  :ensure nil
  :hook (org-mode . org-indent-mode)
  :custom
  (org-ellipsis " ▾")
  (org-hide-emphasis-markers t)
  (org-startup-folded 'content)
  (org-src-fontify-natively t)
  (org-src-tab-acts-natively t)
  (org-edit-src-content-indentation 2))

;; LaTeX / TeX
(use-package tex-mode
  :ensure nil
  :mode ("\\.tex\\'" . latex-mode)
  :hook (latex-mode . flymake-mode)
  :custom
  (tex-run-command "pdflatex"))

(provide 'lang/docs)
;;; docs.el ends here
