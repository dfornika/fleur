(ns build
  "tools.build script. Build the standalone (uber) jar with:

     clojure -T:build uber

   producing target/cwl-runner-<version>-standalone.jar (main class
   fleur.main). See https://clojure.org/guides/tools_build."
  (:require [clojure.string :as str]
            [clojure.tools.build.api :as b]))

(def lib 'fleur/cwl-runner)
(def version (str/trim (slurp "resources/fleur/version.txt")))
(def main 'fleur.main)
(def class-dir "target/classes")
(def uber-file (format "target/%s-%s-standalone.jar" (name lib) version))

;; delay to defer side effects (artifact downloads)
(def basis (delay (b/create-basis {:project "deps.edn"})))

(defn clean [_]
  (b/delete {:path "target"}))

(defn uber [_]
  ;; only what this builds: target/ also holds the terminal view (fleur-tui)
  (b/delete {:path class-dir})
  (b/delete {:path uber-file})
  (b/copy-dir {:src-dirs ["src" "resources"]
               :target-dir class-dir})
  ;; AOT-compile every namespace under src/, not just those reachable from
  ;; `main` by `require`: namespaces loaded lazily via `requiring-resolve`
  ;; (fleur.task, fleur.workflow, ...) would otherwise be compiled from source
  ;; at runtime, adding ~2s to every CLI invocation.
  (b/compile-clj {:basis @basis
                  :src-dirs ["src"]
                  :class-dir class-dir})
  (b/uber {:class-dir class-dir
           :uber-file uber-file
           :basis @basis
           :main main}))
