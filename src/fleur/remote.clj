(ns fleur.remote
  "Remote CWL documents: a step's `run:` given as an `http(s)://` URL (e.g. a
   tool from bio-cwl-tools) is downloaded into the run's work dir and loaded
   from there, with the URL as its base, so relative references inside it
   (another `run:`, `$import`) resolve against the remote location too.

   Copies live in `<workdir>/.fleur/remote/<hh>/<rest-of-sha256(url)>/<name>`.
   Each run downloads a URL once (so a branch URL picks up changes; pin a
   commit for reproducible runs); when the download fails and an earlier copy
   exists, that copy is used with a warning, so `--resume` works offline."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.log :as log])
  (:import (java.net URI)
           (java.net.http HttpClient HttpClient$Redirect HttpRequest
                          HttpResponse$BodyHandlers)
           (java.nio.file Files StandardCopyOption CopyOption)
           (java.security MessageDigest)
           (java.time Duration)))

(defn remote?
  "Whether `s` is an http(s) URL."
  [s]
  (boolean (and (string? s) (re-find #"(?i)^https?://" s))))

(defn- sha256 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn cache-dir
  "Where remote documents are kept: `<workdir>/.fleur/remote`, or a directory
   under the system temp dir when no work dir is known."
  [workdir]
  (if workdir
    (io/file workdir ".fleur" "remote")
    (io/file (System/getProperty "java.io.tmpdir") "fleur-remote")))

(defn cache-file
  "The local copy of `url` (without a `#fragment`) under `dir`."
  [dir url]
  (let [h (sha256 url)
        base (-> (URI. url) .getPath (str/split #"/") last)]
    (io/file dir (subs h 0 2) (subs h 2) (if (str/blank? base) "document.cwl" base))))

(def ^:private client
  (delay (-> (HttpClient/newBuilder)
             (.followRedirects HttpClient$Redirect/NORMAL)
             (.connectTimeout (Duration/ofSeconds 20))
             (.build))))

(def ^:dynamic *get*
  "Fetch `url`: `{:status n :body bytes}`, throwing on network errors.
   Rebindable for tests."
  (fn [url]
    (let [req (-> (HttpRequest/newBuilder (URI. url))
                  (.timeout (Duration/ofSeconds 60))
                  (.header "User-Agent" "fleur")
                  (.GET)
                  (.build))
          resp (.send ^HttpClient @client req (HttpResponse$BodyHandlers/ofByteArray))]
      {:status (.statusCode resp) :body (.body resp)})))

(def ^:private attempts 3)

(defn- download
  "The body of `url`, retrying network errors, 429 and 5xx with backoff.
   Throws `{:fleur/error :remote}` on failure (`:permanent?` for other 4xx)."
  [url]
  (loop [i 1]
    (let [r (try (*get* url) (catch Exception e {:error e}))
          {:keys [status body error]} r
          retryable? (or error (= 429 status) (and status (>= status 500)))]
      (cond
        (and status (<= 200 status 299)) body
        (and retryable? (< i attempts))
        (do (Thread/sleep (long (* 500 i i))) (recur (inc i)))
        :else
        (throw (ex-info (str "could not download " url ": "
                             (if error
                               (or (ex-message error) (.getName (class error)))
                               (str "HTTP " status)))
                        {:fleur/error :remote :url url :status status
                         :permanent? (boolean (and status (not retryable?)))}
                        error))))))

(defn- write-atomically! [^java.io.File f ^bytes body]
  (io/make-parents f)
  (let [tmp (io/file (.getParentFile f) (str "." (.getName f) "." (random-uuid) ".tmp"))]
    (io/copy body tmp)
    (Files/move (.toPath tmp) (.toPath f)
                (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                        StandardCopyOption/REPLACE_EXISTING]))))

;; [run-key url] -> local file: download each URL once per run.
(defonce ^:private fetched (atom {}))

(defn fetch!
  "Download `url` (without its `#fragment`) into the cache under `workdir`,
   once per `run-key` (a run's session id), and return the local file. On a
   failed download an existing copy is used with a warning."
  [url {:keys [workdir run-key]}]
  (let [k [run-key url]]
    (or (get @fetched k)
        (let [f (cache-file (cache-dir workdir) url)
              file (try (let [body (download url)]
                          (write-atomically! f body)
                          (log/remote-fetched! {:url url :path (str f) :bytes (alength ^bytes body)})
                          f)
                        (catch clojure.lang.ExceptionInfo e
                          (if (and (.isFile f) (not (:permanent? (ex-data e))))
                            (do (log/remote-warning!
                                 {:url url :path (str f)
                                  :message (str (ex-message e) "; using the copy from an earlier run")})
                                f)
                            (throw e))))]
          (swap! fetched assoc k file)
          file))))

(defn resolve-ref
  "For a remote `ref` (an http(s) URL, maybe with a `#fragment`): the local
   copy to load and the URL to load it as, `{:path \"<file>[#frag]\" :uri url}`."
  [ref opts]
  (let [[url frag] (str/split ref #"#" 2)
        f (fetch! url opts)]
    {:path (cond-> (str f) frag (str "#" frag))
     :uri url}))
