(ns fleur.workflow
  "Execution of CWL `Workflow` processes (static-DAG; supports scatter/gather,
   conditional `when`, and multi-source `linkMerge`).

   A Workflow wires `steps` together: each step's `in` entries pull from a
   `source` (a workflow input id, or a `stepid/outputid` from an upstream step),
   and the workflow's `outputs` pull from step outputs via `outputSource`. We
   model the step dependencies as an ubergraph digraph (rejecting cycles) and
   schedule by dataflow: each step starts once the steps it draws from are done,
   so independent steps and scatter jobs run concurrently; each step's outputs
   go into an environment that later steps and the workflow outputs read from."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [ubergraph.core :as uber]
            [ubergraph.alg :as alg]
            [fleur.command-line-tool :as clt]
            [fleur.engine :as engine]
            [fleur.expression :as expr]
            [fleur.log :as log]
            [fleur.preprocess :as pre]
            [fleur.remote :as remote]
            [fleur.process :as process]
            [fleur.staging :as stg]
            [fleur.types :as types]
            [fleur.validate :as validate]))

;;; ---------------------------------------------------------------------------
;;; Normalization: CWL allows map (id -> spec) and list ({:id ...}) forms
;;; ---------------------------------------------------------------------------

(defn- id-map
  "Normalize a CWL map-or-list of identified things into {id-keyword spec}.
   A bare (non-map) spec value is treated as a `:type` shorthand."
  [x]
  (cond
    (map? x)        (into {} (map (fn [[k v]]
                                    [(keyword (name k)) (if (map? v) v {:type v})])
                                  x))
    (sequential? x) (into {} (map (fn [m] [(keyword (name (:id m))) (dissoc m :id)]) x))
    :else           {}))

(defn- normalize-in
  "Normalize a step's `in` into {input-id {:source .. :default .. :valueFrom ..}}.
   Shorthands: `param: source` and `param: [s1 s2]` become `{:source ...}`."
  [in]
  (cond
    (map? in)        (into {} (map (fn [[k v]]
                                     [(keyword (name k))
                                      (cond
                                        (map? v)        v
                                        (sequential? v) {:source (vec v)}
                                        :else           {:source v})])
                                   in))
    (sequential? in) (into {} (map (fn [m] [(keyword (name (:id m))) (dissoc m :id)]) in))
    :else            {}))

(defn- normalize-out
  "Normalize a step's `out` into a vector of output-id keywords."
  [out]
  (mapv (fn [o] (keyword (name (if (map? o) (:id o) o)))) out))

(defn- leaf-keyword
  "The leaf name of a (possibly cwljava-scoped) identifier, as a keyword:
   `file:...#add/x` -> :x, `n` -> :n, `:x` -> :x (already-normalized keywords
   pass through)."
  [s]
  (-> (if (keyword? s) (name s) (str s))
      (str/split #"#") last (str/split #"/") last keyword))

(defn- normalize-scatter
  "Normalize a step's `scatter` (a single id or a list) into a vector of leaf
   input-id keywords."
  [scatter]
  (mapv leaf-keyword (if (sequential? scatter) scatter [scatter])))

(defn- normalize-steps
  [steps]
  (letfn [(norm [m] (-> m
                        (update :in normalize-in)
                        (update :out normalize-out)
                        (cond->
                         (:scatter m)       (update :scatter normalize-scatter)
                         (:scatterMethod m) (update :scatterMethod #(keyword (name %))))))]
    (cond
      (map? steps)        (into {} (map (fn [[k v]] [(keyword (name k)) (norm v)]) steps))
      (sequential? steps) (into {} (map (fn [m] [(keyword (name (:id m))) (norm (dissoc m :id))]) steps))
      :else               {})))

;;; ---------------------------------------------------------------------------
;;; Source canonicalization
;;; ---------------------------------------------------------------------------

(defn- canonical-source
  "Reduce a source ref to Fleur's form given the workflow's `step-ids`.

   cwljava scopes an inline sub-workflow's refs with the enclosing step id, so
   inside a sub-workflow `x` arrives as `inner/x` and `double/out` as
   `inner/double/out`. Fleur's convention is `stepid/outputid` (one slash) or a
   bare workflow-input id (no slash). We keep the last two segments when the
   second-to-last names a known step, else the last segment. Idempotent on refs
   that are already in Fleur form."
  [step-ids src]
  (if-not (string? src)
    src
    (let [segs (str/split src #"/")
          n    (count segs)]
      (if (and (>= n 2)
               (contains? step-ids (keyword (nth segs (- n 2)))))
        (str/join "/" (subvec segs (- n 2)))
        (peek segs)))))

(defn- canonicalize-sources
  "Rewrite every step `:in` `:source` and every output `:outputSource` in the
   (normalized) workflow to Fleur's canonical form (see `canonical-source`)."
  [steps outputs]
  (let [step-ids (set (keys steps))
        canon    (fn [s] (if (vector? s)
                           (mapv #(canonical-source step-ids %) s)
                           (canonical-source step-ids s)))]
    [(into {} (for [[sid step] steps]
                [sid (update step :in
                             (fn [in] (into {} (for [[iid spec] in]
                                                 [iid (cond-> spec
                                                        (:source spec) (update :source canon))]))))]))
     (into {} (for [[oid spec] outputs]
                [oid (cond-> spec
                       (:outputSource spec) (update :outputSource canon))]))]))

;;; ---------------------------------------------------------------------------
;;; Dependency graph
;;; ---------------------------------------------------------------------------

(defn- source->step
  "The upstream step id referenced by a source string (`stepid/outputid`), or
   nil when the source is a workflow input."
  [src]
  (when (string? src)
    (let [i (.indexOf src "/")]
      (when (pos? i) (keyword (subs src 0 i))))))

(defn- step-sources [step]
  (mapcat (fn [[_ spec]]
            (let [s (:source spec)]
              (cond (vector? s) s (some? s) [s] :else nil)))
          (:in step)))

(defn dependency-graph
  "An ubergraph digraph over the (normalized) steps, with an edge from each
   upstream step to the steps that consume its outputs. Suitable for
   `ubergraph.alg/topsort` and `ubergraph.core/viz-graph`."
  [steps]
  (let [g (apply uber/digraph (keys steps))]
    (reduce (fn [g [sid step]]
              (reduce (fn [g src]
                        (if-let [dep (source->step src)]
                          (uber/add-directed-edges g [dep sid])
                          g))
                      g
                      (step-sources step)))
            g
            steps)))

(defn- step-order
  "Topological order of the step ids, or throw if the workflow has a cycle."
  [steps]
  (or (alg/topsort (dependency-graph steps))
      (throw (ex-info "Workflow dependency graph has a cycle" {:steps (keys steps)}))))

;;; ---------------------------------------------------------------------------
;;; Execution
;;; ---------------------------------------------------------------------------

(defn- loads-contents?
  "True when a workflow input / step input spec requests `loadContents`
   (top-level, or on a v1.0-style `inputBinding`)."
  [spec]
  (boolean (or (:loadContents spec) (get-in spec [:inputBinding :loadContents]))))

(defn- seed-environment
  "Seed the environment with workflow input values, keyed by input id string:
   the provided job value (resolved against `job-basedir`), else the declared
   default (resolved against `doc-basedir`). Resolving here means downstream
   steps receive absolute File paths regardless of the runner's cwd."
  [inputs provided job-basedir doc-basedir]
  (into {} (map (fn [[iid spec]]
                  [(name iid) (cond-> (if (contains? provided iid)
                                        (stg/resolve-value job-basedir (get provided iid))
                                        (stg/resolve-value doc-basedir (:default spec)))
                                (loads-contents? spec) stg/load-contents-value)])
                inputs)))

(defn- merge-sources
  "Combine the values pulled for a multi-source ref per `linkMerge`:
   `merge_nested` (the default, when omitted) keeps one entry per source;
   `merge_flattened` concatenates, flattening array-valued sources by one level.
   Any other `linkMerge` value is a fatal error."
  [values link-merge]
  (case (some-> link-merge name)
    (nil "merge_nested") (vec values)
    "merge_flattened"    (vec (mapcat #(if (sequential? %) % [%]) values))
    (throw (ex-info (str "Unknown linkMerge method: " (pr-str link-merge))
                    {:linkMerge link-merge}))))

(defn pick-value
  "Apply a CWL `pickValue` method to `v` (the value after `linkMerge`; a
   non-array value is treated as a one-element list):
   - `first_non_null`: the first non-null element; fatal if all are null.
   - `the_only_non_null`: the single non-null element; fatal unless exactly one.
   - `all_non_null`: the array of non-null elements (possibly empty).
   No method (nil) returns `v` unchanged. `what` names the parameter for error
   messages."
  [v method what]
  (if (nil? method)
    v
    (let [non-null (filterv some? (if (sequential? v) v [v]))]
      (case (name method)
        "first_non_null"
        (if (seq non-null)
          (first non-null)
          (throw (ex-info (str "pickValue first_non_null: all sources for '" what "' are null")
                          {:pickValue method :param what})))
        "the_only_non_null"
        (if (= 1 (count non-null))
          (first non-null)
          (throw (ex-info (str "pickValue the_only_non_null: expected exactly one non-null source for '"
                               what "', got " (count non-null))
                          {:pickValue method :param what :n (count non-null)})))
        "all_non_null"
        non-null
        (throw (ex-info (str "Unknown pickValue method: " (pr-str method))
                        {:pickValue method :param what}))))))

(defn- resolve-linked
  "Resolve a source ref (a single id string, or a vector of them) from the
   environment, applying `linkMerge` when it draws from multiple sources and
   then `pickValue` (when given). Used for both step-input `source` and
   workflow-output `outputSource`."
  ([env src link-merge] (resolve-linked env src link-merge nil nil))
  ([env src link-merge pick what]
   (let [v (cond
             (nil? src)    nil
             (vector? src) (if (and (= 1 (count src)) (nil? link-merge))
                             ;; A single-item source list without linkMerge is
                             ;; not wrapped in a list (CWL; cwltool).
                             (get env (first src))
                             (merge-sources (mapv #(get env %) src) link-merge))
             :else         (get env src))]
     (if (and pick (some? src)) (pick-value v pick what) v))))

(defn- resolve-in
  "Resolve one step input's value from the environment, applying `linkMerge` when
   the input draws from multiple sources (a vector `source`), then `pickValue`."
  [env spec what]
  (resolve-linked env (:source spec) (:linkMerge spec) (:pickValue spec) what))

(defn- resolve-step-base
  "Resolve a step's inputs into a job map {input-id value} by pulling each
   `source` from the environment (applying `linkMerge` for multi-source inputs,
   falling back to `default`). `valueFrom` is applied separately by
   `apply-value-from`, so that for a scattered step it can run per scatter job."
  [step env]
  (into {} (for [[inp-id spec] (:in step)]
             [inp-id (let [v (resolve-in env spec (name inp-id))]
                       (cond-> (if (and (nil? v) (contains? spec :default)) (:default spec) v)
                         (loads-contents? spec) stg/load-contents-value))])))

(defn- apply-value-from
  "Apply each input's `valueFrom` to a resolved job map `base`, evaluating with
   `self` bound to that input's value and `inputs` to `base`. For a scattered
   step this runs per scatter job, so `self` is the individual scattered element
   (CWL: `valueFrom` is evaluated after scattering)."
  [in-specs base js?]
  (into {} (for [[inp-id spec] in-specs]
             [inp-id (if (:valueFrom spec)
                       (expr/evaluate (:valueFrom spec)
                                      {:inputs base :self (get base inp-id) :runtime {}}
                                      {:js? js?})
                       (get base inp-id))])))

(defn- restrict-job
  "The part of a step job that `tool` declares as inputs: step inputs that the
   run process does not declare are only visible to `valueFrom`/`when` (CWL;
   cwltool drops them from the process's input object)."
  [tool job]
  (select-keys job (keys (id-map (:inputs tool)))))

(defn- run-ref->path
  "Resolve a step `run` string reference to a filesystem path: strip a `file:`
   URI scheme (cwljava resolves `run` to `file://` URIs), and resolve relative
   references against `basedir`."
  [run basedir]
  (let [p (cond
            (str/starts-with? run "file://") (subs run (count "file://"))
            (str/starts-with? run "file:")   (subs run (count "file:"))
            :else                            run)]
    (if (str/starts-with? p "/") p (str (io/file basedir p)))))

(defonce ^:private preprocess-lock (Object.))

(defn- step-process
  "The process a step runs: an inline process map, or a CWL file referenced by
   `run` (loaded and preprocessed via `fleur.preprocess`; an http(s) URL is
   downloaded first, see `fleur.remote`). `opts` may carry a
   `:backend` for preprocessing referenced files."
  [step basedir opts]
  (let [run (:run step)]
    (cond
      (map? run)    run
      ;; Steps now load concurrently; serialize document loading, as the
      ;; preprocessing backends (cwljava, schema-salad) aren't known to be
      ;; thread-safe.
      ;; A URL (e.g. a bio-cwl-tools tool) is downloaded into the work
      ;; dir and loaded as that URL (fleur.remote).
      (remote/remote? run)
      (locking preprocess-lock
        (let [{:keys [path uri]} (remote/resolve-ref
                                  run {:workdir (:workdir opts)
                                       :run-key (:session-id opts)})]
          (pre/preprocess-file path (assoc (select-keys opts [:backend]) :uri uri))))
      (string? run) (locking preprocess-lock
                      (pre/preprocess-file (run-ref->path run basedir)
                                           (select-keys opts [:backend])))
      :else         (throw (ex-info "Step :run must be a process map or a file path"
                                    {:run run})))))

(defn inherit-requirements
  "Propagate requirements and hints onto a step's process (CWL requirement
   inheritance): the most specific entry of a class wins — the process's own,
   then the step's, then the workflow's. A requirement at any level beats a
   hint of the same class, so inherited requirements override the process's
   hints (and such hints are dropped)."
  [workflow step tool]
  (let [reqs  (merge (process/req->class-map (:requirements workflow))
                     (process/req->class-map (:requirements step))
                     (process/req->class-map (:requirements tool)))
        hints (apply dissoc
                     (merge (process/req->class-map (:hints workflow))
                            (process/req->class-map (:hints step))
                            (process/req->class-map (:hints tool)))
                     (keys reqs))]
    (cond-> tool
      (seq reqs)  (assoc :requirements reqs)
      true        (dissoc :hints)
      (seq hints) (assoc :hints hints))))

;;; ---------------------------------------------------------------------------
;;; Task tags (Fleur extension `fleur:tag` on a step)
;;; ---------------------------------------------------------------------------

(defn- with-tag
  "`opts` carrying the step's evaluated `fleur:tag` (`:fleur/tag`) for the
   tasks it runs (nested sub-workflow tasks inherit it unless an inner step
   has its own). The expression sees the step's input object `job`, as `when`
   does. A failing or null tag is dropped with a warning: tags are display
   only."
  [opts step-name tag-expr job js?]
  (if (nil? tag-expr)
    opts
    (let [v (try (expr/evaluate tag-expr {:inputs job :self nil :runtime {}} {:js? js?})
                 (catch Exception e
                   (log/config-warning! {:step step-name
                                         :message (str step-name ": tag " (pr-str tag-expr)
                                                       " failed: " (ex-message e))})
                   nil))
          v (cond (nil? v) nil
                  (string? v) (when-not (str/blank? v) v)
                  :else (expr/py-json-dumps v))]
      (if v (assoc opts :fleur/tag v) opts))))

;;; ---------------------------------------------------------------------------
;;; Conditional execution (CWL Workflow.yml "Conditional execution")
;;; ---------------------------------------------------------------------------

(defn- passes-when?
  "Evaluate a step's `when` guard against its input object `job`. A step with no
   `when` always runs. The expression must evaluate to a boolean; anything else
   is a fatal error (CWL). A skipped step produces null for all outputs."
  [when-expr job js?]
  (if (nil? when-expr)
    true
    (let [r (expr/evaluate when-expr {:inputs job :self nil :runtime {}} {:js? js?})]
      (if (boolean? r)
        r
        (throw (ex-info "when expression must evaluate to true or false"
                        {:when when-expr :result r}))))))

(defn- skipped-outputs
  "The output map of a skipped step: null for every declared output id."
  [out-ids]
  (into {} (map (fn [o] [o nil]) out-ids)))

;;; ---------------------------------------------------------------------------
;;; Scatter / gather (CWL Workflow.yml "Scatter/gather")
;;; ---------------------------------------------------------------------------

(defn- cartesian
  "Cartesian product of `colls` (a seq of seqs) as a vector of combo vectors, in
   row-major order (the first collection varies slowest)."
  [colls]
  (reduce (fn [acc coll] (vec (for [a acc b coll] (conj a b))))
          [[]]
          colls))

(defn- assoc-combo
  "Assoc one element of each scattered input into `base-job` (a single scatter job)."
  [base-job scatter combo]
  (reduce (fn [j [p v]] (assoc j p v)) base-job (map vector scatter combo)))

(defn- nested-jobs
  "Build the nested job structure for `nested_crossproduct`: an N-deep nesting of
   vectors (one level per scattered input) whose leaves are job maps."
  [base-job scatter arrays]
  (if (empty? scatter)
    base-job
    (let [[p & ps] scatter
          [arr & arrs] arrays]
      (mapv (fn [e] (nested-jobs (assoc base-job p e) ps arrs)) arr))))

(defn- scatter-jobs
  "Decompose `base-job` into scatter jobs over the `scatter` input ids per
   `method`. Returns a flat vector of job maps (single input, `:dotproduct`,
   `:flat_crossproduct`) or a nested structure of them (`:nested_crossproduct`)."
  [base-job scatter method]
  (let [arrays (map #(get base-job %) scatter)]
    (if (= 1 (count scatter))
      ;; A single scattered input: methods are equivalent to a simple scatter.
      (mapv #(assoc base-job (first scatter) %) (first arrays))
      (case method
        :dotproduct
        (let [lens (map count arrays)]
          (when-not (apply = lens)
            (throw (ex-info "scatterMethod dotproduct requires equal-length arrays"
                            {:scatter scatter :lengths lens})))
          (mapv #(assoc-combo base-job scatter (mapv (fn [a] (nth a %)) arrays))
                (range (first lens))))

        :flat_crossproduct
        (mapv #(assoc-combo base-job scatter %) (cartesian arrays))

        :nested_crossproduct
        (nested-jobs base-job scatter arrays)

        (throw (ex-info "scatterMethod is required when scattering over multiple inputs"
                        {:scatter scatter :method method}))))))

(defn- run-scatter
  "Run `tool` once per scatter job — concurrently, bounded by the executor — and
   gather each of `out-ids` into an output array (nested for
   `:nested_crossproduct`), returning `[{out-id gathered} n-jobs]`. Each
   scattered input must be an array (CWL implicitly wraps a scattered parameter's
   type in an array); a missing or non-array value is a fatal error. If any
   scattered input is an *empty* array, all outputs are empty arrays and no jobs
   run (CWL scatter rule); `nested_crossproduct` keeps the outer nesting
   (`[[] []]` when the second input is empty). Each scatter job then has `valueFrom` applied (so a
   scattered input's `valueFrom` sees `self` = its element) and its `when` guard
   evaluated; skipped jobs contribute null to the output arrays. Job `i` runs
   with task path `<step path>/i`, so identical jobs get distinct work dirs."
  [tool base-job {:keys [step path scatter method out-ids in-specs when-expr tag-expr js? opts]}]
  (let [arrays (map #(get base-job %) scatter)
        run (engine/run-context opts)
        key (str/join "/" path)]
    (doseq [[p v] (map vector scatter arrays)]
      (when-not (sequential? v)
        (throw (ex-info (str "scattered input " p " must be an array, got "
                             (if (nil? v) "nil (missing)" (pr-str v)))
                        {:input p :value v :scatter scatter}))))
    ;; nested_crossproduct keeps its nesting even when an inner array is
    ;; empty (e.g. [[] []]), so it is built normally below.
    (if (and (some empty? arrays)
             (not (and (= method :nested_crossproduct) (> (count scatter) 1))))
      (do (log/scatter-start! {:step step :path key :n 0 :method method})
          (log/scatter-done! {:step step :path key :n 0 :run-msecs 0})
          [(into {} (map (fn [o] [o []]) out-ids)) 0])
      (let [jobs     (scatter-jobs base-job scatter method)
            leaves   (vec (flatten jobs))
            n        (count leaves)
            t0       (log/now-nanos)
            _        (log/scatter-start! {:step step :path key :n n :method method})
            done     (atom 0)
            futs     (map-indexed
                      (fn [i node]
                        (engine/async
                         (fn []
                           (engine/check-cancelled! run)
                           (let [job (apply-value-from in-specs node js?)
                                 out (if (passes-when? when-expr job js?)
                                       (:boundOutputs (process/run tool (restrict-job tool job)
                                                                   (-> opts
                                                                       (assoc :task-path (conj path i))
                                                                       (with-tag step tag-expr job js?))))
                                       (skipped-outputs out-ids))]
                             (log/scatter-progress! {:step step :path key :done (swap! done inc) :n n})
                             out))))
                      leaves)
            results  (engine/await-all run futs)
            idx      (atom -1)
            rebuild  (fn rebuild [node]
                       (if (map? node) (nth results (swap! idx inc)) (mapv rebuild node)))
            structured (rebuild jobs)
            gather   (fn gather [o node]
                       (if (map? node) (get node o) (mapv #(gather o %) node)))]
        (log/scatter-done! {:step step :path key :n n :run-msecs (log/msecs-since t0)})
        [(into {} (map (fn [o] [o (gather o structured)]) out-ids)) n]))))

(defn- run-step
  "Run one step once its upstream steps are done: resolve its job from `env`,
   evaluate `when`, run (or scatter) its process, and return the environment
   entries `{\"stepid/outputid\" value}` it contributes."
  [workflow sid step env {:keys [basedir js? opts]}]
  (let [tool (inherit-requirements workflow step (step-process step basedir opts))
        base (resolve-step-base step env)
        step-name (name sid)
        path (conj (vec (:task-path opts)) step-name)
        key (str/join "/" path)
        step-opts (assoc opts :task-path path)
        scatter? (boolean (:scatter step))
        ;; non-scatter: apply valueFrom now; a scattered step applies it per job
        ;; inside run-scatter. A non-scatter step whose `when` is false is
        ;; skipped wholesale.
        job (when-not scatter? (apply-value-from (:in step) base js?))
        skipped? (and (not scatter?)
                      (not (passes-when? (:when step) job js?)))
        t0 (log/now-nanos)
        _ (log/step-start! {:step step-name :path key :class (some-> (:class tool) name)})
        [outs n-tasks] (cond
                         scatter?
                         (run-scatter tool base {:step step-name
                                                 :path path
                                                 :scatter (:scatter step)
                                                 :method (:scatterMethod step)
                                                 :out-ids (:out step)
                                                 :in-specs (:in step)
                                                 :when-expr (:when step)
                                                 :tag-expr (:fleur/tag step)
                                                 :js? js?
                                                 :opts step-opts})
                         skipped?
                         [(skipped-outputs (:out step)) nil]

                         :else
                         [(:boundOutputs (process/run tool (restrict-job tool job)
                                                      (with-tag step-opts step-name (:fleur/tag step) job js?)))
                          nil])]
    (if skipped?
      (log/step-skipped! {:step step-name :path key})
      (log/step-done! (cond-> {:step step-name :path key :run-msecs (log/msecs-since t0)}
                        scatter? (assoc :n-tasks n-tasks))))
    (into {} (map (fn [out-id] [(str step-name "/" (name out-id)) (get outs out-id)])
                  (:out step)))))

(def ^:private scalar-types
  #{"null" "boolean" "int" "long" "float" "double" "string" "File" "Directory"})

(defn- type-names
  "The member types of a (possibly union) CWL type, as name strings (records,
   arrays and enums as their `type` name)."
  [t]
  (cond
    (sequential? t) (mapcat type-names t)
    (map? t)        [(some-> (:type t) name)]
    (nil? t)        []
    :else           [(name t)]))

(defn- check-output-shape
  "A minimal workflow-output type check: an array value for an output whose
   declared type admits no array (only scalar types) is a fatal error — e.g. an
   `all_non_null` pickValue feeding a non-array output. Returns `v`."
  [oid ospec v]
  (let [ts (type-names (:type ospec))]
    (when (and (sequential? v) (seq ts) (every? scalar-types ts))
      (throw (ex-info (str "Workflow output '" (name oid) "' has type "
                           (pr-str (:type ospec)) " but its value is an array")
                      {:output oid :type (:type ospec)})))
    v))

(defn- run*
  [workflow provided-inputs {:keys [basedir job-basedir] :as opts}]
  (let [basedir (or basedir (System/getProperty "user.dir"))
        job-basedir (or job-basedir basedir)
        inputs (id-map (:inputs workflow))
        [steps outputs] (canonicalize-sources (normalize-steps (:steps workflow))
                                              (id-map (:outputs workflow)))
        env0 (let [env (seed-environment inputs provided-inputs job-basedir basedir)]
               ;; a top-level workflow discovers its inputs' secondaryFiles
               (if (:fleur/nested? opts)
                 env
                 (reduce-kv (fn [env iid spec]
                              (update env (name iid) #(clt/param-secondary-files workflow spec %)))
                            env
                            inputs)))
        ;; absent optional record fields -> null (cwltool's input validation)
        env0 (let [defs (types/schema-defs workflow)]
               (reduce-kv (fn [env iid spec]
                            (let [k (name iid)]
                              (if (and (:type spec) (some? (get env k)))
                                (update env k #(types/fill-record-nulls (:type spec) % defs))
                                env)))
                          env0
                          inputs))
        _ (validate/validate-inputs!
           (assoc workflow :inputs (into {} (map (fn [[iid spec]] [iid (assoc spec :value (get env0 (name iid)))])
                                                 inputs)))
           {:js? (clt/inline-javascript? workflow)})
        js? (clt/inline-javascript? workflow)
        ;; A step's job is assembled from the workflow document (step-input
        ;; `default`/`valueFrom`) and upstream outputs (already absolute), never
        ;; from a job file — so relative File paths in it are document-relative.
        ;; Run steps with :job-basedir pinned to the document base. (The
        ;; workflow's own provided-inputs were already resolved against the real
        ;; job base in seed-environment.)
        step-opts (assoc opts :basedir basedir :job-basedir basedir :fleur/nested? true)
        order (step-order steps)
        run (engine/run-context opts)
        wf-name (or (some-> (:label workflow)) (some-> (:id workflow) name) "workflow")
        wf-t0 (log/now-nanos)
        _ (log/workflow-start! {:name wf-name :n-steps (count order) :steps (mapv name order)
                                :path (str/join "/" (:task-path opts))})
        ;; Dataflow: each step is a future that starts (on a virtual thread) once
        ;; the futures of the steps it draws from have completed. Independent
        ;; steps — and scatter jobs within a step — therefore run concurrently,
        ;; bounded by the executor's admission. Created in topological order so
        ;; every dependency's future already exists.
        futs (reduce
              (fn [futs sid]
                (let [step (get steps sid)
                      deps (->> (step-sources step) (keep source->step) distinct
                                (filter #(contains? steps %)))
                      dep-futs (mapv futs deps)]
                  (assoc futs sid
                         (engine/after
                          dep-futs
                          (fn []
                            (engine/check-cancelled! run)
                            (run-step workflow sid step
                                      (reduce (fn [env ^java.util.concurrent.CompletableFuture f]
                                                (merge env (.join f)))
                                              env0 dep-futs)
                                      {:basedir basedir :js? js? :opts step-opts}))))))
              {}
              order)
        ;; Fail fast: the first failing step cancels in-flight tasks and its
        ;; error (not the resulting cancellations) is rethrown.
        env (apply merge env0 (engine/await-all run (vals futs)))
        bound (into {} (for [[oid ospec] outputs]
                         [oid (check-output-shape
                               oid ospec
                               (resolve-linked env (:outputSource ospec) (:linkMerge ospec)
                                               (:pickValue ospec) (name oid)))]))]
    (log/workflow-done! {:name wf-name :run-msecs (log/msecs-since wf-t0) :path (str/join "/" (:task-path opts))})
    (assoc workflow :boundOutputs bound)))

(defn run
  "Run a Workflow against `provided-inputs`, returning it with `:boundOutputs`.

   Steps are scheduled by dataflow: a step starts as soon as every step it draws
   from has finished, so independent steps and scatter jobs run concurrently
   (bounded by the run's executor; CommandLineTool steps run as tasks in their
   own work directories, ExpressionTools and `when` guards evaluate in-process).
   Each step's declared outputs are stored in the environment under
   `\"stepid/outputid\"` for downstream steps and the workflow outputs
   (`outputSource`) to consume. On the first failure, in-flight tasks are
   cancelled and that failure is rethrown. `opts` (e.g. `:basedir`, `:outdir`,
   `:workdir`) are as for `fleur.process/run`."
  ([workflow provided-inputs] (run workflow provided-inputs {}))
  ([workflow provided-inputs opts]
   (engine/with-run opts #(run* workflow provided-inputs %))))
