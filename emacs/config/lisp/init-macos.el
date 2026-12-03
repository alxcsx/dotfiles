;;; init-macos.el --- macos specific properties -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(setq insert-directory-program "gls"
      dired-use-ls-dired t)

;; Use GNU tools instead of default macOS tools.
(let* ((prefix (cond ((file-directory-p "/opt/homebrew") "/opt/homebrew")
                     ((file-directory-p "/usr/local") "/usr/local")
                     ((executable-find "brew")
                      (string-trim (shell-command-to-string "brew --prefix")))))
       (gnubin (when prefix (expand-file-name "opt/coreutils/libexec/gnubin" prefix))))
  (when (and gnubin (file-directory-p gnubin))
    (add-to-list 'exec-path gnubin)
    (setenv "PATH" (concat gnubin ":" (getenv "PATH")))))


(setq mac-command-modifier 'control)
(setq mac-option-modifier 'meta)
(setq mac-control-modifier 'control)

;; Fix macOS Nextstep display matching in server.el so emacsclient -r reuses existing GUI frames
(defun my/server--on-display-p (orig-fn frame display)
  "Fix display matching on macOS Nextstep GUI so emacsclient -r reuses frames."
  (or (funcall orig-fn frame display)
      (and (equal display "ns")
           (eq (framep frame) 'ns))))

(advice-add 'server--on-display-p :around #'my/server--on-display-p)

;; Raise and focus Emacs on macOS when emacsclient creates or switches to a frame
(defun my/macos-focus-emacs (&optional frame)
  "Focus FRAME on macOS Nextstep GUI."
  (let ((f (or frame (selected-frame))))
    (when (eq (framep f) 'ns)
      (select-frame-set-input-focus f)
      (x-focus-frame f))))

(add-hook 'server-after-make-frame-hook #'my/macos-focus-emacs)
(add-hook 'server-switch-hook #'my/macos-focus-emacs)

(provide 'init-macos)
;;; init-macos.el ends here
