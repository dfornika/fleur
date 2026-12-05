(ns fleur.process
  "Run a CWL process, dispatching on its `class`. This is the uniform entry
   point over the process types Fleur supports (CommandLineTool, ExpressionTool,
   and Workflow); workflow steps also run through here."
  (:require [clojure.string :as str]
            [fleur.command-line-tool :as clt]
            [fleur.engine :as engine]
            [fleur.expression-tool :as et]
            [fleur.preprocess :as pre]
            [fleur.staging :as stg]
            [fleur.validate :as validate]))

(defn req->class-map
  "Normalize a requirements/hints collection (list-of-maps or map-by-class) into
   {class-keyword spec}."
  [reqs]
  (cond
    (map? reqs)        (into {} (map (fn [[k v]] [(keyword (name k)) (or v {})]) reqs))
    (sequential? reqs) (into {} (map (fn [m] [(keyword (name (:class m))) (dissoc m :class)]) reqs))
    :else              {}))

(def ^:private job-requirements-key
  "The input-object key carrying requirements (CWL v1.2 `cwl:requirements`)."
  (keyword "cwl:requirements"))

(defn apply-job-requirements
  "Split CWL `cwl:requirements` out of an input object: returns `[tool inputs]`
   with those requirements merged into the process's `:requirements`, taking
   precedence over the document's own (and over hints of the same class)."
  [tool provided-inputs]
  (if-let [jreqs (not-empty (req->class-map (get provided-inputs job-requirements-key)))]
    [(-> tool
         (assoc :requirements (merge (req->class-map (:requirements tool)) jreqs))
         (cond-> (:hints tool)
           (update :hints #(not-empty (apply dissoc (req->class-map %) (keys jreqs))))))
     (dissoc provided-inputs job-requirements-key)]
    [tool (dissoc provided-inputs job-requirements-key)]))

(defn run
  "Run an already-parsed CWL process `tool` against `provided-inputs`,
   dispatching on its `:class`. `opts` are passed through to the process-specific
   runner (see `fleur.command-line-tool/run` for the run options: `:outdir`,
   `:workdir`, `:executor`, ...). The document is assumed to be preprocessed/normalized — use `run-file`
   (or preprocess first) for raw CWL that needs type-DSL/`$import`/`$graph`
   handling."
  ([tool provided-inputs] (run tool provided-inputs {}))
  ([tool provided-inputs opts]
   ;; A top-level call sets up the run (executor, work dir, session) and, with
   ;; `:outdir`, publishes the final outputs there; nested calls (workflow
   ;; steps) reuse the enclosing run. See `fleur.engine/with-run`.
   (engine/with-run
     (assoc opts :fleur.engine/inputs provided-inputs)
     (fn [opts]
       (let [[tool provided-inputs] (apply-job-requirements tool provided-inputs)]
         (case (some-> (:class tool) name)
           "CommandLineTool" (clt/run tool provided-inputs opts)
           "ExpressionTool"  (et/run tool provided-inputs opts)
           ;; Resolved at call time to avoid a compile-time cycle
           ;; (fleur.workflow requires fleur.process to run its steps).
           "Workflow"        ((requiring-resolve 'fleur.workflow/run) tool provided-inputs opts)
           (throw (ex-info (str "Unsupported process class: " (pr-str (:class tool)))
                           {:class (:class tool)}))))))))

(defn load-document
  "Check a CWL file's version features (`fleur.validate/check-versions!`) and
   preprocess it (`fleur.preprocess/preprocess-file`, cwljava by default;
   `opts`: `:backend`, `:basedir`). Returns the process, ready for `run-loaded`."
  ([f] (load-document f {}))
  ([f opts]
   (validate/check-versions! (first (str/split (str f) #"#" 2)))
   (pre/preprocess-file f (select-keys opts [:backend :basedir]))))

(defn run-loaded
  "Run a process from `load-document` against `provided-inputs`."
  [doc provided-inputs opts]
  (run doc
       ;; job File formats may use the document's $namespaces prefixes
       (stg/expand-formats provided-inputs (:fleur/namespaces doc))
       opts))

(defn run-file
  "Preprocess a CWL file (via `fleur.preprocess/preprocess-file`, cwljava by
   default) and run the resulting process against `provided-inputs`. `opts` flow
   to both the preprocessor (`:backend`, `:basedir`) and the runner. This is the
   end-to-end entry point for running a CWL document from disk."
  ([f provided-inputs] (run-file f provided-inputs {}))
  ([f provided-inputs opts]
   (run-loaded (load-document f opts) provided-inputs opts)))
