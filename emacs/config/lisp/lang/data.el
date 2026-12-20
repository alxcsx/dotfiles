;;; data.el --- JSON and YAML file modes -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(require 'lang/core)
(require 'treesit)

(add-to-list 'major-mode-remap-alist '(json-mode . json-ts-mode))

;; Newer Emacs supplies a compatible recipe in yaml-ts-mode itself.
(unless (fboundp 'treesit-ensure-installed)
  (add-to-list 'treesit-language-source-alist
               '(yaml "https://github.com/tree-sitter-grammars/tree-sitter-yaml")))

(defun my/yaml-auto-mode ()
  "Use `yaml-ts-mode' when possible, falling back to `yaml-mode'."
  (if (or (treesit-ready-p 'yaml t)
          (and (treesit-available-p)
               (not (treesit-language-available-p 'yaml))
               (if (fboundp 'treesit-ensure-installed)
                   (progn
                     (require 'yaml-ts-mode)
                     (treesit-ensure-installed 'yaml))
                 (when (and (not noninteractive)
                            (y-or-n-p "Install the YAML tree-sitter grammar? "))
                   (treesit-install-language-grammar 'yaml)
                   t))
               (treesit-ready-p 'yaml t)))
      (yaml-ts-mode)
    (yaml-mode)))

;; Resolve the remap per buffer, including after package autoloads are loaded.
(add-to-list 'major-mode-remap-alist '(yaml-mode . my/yaml-auto-mode))

(use-package yaml-mode
  :mode "\\.ya?ml\\'")

(provide 'lang/data)
;;; data.el ends here
