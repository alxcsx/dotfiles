;;; debug.el --- Performance profiling and troubleshooting tools -*- lexical-binding: t; -*-
;;; Commentary:
;;; Zero-overhead diagnostics for finding Emacs bottlenecks:
;;;   - `C-c P' (`my/profile-toggle'): toggle built-in CPU+memory profiler & open report
;;;   - `C-c D' (`my/emacs-perf-report'): GC stats, active timers, processes, largest buffers
;;;   - `M-x use-package-report': per-package load/config timings (enabled in init.el)
;;;   - `M-x elpaca-log': package install/build timings and errors
;;; Code:

(defvar my/profiler-active nil
  "Non-nil while `my/profile-toggle' has the profiler running.")

(defun my/profile-toggle ()
  "Toggle Emacs built-in CPU+memory profiler; stopping opens the report."
  (interactive)
  (require 'profiler)
  (if my/profiler-active
      (progn
        (setq my/profiler-active nil)
        (profiler-report)
        (profiler-stop)
        (message "Profiler stopped — showing report"))
    (profiler-start 'cpu+mem)
    (setq my/profiler-active t)
    (message "Profiler started (CPU+Mem) — press C-c P again to view report")))

(defun my/emacs-perf-report ()
  "Show a snapshot of Emacs startup, GC, timers, processes, and largest buffers."
  (interactive)
  (let ((buf (get-buffer-create "*Emacs Perf Report*")))
    (with-current-buffer buf
      (let ((inhibit-read-only t))
        (erase-buffer)
        (insert "=== Emacs Performance Snapshot ===\n\n")
        (insert (format "Emacs:          %s\n" emacs-version))
        (insert (format "Init time:      %s\n" (emacs-init-time)))
        (insert (format "GCs done:       %d (total %.2fs)\n" gcs-done gc-elapsed))
        (insert (format "GC threshold:   %.1f MB (gcmh-mode: %s)\n"
                        (/ (float gc-cons-threshold) (* 1024 1024))
                        (if (bound-and-true-p gcmh-mode) "on" "off")))
        (insert (format "Buffers:        %d\n" (length (buffer-list))))
        (insert (format "Timers:         %d active, %d idle\n\n"
                        (length timer-list) (length timer-idle-list)))

        (insert "--- Running Processes ---\n")
        (if-let* ((procs (process-list)))
            (dolist (p procs)
              (insert (format "  %-28s %-8s %s\n"
                              (process-name p)
                              (process-status p)
                              (or (process-command p) ""))))
          (insert "  (none)\n"))

        (insert "\n--- Active Timers (non-idle) ---\n")
        (if timer-list
            (dolist (tm timer-list)
              (insert (format "  repeat=%-6s fn=%S\n"
                              (or (timer--repeat-delay tm) "once")
                              (timer--function tm))))
          (insert "  (none)\n"))

        (insert "\n--- Idle Timers ---\n")
        (if timer-idle-list
            (dolist (tm timer-idle-list)
              (insert (format "  repeat=%-6s fn=%S\n"
                              (or (timer--repeat-delay tm) "once")
                              (timer--function tm))))
          (insert "  (none)\n"))

        (insert "\n--- Top 15 Largest Buffers ---\n")
        (let ((sorted (seq-take
                       (sort (copy-sequence (buffer-list))
                             (lambda (a b) (> (buffer-size a) (buffer-size b))))
                       15)))
          (dolist (b sorted)
            (insert (format "  %9.1f KB  %-32s  %s\n"
                            (/ (float (buffer-size b)) 1024.0)
                            (buffer-name b)
                            (buffer-local-value 'major-mode b)))))

        (insert "\n--- Quick Profiling Commands ---\n")
        (insert "  C-c P                    Toggle CPU+Mem profiler (reproduce lag, press again)\n")
        (insert "  M-x use-package-report   Per-package startup/load timings\n")
        (insert "  M-x elpaca-log           Elpaca package queue timings & errors\n")
        (insert "  M-x toggle-debug-on-error  Break with backtrace on Elisp errors\n")
        (goto-char (point-min)))
      (special-mode))
    (pop-to-buffer buf)))

(keymap-global-set "C-c P" #'my/profile-toggle)
(keymap-global-set "C-c D" #'my/emacs-perf-report)

(provide 'extra/debug)
;;; debug.el ends here
