(ns fleur.source
  "Where a step of a recorded run is defined: its entry in the workflow's CWL
   file and the tool it runs. Reads the files as they are on disk now (plain
   YAML, not preprocessed), so what you see is what you would edit. Tools
   referenced by URL come from the copy the run downloaded (`fleur.remote`)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.files :as files]
            [fleur.remote :as remote])
  (:import [java.net URI]))

(def ^:private parsed
  ;; path -> [mtime value]: a view of many tasks reads the same few files
  (atom {}))

(defn- read-cwl [path]
  (let [f (io/file path)
        stamp (.lastModified f)
        [t v] (get @parsed path)]
    (if (and t (= t stamp))
      v
      (let [[v] (when (.isFile f) (files/data f))]
        (swap! parsed #(assoc (if (< (count %) 200) % {}) path [stamp v]))
        v))))

(defn- short-id
  "`#main/align` and `align` both name `align`."
  [id]
  (last (str/split (str (if (keyword? id) (subs (str id) 1) id)) #"[#/]")))

(defn- named
  "The entry `id` of `coll`: a map by id, or a list of maps with an `:id`."
  [coll id]
  (if (map? coll)
    (some (fn [[k v]] (when (= id (short-id k)) v)) coll)
    (some #(when (= id (short-id (:id %))) %) coll)))

(defn- process-at
  "The process at `location` (a path or URL, maybe with a `#fragment`):
   `{:location :file :process}`; `:file` is what to read it from."
  [location workdir]
  (let [[loc frag] (str/split location #"#" 2)
        file (if (remote/remote? loc)
               (str (remote/cache-file (remote/cache-dir workdir) loc))
               loc)
        doc (read-cwl file)]
    {:location location :file file
     :process (if-let [graph (:$graph doc)]
                (named graph (short-id (or (not-empty frag) "main")))
                doc)}))

(defn- resolve-ref
  "The location `ref` names when used in the document at `location`."
  [ref location]
  (let [[base] (str/split location #"#" 2)]
    (cond
      (remote/remote? ref)          ref
      (str/starts-with? ref "#")    (str base ref)
      (str/starts-with? ref "file:") (str (files/file-of ref))
      (remote/remote? base)         (str (.resolve (URI. base) ^String ref))
      (.isAbsolute (io/file ref))   ref
      :else (str (.normalize (.toPath (io/file (.getParentFile (io/file base)) ref)))))))

(defn- run-target
  "The process a step definition runs, as `process-at` returns it; an inline
   one belongs to the same file."
  [step at workdir]
  (let [r (:run step)]
    (cond
      (map? r)    (assoc at :process r :inline? true)
      (string? r) (process-at (resolve-ref r (:location at)) workdir))))

(defn find-source
  "The source of the step or tool at `path` (a task or step path; scatter
   indices are ignored) of a run of `document`, or nil when it cannot be
   found (say, the file has moved):

     {:workflow \"/…/wf.cwl\"     ; the file the step is defined in
      :step     {:run … :in …}   ; its definition there
      :run      \"/…/tool.cwl\"}  ; the tool's file or URL, or the inline tool

   For the document itself (a tool run on its own), only `:run`. `:run-file`
   in the metadata is the local file to read it from."
  [document path workdir]
  (try
    (when document
      (loop [at (process-at document workdir)
             [id & more] (filter string? path)]
        (cond
          (nil? (:process at)) nil
          (nil? id) (with-meta {:run (:location at)} {:run-file (:file at)})
          :else
          (when-let [step (named (get-in at [:process :steps]) id)]
            (let [target (run-target step at workdir)]
              (if more
                (when target (recur target more))
                (with-meta (cond-> {:workflow (:location at) :step step}
                             target (assoc :run (if (:inline? target) (:process target) (:location target))))
                  {:run-file (:file target) :workflow-file (:file at)})))))))
    (catch Exception _ nil)))
