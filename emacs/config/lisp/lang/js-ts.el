;;; js-ts.el ---  -*- lexical-binding: t; -*-
;;; Commentary:
;;; Code:

(require 'lang/core)

(use-package typescript-ts-mode
  :ensure nil
  :mode (("\\.ts\\'" . typescript-ts-mode)
         ("\\.tsx\\'" . tsx-ts-mode)
         ("\\.js\\'"  . js-ts-mode)
         ("\\.jsx\\'" . tsx-ts-mode))
  :hook ((typescript-ts-mode tsx-ts-mode js-ts-mode) . eglot-ensure)
  :init
  (add-to-list 'treesit-language-source-alist
               '(typescript "https://github.com/tree-sitter/tree-sitter-typescript" "master" "typescript/src"))
  (add-to-list 'treesit-language-source-alist
               '(tsx "https://github.com/tree-sitter/tree-sitter-typescript" "master" "tsx/src"))
  (add-to-list 'treesit-language-source-alist
               '(javascript "https://github.com/tree-sitter/tree-sitter-javascript" "master" "src")))

(with-eval-after-load 'eglot
  (add-to-list 'eglot-server-programs '((typescript-ts-mode tsx-ts-mode js-ts-mode) . my/js-ts-lsp))
  (let ((hints '(:parameterNames (:enabled "literals")
                 :parameterTypes (:enabled t)
                 :variableTypes (:enabled t)
                 :propertyDeclarationTypes (:enabled t)
                 :functionLikeReturnTypes (:enabled t)
                 :enumMemberValues (:enabled t))))
    (my/eglot-merge-workspace-config :typescript `(:inlayHints ,hints))
    (my/eglot-merge-workspace-config :javascript `(:inlayHints ,hints))))

(with-eval-after-load 'apheleia
  ;; Hook our check into the modern JS/TS modes when they load
  (add-hook 'typescript-ts-mode-hook #'my/apheleia-set-fmt)
  (add-hook 'tsx-ts-mode-hook #'my/apheleia-set-fmt)
  (add-hook 'js-ts-mode-hook #'my/apheleia-set-fmt))

(defun my/js-ts-deno-root ()
  "Return the ancestor directory with a Deno config, or nil."
  (locate-dominating-file
   default-directory
   (lambda (dir)
     (or (file-exists-p (expand-file-name "deno.json" dir))
         (file-exists-p (expand-file-name "deno.jsonc" dir))))))

(defun my/js-ts-lsp (&optional _interactive _project)
  "Dynamically route Eglot to the correct LSP server."
  (if (my/js-ts-deno-root)
      '("deno" "lsp" :initializationOptions (:enable t :lint t))
    '("typescript-language-server" "--stdio")))

(defun my/apheleia-set-fmt ()
  "Select denofmt for Deno buffers."
  (when (my/js-ts-deno-root)
    (setq-local apheleia-formatter 'denofmt)))

(provide 'lang/js-ts)
;;; js-ts.el ends here
