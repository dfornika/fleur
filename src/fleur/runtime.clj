(ns fleur.runtime
  "Construction of the CWL `runtime` object exposed to expressions as
   `runtime.*` (outdir, tmpdir, cores, ram, ...). See CommandLineTool.html
   §runtime and Process.html."
  (:require [fleur.expression :as expr])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn find-requirement
  "Return the requirement/hint of the given class name (e.g.
   \"ResourceRequirement\") from a tool, or nil. Supports both the
   list-of-maps and map-keyed-by-class shapes."
  [tool class-name]
  (let [lookup (fn [reqs]
                 (cond
                   (map? reqs)        (get reqs (keyword class-name))
                   (sequential? reqs) (first (filter #(= class-name (some-> (:class %) name))
                                                     reqs))
                   :else              nil))]
    (or (lookup (:requirements tool))
        (lookup (:hints tool)))))

(defn- create-temp-dir [prefix]
  (-> (Files/createTempDirectory prefix (make-array FileAttribute 0))
      .toAbsolutePath
      str))

(def ^:private default-ram
  "Default reserved RAM in mebibytes when no ResourceRequirement applies.
   (The CWL default `ramMin` is 256 MiB.)"
  256)

(defn- resource-values
  "Evaluate the ResourceRequirement `rr` fields (numbers or expressions over
   the tool's bound `inputs`) and return `{field-key number}` for each field
   that yields a number."
  [tool rr]
  (let [js? (boolean (find-requirement tool "InlineJavascriptRequirement"))
        context {:inputs (into {} (map (fn [[k v]] [k (:value v)]) (:inputs tool)))
                 :self nil :runtime {}
                 :fleur/expression-lib (:expressionLib (find-requirement tool "InlineJavascriptRequirement"))}]
    (into {}
          (for [[k v] rr
                :when (not= k :class)
                :let [x (if (string? v)
                          ;; an expression that cannot be evaluated here (e.g.
                          ;; inputs not bound yet) leaves the default
                          (try (expr/evaluate v context {:js? js?})
                               (catch Exception _ nil))
                          v)]
                :when (number? x)]
            [k x]))))

(defn- ceil-long [x] (long (Math/ceil (double x))))

(defn make-runtime
  "Build a CWL `runtime` object for `tool`.

   Options (all optional): `:outdir`, `:tmpdir` (created as fresh temp
   directories when omitted), `:cores`, `:ram`. `cores`/`ram`/`outdirSize`/
   `tmpdirSize` otherwise come from a ResourceRequirement (`<x>Min`, else
   `<x>Max`; numbers or expressions over the bound inputs, rounded up, as
   cwltool does), falling back to the number of available processors,
   256 MiB, and 1024 MiB."
  ([tool] (make-runtime tool {}))
  ([tool {:keys [outdir tmpdir cores ram]}]
   (let [rr (resource-values tool (find-requirement tool "ResourceRequirement"))
         pick (fn [mn mx] (some-> (or (get rr mn) (get rr mx)) ceil-long))]
     {:outdir (or outdir (create-temp-dir "fleur-out"))
      :tmpdir (or tmpdir (create-temp-dir "fleur-tmp"))
      :cores  (or cores
                  (pick :coresMin :coresMax)
                  (.availableProcessors (Runtime/getRuntime)))
      :ram    (or ram
                  (pick :ramMin :ramMax)
                  default-ram)
      :outdirSize (or (pick :outdirMin :outdirMax) 1024)
      :tmpdirSize (or (pick :tmpdirMin :tmpdirMax) 1024)})))
