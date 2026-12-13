(ns tech.thomascothran.solon.core.policy
  "Pure 3-tier policy router (:pass / :warn / :fail) with fail-closed error handling
   and deterministic exit code mapping.")

(defn verdict->exit-code
  "Map a 3-tier verdict to a CLI exit code.
   :pass -> 0
   :warn -> 0 (or 1 when :strict? is true)
   :fail -> 1"
  ([verdict] (verdict->exit-code verdict {}))
  ([verdict {:keys [strict?] :or {strict? false}}]
   (case verdict
     :pass 0
     :warn (if strict? 1 0)
     :fail 1
     2)))

(defn route
  "Route findings and fail-closed evaluation errors into a 3-tier policy decision.
   Any evaluation error (budget overflow, provider failure, unsupported scope) forces
   verdict :fail (fail-closed)."
  ([results] (route results {}))
  ([{:keys [findings errors evaluated-units skipped-units]} opts]
   (let [findings (vec (or findings []))
         errors (vec (or errors []))
         evaluated-units (vec (or evaluated-units []))
         skipped-units (vec (or skipped-units []))
         fail-count (count (filter #(= :fail (:severity %)) findings))
         warn-count (count (filter #(= :warn (:severity %)) findings))
         error-count (count errors)
         cached-count (count (filter #(and (map? %) (true? (:cached? %))) evaluated-units))
         verdict (cond
                   (or (pos? error-count) (pos? fail-count)) :fail
                   (pos? warn-count) :warn
                   :else :pass)
         exit-code (verdict->exit-code verdict opts)]
     (cond-> {:verdict verdict
              :exit-code exit-code
              :strict? (boolean (:strict? opts))
              :counts {:fail fail-count
                       :warn warn-count
                       :errors error-count
                       :evaluated (count evaluated-units)
                       :cached cached-count
                       :skipped (count skipped-units)}
              :findings findings
              :errors errors
              :evaluated-units evaluated-units
              :skipped-units skipped-units}
       (:git-scope opts) (assoc :git-scope (:git-scope opts))))))
