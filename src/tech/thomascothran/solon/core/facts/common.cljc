(ns tech.thomascothran.solon.core.facts.common
  "Shared pure .cljc utilities for language fact normalizers and core.facts."
  (:require [clojure.string :as str]))

(defn empty-code-facts
  "Return an empty canonical code facts map."
  []
  {:namespaces []
   :requires []
   :definitions []
   :var-usages []
   :errors []})

(defn slice-source
  "Extract exact substring from CONTENT using a 1-based location map
   {:line :col :end-line :end-col} (where :col is 1-based inclusive and
   :end-col is 1-based exclusive, matching clj-kondo and edamame).
   Returns nil when bounds are absent or out of range."
  [content {:keys [line col end-line end-col]}]
  (when (and (string? content)
             (integer? line) (integer? col)
             (integer? end-line) (integer? end-col)
             (pos? line) (pos? col)
             (>= end-line line))
    (let [lines (str/split content #"\r?\n" -1)
          n-lines (count lines)]
      (when (<= end-line n-lines)
        (let [start-idx (dec line)
              end-idx (dec end-line)]
          (if (= start-idx end-idx)
            (let [s (nth lines start-idx)
                  c0 (max 0 (min (count s) (dec col)))
                  c1 (max c0 (min (count s) (dec end-col)))]
              (subs s c0 c1))
            (let [first-s (nth lines start-idx)
                  first-part (subs first-s (max 0 (min (count first-s) (dec col))))
                  mid-parts (subvec lines (inc start-idx) end-idx)
                  last-s (nth lines end-idx)
                  last-part (subs last-s 0 (max 0 (min (count last-s) (dec end-col))))]
              (str/join "\n" (concat [first-part] mid-parts [last-part])))))))))
