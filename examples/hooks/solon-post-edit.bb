#!/usr/bin/env bb
;; PostToolUse hook for Claude Code and Codex: runs Solon on the files the agent
;; just edited and shows it any violations. Setup is in README.md.
;;
;; Exit codes:
;;   0  no violations, or nothing to check
;;   2  violations, printed to stderr for the agent
;;   1  Solon itself failed (bad config, missing API key, ...)
(ns solon-post-edit
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn edited-paths
  "Claude Code sends one :file_path. Codex sends an apply_patch body in :command."
  [{:keys [file_path command]}]
  (if file_path
    [file_path]
    (map (comp str/trim second)
         (re-seq #"(?m)^\*\*\* (?:Add File|Update File|Move to): (.+)$" (or command "")))))

(defn git-info
  "The checkout or worktree containing DIR (:root) and the repository it belongs
   to (:repository), or nil."
  [dir]
  (let [{:keys [exit out]} (process/sh {:dir (str dir)}
                                       "git" "rev-parse" "--path-format=absolute"
                                       "--show-toplevel" "--git-common-dir")]
    (when (zero? exit)
      (zipmap [:root :repository] (str/split-lines out)))))

(let [{:keys [cwd tool_input]} (json/parse-string (slurp *in*) true)
      repository (:repository (git-info cwd))
      ;; Check any worktree of the session's repository, and nothing outside it.
      ;; Patches can also move files away, so skip paths that no longer exist.
      files-by-root (->> (edited-paths tool_input)
                         (map #(fs/canonicalize (fs/path cwd %)))
                         (filter fs/regular-file?)
                         distinct
                         (keep (fn [file]
                                 (let [info (git-info (fs/parent file))]
                                   (when (and info (= repository (:repository info)))
                                     [(:root info) (str file)]))))
                         (group-by first))
      failures (->> files-by-root
                    (map (fn [[root files]]
                           (apply process/sh {:dir root}
                                  "bb" "solon" "--root" root "--files" (map second files))))
                    (remove (comp zero? :exit))
                    doall)]
  (when (seq failures)
    (binding [*out* *err*]
      (doseq [{:keys [out err]} failures]
        (println (str/trim (str out err)))))
    (System/exit (if (some #(= 1 (:exit %)) failures) 2 1))))
