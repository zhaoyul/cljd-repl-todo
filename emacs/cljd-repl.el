;;; cljd-repl.el --- Emacs front-end for the ClojureDart socket REPL -*- lexical-binding: t; -*-

;;; Commentary:

;; Two ways to drive the ClojureDart REPL from Emacs:
;;
;;   M-x cljd-repl-open   -- persistent comint buffer talking to the socket
;;                           REPL via `nc' (the path documented upstream).
;;   M-x cljd-repl-eval   -- clean result through tools/cljd_repl.py, which
;;                           owns the single long-lived TCP connection.
;;
;; IMPORTANT: never connect with "nc" once, send one form and disconnect.
;; Closing that connection wedges the host JVM REPL permanently; restart the
;; app if it happens.  Both entry points in this file keep the connection open.
;;
;; See EMACS.md next to this file for the full workflow.

;;; Code:

(require 'comint)
(require 'subr-x)

(defgroup cljd-repl nil
  "Emacs integration for the ClojureDart socket REPL."
  :group 'lisp)

(defcustom cljd-repl-root nil
  "Absolute path of the todo-agent project root (the directory with deps.edn).
When nil, it is discovered by walking upwards from `default-directory'."
  :type 'directory
  :group 'cljd-repl)

(defcustom cljd-repl-python "python3"
  "Python interpreter used to run the bridge CLI."
  :type 'string
  :group 'cljd-repl)

(defcustom cljd-repl-cli "tools/cljd_repl.py"
  "Path to the bridge CLI, relative to `cljd-repl-root'."
  :type 'string
  :group 'cljd-repl)

(defcustom cljd-repl-buffer "*cljd-repl*"
  "Name of the comint buffer used by `cljd-repl-open'."
  :type 'string
  :group 'cljd-repl)

(defcustom cljd-repl-app-command "clj -M:cljd flutter -d macos"
  "Shell command used by `cljd-repl-start-app'."
  :type 'string
  :group 'cljd-repl)

(defun cljd-repl--root ()
  "Return the project root, expanding `default-directory' if needed."
  (or cljd-repl-root
      (let ((d (locate-dominating-file default-directory "deps.edn")))
        (unless d
          (error "Set `cljd-repl-root' to the todo-agent directory"))
        (expand-file-name d))))

(defun cljd-repl--cli-path ()
  (expand-file-name cljd-repl-cli (cljd-repl--root)))

(defun cljd-repl-port ()
  "Read the port from REPL.lock in the project root."
  (let ((lock (expand-file-name "REPL.lock" (cljd-repl--root))))
    (unless (file-exists-p lock)
      (error "No REPL.lock in %s; start the app first" (cljd-repl--root)))
    (with-temp-buffer
      (insert-file-contents lock)
      (let ((port (string-to-number (car (split-string (buffer-string))))))
        (unless (> port 0)
          (error "Bad REPL.lock: %s" (buffer-string)))
        port))))

(defun cljd-repl-call (form &optional raw)
  "Send FORM through the Python bridge and return its printed result.
When RAW is non-nil, send FORM verbatim (needed by `pick!')."
  (let* ((default-directory (cljd-repl--root))
         (args `(,cljd-repl-python ,(cljd-repl--cli-path)
                 ,@(when raw '("--raw"))
                 ,form))
         (cmd (mapconcat #'shell-quote-argument args " ")))
    (with-temp-buffer
      (let* ((name (buffer-name))
             (status (call-process shell-file-name nil
                                   (list name name)
                                   nil shell-command-switch cmd)))
        (unless (eq status 0)
          (error "cljd REPL call failed (%s): %s"
                 status (string-trim (buffer-string))))
        (string-trim-right (buffer-string))))))

(defun cljd-repl--show (result)
  "Echo RESULT and keep a copy in `*cljd-repl-result*'."
  (with-current-buffer (get-buffer-create "*cljd-repl-result*")
    (erase-buffer)
    (insert result "\n")
    (goto-char (point-min)))
  (message "%s" result)
  result)

;;;###autoload
(defun cljd-repl-eval (form)
  "Evaluate a ClojureDart FORM in the running app."
  (interactive "sClojureDart form: ")
  (cljd-repl--show (cljd-repl-call form)))

;;;###autoload
(defun cljd-repl-eval-region (beg end)
  "Evaluate the region in the running app."
  (interactive "r")
  (cljd-repl--show (cljd-repl-call (buffer-substring-no-properties beg end))))

;;;###autoload
(defun cljd-repl-eval-last-sexp ()
  "Evaluate the sexp immediately before point."
  (interactive)
  (let ((end (point)))
    (save-excursion
      (backward-sexp)
      (cljd-repl--show
       (cljd-repl-call (buffer-substring-no-properties (point) end))))))

;;;###autoload
(defun cljd-repl-raw (form)
  "Send FORM verbatim, without the bridge's prn/marker wrapper.
Use this for `(pick!)' and other interactive REPL forms."
  (interactive "sRaw ClojureDart form: ")
  (cljd-repl--show (cljd-repl-call form t)))

;;;###autoload
(defun cljd-repl-summary ()
  "Print the agent-friendly app-db summary."
  (interactive)
  (cljd-repl--show (cljd-repl-call "(todo.agent/summary)")))

;;;###autoload
(defun cljd-repl-add (title)
  "Add a todo from the REPL."
  (interactive "sTodo title: ")
  (cljd-repl--show (cljd-repl-call (format "(todo.agent/add! %S)" title))))

;;;###autoload
(defun cljd-repl-toggle (id)
  "Toggle a todo by ID."
  (interactive "nTodo id: ")
  (cljd-repl--show (cljd-repl-call (format "(todo.agent/toggle! %d)" id))))

;;;###autoload
(defun cljd-repl-filter (filter-id)
  "Set the visible filter (:all, :active or :done)."
  (interactive "sFilter (all/active/done): ")
  (cljd-repl--show
   (cljd-repl-call (format "(todo.agent/filter! :%s)" filter-id))))

;;;###autoload
(defun cljd-repl-start-app ()
  "Launch the macOS app with the REPL watcher."
  (interactive)
  (let ((default-directory (cljd-repl--root)))
    (async-shell-command cljd-repl-app-command "*cljd-app*")
    (message "Starting app; wait for 'REPL listening on port ...' in *cljd-app*")))

;;;###autoload
(defun cljd-repl-open ()
  "Open a persistent comint REPL connected to the running app.
This is the Emacs equivalent of `C-u M-x inferior-lisp' + `nc localhost PORT'."
  (interactive)
  (if (comint-check-proc cljd-repl-buffer)
      (pop-to-buffer cljd-repl-buffer)
    (let ((port (cljd-repl-port)))
      (make-comint-in-buffer "cljd-repl" cljd-repl-buffer
                             "nc" nil "localhost" (number-to-string port))
      (pop-to-buffer cljd-repl-buffer)
      (message "ClojureDart REPL on port %d. Do NOT kill this buffer." port))))

;;;###autoload
(defun cljd-repl-stop-bridge ()
  "Stop the Python bridge daemon (do this before restarting the app)."
  (interactive)
  (let* ((default-directory (cljd-repl--root))
         (cmd (mapconcat #'shell-quote-argument
                         `(,cljd-repl-python ,(cljd-repl--cli-path) "--stop")
                         " ")))
    (message "%s" (string-trim (shell-command-to-string cmd)))))

;;;###autoload
(defun cljd-repl-setup-keys ()
  "Install the suggested keybindings."
  (interactive)
  (global-set-key (kbd "C-c r e") #'cljd-repl-eval-last-sexp)
  (global-set-key (kbd "C-c r r") #'cljd-repl-eval-region)
  (global-set-key (kbd "C-c r s") #'cljd-repl-summary)
  (global-set-key (kbd "C-c r o") #'cljd-repl-open)
  (global-set-key (kbd "C-c r a") #'cljd-repl-start-app)
  (with-eval-after-load 'clojure-mode
    (define-key clojure-mode-map (kbd "C-c r e") #'cljd-repl-eval-last-sexp)
    (define-key clojure-mode-map (kbd "C-c r r") #'cljd-repl-eval-region)))

(provide 'cljd-repl)
;;; cljd-repl.el ends here
