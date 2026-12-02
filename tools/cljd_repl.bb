#!/usr/bin/env bb
;; Bridge to ClojureDart's socket REPL (NOT nREPL), implemented in Babashka.
;;
;; ClojureDart's host-side REPL wedges if a client connects, sends one form and
;; disconnects (broken pipe in the JVM watcher). So this tool keeps ONE
;; persistent TCP connection alive in a small daemon and multiplexes CLI calls
;; over a local loopback port recorded in .cljd-repl-bridge.port.
;;
;;   bb tools/cljd_repl.bb '(todo.agent/summary)'
;;   bb tools/cljd_repl.bb '(todo.agent/add! "写周报")'
;;   bb tools/cljd_repl.bb --raw '(pick!)'
;;   bb tools/cljd_repl.bb --stop

(ns cljd-repl
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]))

(def script-file (.getCanonicalFile (io/file *file*)))
(def root (.getParentFile (.getParentFile script-file)))
(def lock-file (io/file root "REPL.lock"))
(def port-file (io/file root ".cljd-repl-bridge.port"))
(def pid-file (io/file root ".cljd-repl-bridge.pid"))
(def log-file (io/file root ".cljd-repl-bridge.log"))
(def default-timeout 120)

(defn log [s]
  (spit log-file (str "[bb-bridge] " s "\n") :append true))

(defn read-repl-port []
  (try
    (some-> (slurp lock-file)
            str/trim
            (str/split #"\s+")
            first
            Integer/parseInt)
    (catch Exception _ nil)))

(defn drain! [sock]
  (let [deadline (+ (System/currentTimeMillis) 400)
        buf (byte-array 65536)]
    (loop []
      (when (< (System/currentTimeMillis) deadline)
        (let [n (try
                  (.read (.getInputStream sock) buf)
                  (catch java.net.SocketTimeoutException _ 0))]
          (when (pos? n) (recur)))))))

(defn open-repl! []
  (let [port (read-repl-port)]
    (when-not port
      (throw (ex-info (str "No REPL.lock in " root
                           ". Start `clj -M:cljd flutter -d macos` first.")
                      {})))
    (let [s (java.net.Socket.)]
      (.connect s (java.net.InetSocketAddress. "127.0.0.1" port) 10000)
      (.setSoTimeout s 100)
      (drain! s)
      (log (str "connected to REPL port " port))
      s)))

(def repl-sock (atom nil))

(defn connect! []
  (reset! repl-sock (open-repl!)))

(defn reconnect! []
  (when-let [s @repl-sock]
    (try (.close s) (catch Exception _ nil)))
  (connect!))

(defn send-line! [sock text]
  (let [w (java.io.OutputStreamWriter. (.getOutputStream sock) "UTF-8")]
    (.write w (str text "\n"))
    (.flush w)))

(defn read-line-from [sock]
  (let [r (java.io.BufferedReader.
            (java.io.InputStreamReader. (.getInputStream sock) "UTF-8"))]
    (.readLine r)))

(defn read-until [sock marker timeout-ms]
  (.setSoTimeout sock 500)
  (let [sb (StringBuilder.)
        deadline (+ (System/currentTimeMillis) timeout-ms)
        buf (byte-array 65536)]
    (loop []
      (let [text (.toString sb)]
        (cond
          (>= (.indexOf text marker) 0) text

          (>= (System/currentTimeMillis) deadline)
          (throw (ex-info (str "REPL eval timed out. Raw output: "
                               (subs text 0 (min 2000 (count text))))
                          {}))

          :else
          (let [n (try
                    (.read (.getInputStream sock) buf)
                    (catch java.net.SocketTimeoutException _ 0))]
            (when (neg? n)
              (throw (ex-info "ClojureDart REPL closed the connection" {})))
            (when (pos? n)
              (.append sb (String. buf 0 n "UTF-8")))
            (recur)))))))

(defn clean-output [segment]
  (->> (str/split-lines segment)
       (map #(-> %
                 (str/replace #"\[[^\]\n]*?[ >][oe=]\)\s?" "")
                 (str/replace #"[ _]+$" "")))
       (remove #(or (str/blank? %)
                    (re-matches #"^\S+=>\s*$" %)))
       (str/join "\n")))

(defn eval-form [form timeout raw]
  (when-not @repl-sock (connect!))
  (let [s @repl-sock]
    (if raw
      (do (send-line! s form) "")
      (let [token (subs (str (java.util.UUID/randomUUID)) 0 12)
            begin (str "::CLJD-BEGIN-" token "::")
            end (str "::CLJD-END-" token "::")
            wrapped (str "(do (println \"" begin "\") (prn " form
                         ") (println \"" end "\"))")]
        (log (str "sent form: " (subs wrapped 0 (min 160 (count wrapped)))))
        (send-line! s wrapped)
        (let [text (read-until s end (* 1000 timeout))
              i (.indexOf text begin)
              j (.indexOf text end)
              segment (subs text (+ i (count begin)) j)]
          (clean-output segment))))))

(defn daemon-port []
  (try
    (Integer/parseInt (str/trim (slurp port-file)))
    (catch Exception _ nil)))

(defn daemon-alive? []
  (let [port (daemon-port)]
    (when port
      (try
        (with-open [s (java.net.Socket. "127.0.0.1" port)] true)
        (catch Exception _ false)))))

(defn spawn-daemon! []
  (let [pb (java.lang.ProcessBuilder. ["bb" (str script-file) "--daemon"])]
    (.redirectOutput pb log-file)
    (.redirectErrorStream pb true)
    (.start pb))
  (loop [i 0]
    (cond
      (daemon-alive?) true
      (>= i 60) (throw (ex-info (str "Bridge daemon failed to start; see " log-file) {}))
      :else (do (Thread/sleep 100) (recur (inc i))))))

(defn ensure-daemon! []
  (when-not (daemon-alive?)
    (when (.exists port-file) (.delete port-file))
    (when (.exists pid-file) (.delete pid-file))
    (spawn-daemon!)))

(defn handle-request [line]
  (when-not (str/blank? line)
    (let [{:keys [form timeout raw] :or {timeout default-timeout}}
          (edn/read-string line)]
      (try
        {:ok true :out (eval-form form timeout (boolean raw))}
        (catch Exception e
          (log (str "ERROR: " (.getMessage e)))
          (try (reconnect!) (catch Exception _ nil))
          {:ok false :error (.getMessage e)})))))

(defn start-daemon! []
  (let [srv (java.net.ServerSocket. 0)]
    (spit port-file (str (.getLocalPort srv)))
    (spit pid-file (str (.pid (java.lang.ProcessHandle/current))))
    (connect!)
    (loop []
      (let [conn (.accept srv)]
        (try
          (when-let [resp (handle-request (read-line-from conn))]
            (send-line! conn (pr-str resp)))
          (catch Exception e
            (try (send-line! conn (pr-str {:ok false :error (.getMessage e)}))
                 (catch Exception _ nil)))
          (finally (.close conn))))
      (recur))))

(defn call [form timeout raw]
  (ensure-daemon!)
  (let [s (java.net.Socket. "127.0.0.1" (daemon-port))]
    (.setSoTimeout s (+ (* 1000 timeout) 5000))
    (try
      (send-line! s (pr-str {:form form :timeout timeout :raw (boolean raw)}))
      (let [line (read-line-from s)]
        (when (str/blank? line)
          (throw (ex-info "Empty bridge response" {})))
        (let [resp (edn/read-string line)]
          (if (:ok resp)
            (get resp :out "")
            (throw (ex-info (or (:error resp) "unknown bridge error") {})))))
      (finally (.close s)))))

(defn stop-daemon! []
  (let [pid (try
              (Integer/parseInt (str/trim (slurp pid-file)))
              (catch Exception _ nil))]
    (if pid
      (do (sh/sh "kill" (str pid))
          (println "Bridge daemon" pid "stopped"))
      (println "No running bridge daemon"))
    (when (.exists port-file) (.delete port-file))
    (when (.exists pid-file) (.delete pid-file))))

(defn parse-args [args]
  (loop [xs args opts {}]
    (cond
      (empty? xs) opts
      (= "--daemon" (first xs)) (assoc opts :daemon true)
      (= "--stop" (first xs)) (assoc opts :stop true)
      (= "--raw" (first xs)) (recur (rest xs) (assoc opts :raw true))
      (= "--timeout" (first xs))
      (recur (rest (rest xs))
             (assoc opts :timeout (Integer/parseInt (second xs))))
      :else (recur (rest xs) (assoc opts :form (first xs))))))

(defn -main [& args]
  (let [{:keys [daemon stop raw timeout form]
         :or {timeout default-timeout}} (parse-args args)]
    (cond
      daemon (start-daemon!)

      stop (stop-daemon!)

      (str/blank? form)
      (do (binding [*out* *err*]
            (println "Usage: bb tools/cljd_repl.bb '(<clojuredart form>)'"))
          (System/exit 2))

      :else
      (try
        (print (call form timeout raw))
        (flush)
        (System/exit 0)
        (catch Exception e
          (binding [*out* *err*] (println (.getMessage e)))
          (System/exit 1))))))

(apply -main *command-line-args*)
