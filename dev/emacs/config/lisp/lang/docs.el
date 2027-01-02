;;; docs.el --- Markdown, Org, and LaTeX configuration -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

;; Inline Mermaid PNG rendering & code-block borders in gfm-view-mode / markdown-view-mode
(defvar-local my/markdown-view-overlays nil)
(defvar-local my/markdown--generation nil
  "Token replaced on each redecoration, to drop outdated diagram jobs.")

(defvar my/markdown--mermaid-queue nil
  "Pending diagrams, each (BUFFER GENERATION BEG END SOURCE PNG MMDC).")
(defvar my/markdown--mermaid-process nil)
(defvar my/markdown--mermaid-failed (make-hash-table :test #'equal)
  "PNG names that `mmdc' failed to produce in this session.")

(defvar-local my/valign--pending-align nil
  "Non-nil when `valign-mode' needs to align once the buffer is shown.")

;; valign aligns but cannot wrap, so view buffers hold a wrapped copy of each
;; table as normal (clickable, selectable) text; the source returns on exit.
(defvar-local my/markdown-wrapped-tables nil
  "List of (BEG END ORIGINAL WRAPPED) for the tables wrapped in this buffer.")

;; Markdown (default to GFM read-only view mode; press `e' to edit, `C-c v' to return to view)
(defun my/markdown-view-setup ()
  "Configure read-only Markdown view mode (hide line numbers, decorate blocks, realign tables)."
  (display-line-numbers-mode -1)
  (setq-local global-hl-line-mode nil)
  (when (bound-and-true-p hl-line-mode)
    (hl-line-mode -1))
  (my/markdown-view-refresh)
  (add-hook 'change-major-mode-hook #'my/markdown-unwrap-tables nil t)
  (add-hook 'after-revert-hook #'my/markdown-view-refresh nil t)
  ;; valign skips buffers that are not on screen; align visible region once shown.
  (when (bound-and-true-p valign-mode)
    (if (get-buffer-window (current-buffer) t)
        (when my/markdown-wrapped-tables
          (valign-reset-buffer))
      (setq my/valign--pending-align t)
      (add-hook 'window-buffer-change-functions #'my/valign-shown-window nil t))))

(defun my/markdown-clear-view-overlays ()
  "Remove inline Mermaid and code-block overlays from the current buffer."
  (interactive)
  (setq my/markdown--generation (list nil))
  (mapc #'delete-overlay my/markdown-view-overlays)
  (setq my/markdown-view-overlays nil))

(defun my/markdown-toggle-mermaid ()
  "Toggle Mermaid image/code (for the graph at point, or all graphs in the buffer)."
  (interactive)
  (if-let* ((ov (seq-find (lambda (o) (overlay-get o 'my/mermaid))
                          (overlays-at (point)))))
      (my/markdown--show-mermaid ov (not (overlay-get ov 'display)))
    (let* ((ovs (seq-filter (lambda (o) (overlay-get o 'my/mermaid))
                            my/markdown-view-overlays))
           (any-shown (seq-some (lambda (o) (overlay-get o 'display)) ovs)))
      (dolist (o ovs)
        (my/markdown--show-mermaid o (not any-shown))))))

(defun my/markdown-follow-at-click (event)
  "Follow the link clicked in EVENT."
  (interactive "e")
  (mouse-set-point event)
  (markdown-follow-thing-at-point nil))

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
  (let* ((wrapped my/markdown-wrapped-tables)
         (md (progn (my/markdown-unwrap-tables)
                    (prog1 (buffer-substring-no-properties (point-min) (point-max))
                      (when wrapped (my/markdown-wrap-tables)))))
         (title (or (and buffer-file-name (file-name-nondirectory buffer-file-name))
                    (buffer-name)))
         (out (expand-file-name (format "emacs-md-preview-%s.html" (sha1 title))
                                temporary-file-directory))
         ;; A literal "</script>" in the file would otherwise end the script.
         (json-md (replace-regexp-in-string "<" "\\u003c" (json-serialize md) t t)))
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
<script src='https://cdn.jsdelivr.net/npm/dompurify/dist/purify.min.js'></script>
<script src='https://cdn.jsdelivr.net/npm/mermaid/dist/mermaid.min.js'></script>
</head><body><div id='content'></div>
<script>
  const raw = %s;
  document.getElementById('content').innerHTML = DOMPurify.sanitize(marked.parse(raw));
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

(defun my/markdown-center-inline-images (&rest _)
  "Center the inline images that start their line."
  (dolist (ov markdown-inline-image-overlays)
    (when-let* ((image (overlay-get ov 'display)))
      (when (save-excursion
              (goto-char (overlay-start ov))
              (skip-chars-backward " \t")
              (bolp))
        (overlay-put ov 'before-string (my/markdown--center-prefix image))))))

(defun my/markdown-fast-inline-code-at-pos (orig pos &optional from)
  "Skip `markdown-match-code' when no backticks surround POS in its text block."
  (let ((p (or pos (point))))
    (when (save-match-data
            (save-excursion
              (goto-char p)
              (let* ((beg (or from (save-excursion (markdown-beginning-of-text-block) (point))))
                     (end (save-excursion (markdown-end-of-text-block) (point)))
                     (b-start (min end (1+ p)))
                     (f-start (max beg (1- p))))
                (and (< beg b-start)
                     (< f-start end)
                     (progn (goto-char b-start) (search-backward "`" beg t))
                     (progn (goto-char f-start) (search-forward "`" end t))))))
      (funcall orig pos from))))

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
        ;; The global C-down-mouse-1 buffer menu would swallow the click.
        ("C-<down-mouse-1>" . ignore)
        ("C-<mouse-1>" . my/markdown-follow-at-click)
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
  (advice-add 'markdown-inline-code-at-pos :around #'my/markdown-fast-inline-code-at-pos)
  (advice-add 'markdown-display-inline-images :after #'my/markdown-center-inline-images)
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
  (olivetti-body-width 115)
  :config
  ;; Olivetti margins count toward a window's minimum width, so side windows
  ;; (dirvish) cannot be created.  Drop them first; olivetti restores them.
  (advice-add 'window--make-major-side-window :before
              (lambda (&rest _) (olivetti-reset-all-windows))
              '((name . my/olivetti-release-margins))))

(use-package markdown-table-wrap
  :ensure (markdown-table-wrap :host github :repo "dnouri/markdown-table-wrap")
  :commands (markdown-table-wrap))

;; Must exist before valign loads: markdown fontifies through it.
(defun my/valign-inactive-p ()
  "Return non-nil when valign is not aligning this buffer."
  (not (bound-and-true-p valign-mode)))

(defun my/markdown-maybe-valign ()
  "Enable `valign-mode' only in reasonably sized buffers that contain a table."
  (when (and (<= (buffer-size) 100000)
             (save-excursion
               (goto-char (point-min))
               (re-search-forward "^[ \t]*|.*\n[ \t]*|[ \t]*:?-+" nil t)))
    (valign-mode 1)))

;; Render tables aligned (composition, no buffer rewriting), pipes as
;; full-height bars, and the separator row as a line.
(use-package valign
  :hook (markdown-mode . my/markdown-maybe-valign)
  :custom
  (valign-fancy-bar t)
  ;; Keep above the 4000 default for wrapped tables, without stalling on huge ones.
  (valign-max-table-size 8000)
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
  ;; valign counts every `|' as a column break, so one escaped or inside a
  ;; code span makes it give up on the whole table.  Mask those while aligning.
  (defun my/valign-mask-literal-bars (orig &rest args)
    "Call ORIG with ARGS while literal bars in the table are hidden."
    (let (masked)
      (with-silent-modifications
        (save-excursion
          (valign--beginning-of-table)
          (let ((end (save-excursion (valign--end-of-table) (point))))
            (while (re-search-forward "\\\\|\\|`[^`\n]*`" end t)
              (let ((stop (point)))
                (goto-char (match-beginning 0))
                (while (search-forward "|" stop t)
                  (subst-char-in-region (1- (point)) (point) ?| ?! t)
                  (push (copy-marker (1- (point))) masked))
                ;; Without a bar the search leaves point at the match start.
                (goto-char stop)))))
        (unwind-protect (apply orig args)
          (dolist (m masked)
            (subst-char-in-region m (1+ m) ?! ?| t)
            (set-marker m nil))))))
  ;; markdown-mode pads tables around hidden markup with its own `display'
  ;; spaces, which fight valign's.
  (advice-add 'markdown--fontify-table-alignment :before-while
              #'my/valign-inactive-p)
  (unless (advice-member-p #'my/valign-mask-literal-bars 'valign-table-1)
    (advice-add 'valign-table-1 :around #'my/valign-mask-literal-bars))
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

(defun scratch-md (&optional new)
  "Switch to the *scratch-md* buffer in `gfm-mode', creating it if needed.
With prefix argument NEW, always create another one."
  (interactive "P")
  (let ((buf (if new
                 (generate-new-buffer "*scratch-md*")
               (get-buffer-create "*scratch-md*"))))
    (with-current-buffer buf
      (unless (derived-mode-p 'gfm-mode)
        (gfm-mode)))
    (pop-to-buffer-same-window buf)))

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
                   (src (my/markdown--mermaid-orient
                         (buffer-substring-no-properties body-beg body-end))))
              (if (and (string= lang "mermaid") mmdc)
                  (setq my/markdown--mermaid-queue
                        (nconc my/markdown--mermaid-queue
                               (list (list buf my/markdown--generation
                                           (copy-marker beg) (copy-marker end) src
                                           (expand-file-name (concat (sha1 src) ".png") cache-dir)
                                           mmdc))))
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
                    (push bot-ov my/markdown-view-overlays)))))))))
    (my/markdown--mermaid-next)))

(defun my/markdown-view-refresh ()
  "Wrap the tables and then decorate; wrapping first keeps overlays in place."
  (my/markdown-wrap-tables)
  (my/markdown-decorate-view))

(defun my/valign-shown-window (window)
  "Realign visible tables once when this buffer is first displayed in WINDOW."
  (with-current-buffer (window-buffer window)
    (when (and my/valign--pending-align
               (bound-and-true-p valign-mode))
      (setq my/valign--pending-align nil)
      (remove-hook 'window-buffer-change-functions #'my/valign-shown-window t)
      (jit-lock-refontify (window-start window) (window-end window)))))

(defun my/markdown--find-mmdc ()
  "Return path to `mmdc' executable if available."
  (or (executable-find "mmdc")
      (let ((local (expand-file-name "~/.local/bin/mmdc")))
        (and (file-executable-p local) local))))

(defun my/markdown--center-prefix (image)
  "Return a space that centers IMAGE, following window resizes."
  (propertize " " 'display `(space :align-to (- center (0.5 . ,image)))))

(defun my/markdown--show-mermaid (ov show)
  "Display the diagram of overlay OV if SHOW is non-nil, else its source."
  (let ((image (and show (overlay-get ov 'my/mermaid-image))))
    (overlay-put ov 'display image)
    (overlay-put ov 'before-string (and image (my/markdown--center-prefix image)))))

(defun my/markdown-mermaid--place-overlay (buf beg end png)
  "Overlay PNG image over BEG..END in BUF if still live and in view mode."
  (when (and (buffer-live-p buf) (file-exists-p png))
    (with-current-buffer buf
      (when (memq major-mode '(gfm-view-mode markdown-view-mode))
        (let ((ov (make-overlay beg end))
              (img (create-image png 'png nil :scale 0.5 :max-width 680 :max-height 900)))
          (overlay-put ov 'my/markdown-view t)
          (overlay-put ov 'my/mermaid t)
          (overlay-put ov 'my/mermaid-image img)
          (my/markdown--show-mermaid ov t)
          (push ov my/markdown-view-overlays))))))

(defun my/markdown--mermaid-next ()
  "Render queued diagrams one at a time; each `mmdc' starts a whole browser."
  (while (and my/markdown--mermaid-queue
              (not (process-live-p my/markdown--mermaid-process)))
    (pcase-let ((`(,buf ,generation ,beg ,end ,src ,png ,mmdc)
                 (pop my/markdown--mermaid-queue)))
      (when (and (buffer-live-p buf)
                 (eq generation (buffer-local-value 'my/markdown--generation buf))
                 (not (gethash png my/markdown--mermaid-failed)))
        (if (file-exists-p png)
            (my/markdown-mermaid--place-overlay buf beg end png)
          (let ((in (concat (file-name-sans-extension png) ".mmd")))
            (with-temp-file in (insert src))
            (setq my/markdown--mermaid-process
                  (make-process
                   :name "mmdc"
                   :buffer (get-buffer-create " *mmdc-output*")
                   :command (append
                             (when (executable-find "timeout") '("timeout" "60"))
                             (list mmdc "-i" in "-o" png "-t" "dark" "-b" "transparent" "-s" "2"))
                   :sentinel
                   (lambda (proc _event)
                     (unless (process-live-p proc)
                       (if (zerop (process-exit-status proc))
                           (when (and (buffer-live-p buf)
                                      (eq generation (buffer-local-value
                                                      'my/markdown--generation buf)))
                             (my/markdown-mermaid--place-overlay buf beg end png))
                         (puthash png t my/markdown--mermaid-failed)
                         (message "mmdc failed (exit %d); see buffer ' *mmdc-output*'"
                                  (process-exit-status proc)))
                       (my/markdown--mermaid-next)))))))))))

(defun my/markdown--mermaid-orient (src)
  "Turn a long left-to-right flowchart in SRC top-down.
Otherwise it is shrunk into an unreadable strip to fit the column."
  (if (< (1- (length (split-string src "-->"))) 6)
      src
    (replace-regexp-in-string
     "\\`\\([ \t\n]*\\(?:flowchart\\|graph\\)[ \t]+\\)LR\\_>" "\\1TB" src)))

(defun my/markdown-wrap-tables ()
  "Replace each table of this view buffer with its wrapped form."
  (my/markdown-unwrap-tables)
  (when (<= (buffer-size) 100000)
    (with-silent-modifications
      (save-excursion
        (goto-char (point-min))
        (while (re-search-forward "^|.*\n|[ \t]*:?-.*\n" nil t)
          (let ((beg (match-beginning 0)))
            (while (looking-at "|.*\n") (forward-line))
            (unless (markdown-code-block-at-pos beg)
              (let* ((original (buffer-substring-no-properties beg (point)))
                     (wrapped (my/markdown-wrap-table
                               original (or (bound-and-true-p olivetti-body-width) 115))))
                (delete-region beg (point))
                (insert wrapped)
                (push (list (copy-marker beg) (point-marker) original wrapped)
                      my/markdown-wrapped-tables)))))))))

(defun my/markdown-unwrap-tables ()
  "Put the original tables back."
  (with-silent-modifications
    (save-excursion
      (pcase-dolist (`(,beg ,end ,original ,wrapped) my/markdown-wrapped-tables)
        ;; Skip stale entries, e.g. after the buffer was reverted.
        (when (equal wrapped (buffer-substring-no-properties beg end))
          (goto-char beg)
          (delete-region beg end)
          (insert original)))))
  (setq my/markdown-wrapped-tables nil))

(defun my/markdown-wrap-table (table width)
  "Return TABLE wrapped to WIDTH, with a blank row between data rows."
  (require 'markdown-table-wrap)
  ;; Hide literal bars from the wrapper: ¦ stands for `\|', ¤ for a bare bar
  ;; inside a code span.
  (let ((masked (replace-regexp-in-string
                 "`[^`\n]*`" (lambda (code) (string-replace "|" "¤" (string-replace "\\|" "¦" code)))
                 table t t)))
    (setq masked (string-replace "\\|" "¦" masked))
    (let* ((lines (split-string (markdown-table-wrap masked width nil t) "\n" t))
           (blank (replace-regexp-in-string "[^|]" " " (car lines)))
           (source (seq-drop (split-string masked "\n" t) 2))
           (body (cdr (seq-drop-while (lambda (l) (not (string-match-p "\\`[ |:-]+\\'" l))) lines))))
      (when (and body (not (seq-some (lambda (l) (equal l blank)) body)) (cdr source))
        (setq lines (append (seq-take lines (- (length lines) (length body)))
                            (cdr (mapcan (lambda (l) (list blank l)) body)))))
      (string-replace
       "¤" "|" (string-replace "¦" "\\|" (concat (string-join lines "\n") "\n"))))))

(provide 'lang/docs)
;;; docs.el ends here
