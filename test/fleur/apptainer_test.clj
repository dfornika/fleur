(ns fleur.apptainer-test
  "Tests for the apptainer engine: image naming, the concurrency-safe SIF
   cache (with a fake `apptainer` binary), the rendered `apptainer exec`
   invocation, and — when a working apptainer is installed and a busybox image
   is obtainable — a real containerized run."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [fleur.apptainer :as app]
            [fleur.command-line-tool :as clt]
            [fleur.container :as container]
            [fleur.workdir :as wd]))

(def fake-bin
  (.getAbsolutePath (io/file "test/resources/fake-apptainer/apptainer")))

(deftest naming-test
  (testing "image references become docker:// URIs unless they have a scheme"
    (is (= "docker://debian:stable-slim" (app/image-uri "debian:stable-slim")))
    (is (= "docker://quay.io/biocontainers/samtools:1.17--h00cdaf9_0"
           (app/image-uri "quay.io/biocontainers/samtools:1.17--h00cdaf9_0")))
    (is (= "docker://localhost:5000/x:1" (app/image-uri "localhost:5000/x:1")))
    (is (= "library://alpine:3.18" (app/image-uri "library://alpine:3.18")))
    (is (= "docker-archive:/tmp/x.tar" (app/image-uri "docker-archive:/tmp/x.tar"))))
  (testing "SIF names are sanitized, with :latest added to untagged docker images"
    (is (= "debian-stable-slim.sif" (app/sif-name "docker://debian:stable-slim")))
    (is (= "busybox-latest.sif" (app/sif-name "docker://busybox")))
    (is (= "quay.io-biocontainers-samtools-1.17--h00cdaf9_0.sif"
           (app/sif-name "docker://quay.io/biocontainers/samtools:1.17--h00cdaf9_0")))
    (is (= "localhost-5000-x-latest.sif" (app/sif-name "docker://localhost:5000/x")))
    (is (= "alpine-sha256-abc.sif" (app/sif-name "docker://alpine@sha256:abc")))))

(deftest sif-cache-concurrency-test
  (testing "many tasks needing the same image at once pull it exactly once, atomically"
    (let [cache (wd/create-temp-workdir)
          futs (doall (for [_ (range 8)]
                        (future (app/ensure-sif! "busybox" cache {:binary fake-bin}))))
          paths (map deref futs)]
      (is (apply = paths))
      (is (= (str cache "/busybox-latest.sif") (first paths)))
      (is (= "SIF docker://busybox\n" (slurp (first paths)))
          "every caller sees the complete file")
      (is (= 1 (count (str/split-lines (slurp (io/file cache "pulls.log"))))))
      (is (empty? (filter #(str/includes? % ".tmp-") (.list (io/file cache))))
          "no temporary files are left behind")))
  (testing "an image already in the cache is not pulled again"
    (let [cache (wd/create-temp-workdir)]
      (spit (io/file cache "alpine-3.18.sif") "cached")
      (is (= (str cache "/alpine-3.18.sif") (app/ensure-sif! "alpine:3.18" cache {:binary fake-bin})))
      (is (not (.exists (io/file cache "pulls.log"))))))
  (testing "a transient registry failure is retried with backoff"
    (let [cache (wd/create-temp-workdir)]
      (spit (io/file cache "fail-first") "2")
      (is (str/ends-with? (app/ensure-sif! "busybox" cache {:binary fake-bin :backoff-ms 50
                                                            :docker-fallback? false})
                          "busybox-latest.sif"))
      (is (= 3 (count (str/split-lines (slurp (io/file cache "pulls.log"))))))))
  (testing "a persistent failure is an error with the tool's message"
    (let [cache (wd/create-temp-workdir)]
      (spit (io/file cache "fail-first") "99")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not pull container image docker://busybox (?s).*429"
                            (app/ensure-sif! "busybox" cache {:binary fake-bin :retries 1 :backoff-ms 10
                                                              :docker-fallback? false})))))
  (testing "a local SIF file is used as is"
    (let [f (io/file (wd/create-temp-workdir) "tool.sif")]
      (spit f "x")
      (is (= (.getPath f) (app/ensure-sif! (.getPath f) "/nonexistent" {:binary fake-bin}))))))

(def ^:private spec
  {:engine :apptainer
   :image "busybox"
   :binary "apptainer"
   :sif "/cache/busybox-latest.sif"
   :outdir "/var/spool/cwl" :tmpdir "/tmp" :workdir "/var/spool/cwl"
   :mounts [{:host "/data/in.txt" :container "/var/lib/cwl/inputs/0/in.txt" :mode "ro"}
            {:host "/w/ab/cd/out" :container "/var/spool/cwl" :mode "rw"}
            {:host "/w/ab/cd/tmp" :container "/tmp" :mode "rw"}]
   :user "1000:1000"
   :network? false
   :env {"HOME" "/var/spool/cwl" "TMPDIR" "/tmp" "X" "a,b c"}})

(deftest exec-argv-test
  (testing "the default invocation: contained, clean env, HOME via --home, binds, no network"
    (is (= ["env" "APPTAINERENV_TMPDIR=/tmp" "APPTAINERENV_X=a,b c"
            "apptainer" "run" "--no-eval" "--containall" "--cleanenv"
            "--home" "/w/ab/cd/out:/var/spool/cwl"
            "--pwd" "/var/spool/cwl"
            "--bind" "/data/in.txt:/var/lib/cwl/inputs/0/in.txt:ro"
            "--bind" "/w/ab/cd/out:/var/spool/cwl"
            "--bind" "/w/ab/cd/tmp:/tmp"
            "--net" "--network" "none"
            "/cache/busybox-latest.sif" "cat" "x"]
           (container/wrap-argv spec ["cat" "x"]))))
  (testing "NetworkAccess, GPUs, singularity, extra binds/options"
    (let [argv (container/wrap-argv (assoc spec :network? true :gpus 1 :binary "/opt/bin/singularity"
                                           :engine-opts {:binds ["/ref:/ref:ro"]
                                                         :runOptions ["--writable-tmpfs"]})
                                    ["true"])]
      (is (not (some #{"--net"} argv)))
      (is (some #{"--nv"} argv))
      (is (some #{"SINGULARITYENV_TMPDIR=/tmp"} argv))
      (is (= ["--bind" "/ref:/ref:ro" "--nv" "--writable-tmpfs" "/cache/busybox-latest.sif" "true"]
             (take-last 6 argv)))))
  (testing "network: host and nv: never/always"
    (is (not (some #{"--net"} (container/wrap-argv (assoc spec :engine-opts {:network :host}) ["true"]))))
    (is (some #{"--nv"} (container/wrap-argv (assoc spec :engine-opts {:nv :always}) ["true"])))
    (is (not (some #{"--nv"} (container/wrap-argv (assoc spec :gpus 2 :engine-opts {:nv :never}) ["true"])))))
  (testing "noEval: false drops --no-eval but keeps the runscript in OCI (no eval) mode"
    (let [argv (container/wrap-argv (assoc spec :engine-opts {:noEval false}) ["true"])]
      (is (not (some #{"--no-eval"} argv)))
      (is (some #{"APPTAINERENV_SINGULARITY_NO_EVAL=1"} argv))))
  (testing "run (docker ENTRYPOINT/CMD semantics) for docker images, exec for native ones"
    (is (= "run" (app/action "debian:stable-slim")))
    (is (= "run" (app/action "docker://debian:stable-slim")))
    (is (= "exec" (app/action "library://alpine:3.18")))
    (is (= "exec" (app/action "oras://ghcr.io/x/y:1"))))
  (testing "paths with ':' or ',' use --mount"
    (is (= ["--mount" "type=bind,\"source=/d/a,b:c\",destination=/var/lib/cwl/inputs/0/a,ro"]
           (app/mount-args {:host "/d/a,b:c" :container "/var/lib/cwl/inputs/0/a" :mode "ro"})))))

;;; ---------------------------------------------------------------------------
;;; Real apptainer (guarded)
;;; ---------------------------------------------------------------------------

(defn- apptainer-works?
  "A working `apptainer` and a busybox image (pulled, or from the local Docker
   daemon) in `cache`."
  [cache]
  (try
    (and (zero? (:exit (sh/sh "apptainer" "--version")))
         (do (app/ensure-sif! "busybox:latest" cache {:binary "apptainer" :retries 1 :backoff-ms 2000})
             true)
         (zero? (:exit (sh/sh "apptainer" "exec" (str cache "/busybox-latest.sif") "true"))))
    (catch Exception _ false)))

(def ^:private env-tool
  {:class "CommandLineTool"
   :requirements [{:class "DockerRequirement" :dockerPull "busybox:latest"}
                  {:class "EnvVarRequirement" :envDef [{:envName "GREETING" :envValue "hi, there"}]}]
   :baseCommand ["sh" "-c" "cat \"$0\" > copy.txt; echo \"$GREETING|$HOME|$(pwd)|$TMPDIR\" > env.txt; ip -o link | wc -l > links.txt"]
   :inputs {:f {:type "File" :inputBinding {:position 1}}}
   :outputs {:copy {:type "File" :outputBinding {:glob "copy.txt"}}
             :env {:type "File" :outputBinding {:glob "env.txt"}}
             :links {:type "File" :outputBinding {:glob "links.txt"}}}})

(def ^:private quote-tool
  {:class "CommandLineTool"
   :requirements [{:class "DockerRequirement" :dockerPull "busybox:latest"}
                  {:class "EnvVarRequirement" :envDef [{:envName "PRICE" :envValue "costs $5 \"x\""}]}]
   :baseCommand ["sh" "-c" "printf '%s\\n' \"$1\" > arg.txt; printf '%s\\n' \"$PRICE\" > env.txt"
                 "sh" "{\"foo\": \"a b\"} 'q'"]
   :inputs {}
   :outputs {:arg {:type "File" :outputBinding {:glob "arg.txt"}}
             :env {:type "File" :outputBinding {:glob "env.txt"}}}})

(deftest real-apptainer-test
  (let [workdir (wd/create-temp-workdir)
        cache (str workdir "/sif")]
    (if-not (apptainer-works? cache)
      (println "SKIP fleur.apptainer-test/real-apptainer-test: no working apptainer + busybox image")
      (do
        (testing "a DockerRequirement tool runs under apptainer with CWL container semantics"
          (let [in (doto (io/file workdir "in.txt") (spit "data\n"))
                r (clt/run env-tool {:f {:class "File" :path (.getPath in)}}
                           {:workdir workdir :container-engine :apptainer
                            :container-opts {:cacheDir cache}})
                out #(str/trim (slurp (get-in r [:boundOutputs % :path])))]
            (is (= "data" (out :copy)))
            (is (= "hi, there|/var/spool/cwl|/var/spool/cwl|/tmp" (out :env)))
            (is (= "1" (out :links)) "only loopback: no network without NetworkAccess")
            (is (= :apptainer (get-in r [:task :container :engine])))
            (is (= (str cache "/busybox-latest.sif") (get-in r [:task :container :sif])))))
        (testing "arguments and env values reach the tool verbatim (no runscript eval)"
          (let [r (clt/run quote-tool {} {:workdir workdir :container-engine :apptainer
                                          :container-opts {:cacheDir cache}})
                out #(str/trim (slurp (get-in r [:boundOutputs % :path])))]
            (is (= "{\"foo\": \"a b\"} 'q'" (out :arg)))
            (is (= "costs $5 \"x\"" (out :env)))))))))
