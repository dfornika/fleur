(ns fleur.workdir-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [fleur.workdir :as wd]))

(deftest shell-quote-test
  (testing "safe words stay bare"
    (is (= "echo" (wd/shell-quote "echo")))
    (is (= "/a/b-c_d.txt" (wd/shell-quote "/a/b-c_d.txt")))
    (is (= "--opt=1" (wd/shell-quote "--opt=1"))))
  (testing "anything else is single-quoted, with embedded quotes escaped"
    (is (= "'hello world'" (wd/shell-quote "hello world")))
    (is (= "''" (wd/shell-quote "")))
    (is (= "'it'\\''s'" (wd/shell-quote "it's")))
    (is (= "'$HOME'" (wd/shell-quote "$HOME")))
    (is (= "'a;b'" (wd/shell-quote "a;b"))))
  (testing "quoting round-trips through bash"
    (doseq [s ["plain" "with space" "it's" "$(rm -rf /)" "tab\there" "new\nline" "" "*"]]
      (is (= s (:out (shell/sh "bash" "-c" (str "printf %s " (wd/shell-quote s)))))))))

(deftest task-dir-layout-test
  (testing "<workdir>/<hh>/<rest-of-hash>"
    (is (= "/w/ab/cdef0123" (wd/task-dir "/w" "abcdef0123")))))

(deftest render-command-sh-test
  (is (= (str "#!/bin/bash\n# fleur task: echo (abc)\n"
              "exec echo 'hello world' 'it'\\''s'\n")
         (wd/render-command-sh {:argv ["echo" "hello world" "it's"] :label "echo" :hash "abc"}))))

(deftest render-command-run-test
  (let [task {:dir "/w/ab/cd" :label "t" :hash "abcd"
              :env {"GREETING" "hi there"} :stdin "/in put.txt" :stdout "o.txt" :stderr nil}]
    (testing "local: exports env, runs .command.sh with redirections, writes .exitcode"
      (let [s (wd/render-command-run task nil)]
        (is (str/includes? s "task_dir=/w/ab/cd\n"))
        (is (str/includes? s "cd \"$task_dir\"/out"))
        (is (str/includes? s "export GREETING='hi there'\n"))
        (is (str/includes? s (str "/bin/bash \"$task_dir\"/.command.sh < '/in put.txt'"
                                  " > \"$task_dir\"/out/o.txt 2> \"$task_dir\"/.command.err")))
        (is (str/includes? s "\"$task_dir\"/.exitcode\n"))
        (is (str/ends-with? s "exit $code\n"))))
    (testing "container: runs the container argv; env goes through the container"
      (let [s (wd/render-command-run task ["docker" "run" "img" "cat" "x y"])]
        (is (not (str/includes? s "export GREETING")))
        (is (str/includes? s "docker run img cat 'x y' < '/in put.txt'"))))
    (testing "no stdin reads /dev/null"
      (is (str/includes? (wd/render-command-run (dissoc task :stdin) nil) "< /dev/null")))))

(deftest write-and-run-wrapper-test
  (testing "the rendered wrapper runs the command in out/ and records the exit code"
    (let [dir (wd/prepare-dir! (wd/task-dir (wd/create-temp-workdir) "0123456789abcdef"))
          task {:dir dir :label "t" :hash "0123456789abcdef"
                :argv ["sh" "-c" "pwd; echo \"$GREETING\" >&2; exit 3"]
                :env {"GREETING" "hello env"} :stdout nil :stderr "err.txt"}]
      (wd/write! task nil)
      (is (.canExecute (io/file (wd/path dir :command-run))))
      (is (= 3 (:exit (shell/sh "/bin/bash" (wd/path dir :command-run)))))
      (is (= 3 (wd/read-exitcode dir)))
      (is (= (wd/path dir :outdir) (str/trim (slurp (wd/path dir :stdout))))
          "the command ran with out/ as its working directory")
      (is (= "hello env" (str/trim (slurp (io/file dir "out" "err.txt")))))
      (is (= "hello env" (wd/read-tail (.getPath (io/file dir "out" "err.txt")))))
      (is (.exists (io/file (wd/path dir :task)))))))

(deftest prepare-dir-clears-stale-test
  (let [dir (wd/task-dir (wd/create-temp-workdir) "aabbccdd")]
    (wd/prepare-dir! dir)
    (spit (io/file dir "out" "stale.txt") "x")
    (wd/prepare-dir! dir)
    (is (.isDirectory (io/file dir "out")))
    (is (.isDirectory (io/file dir "tmp")))
    (is (not (.exists (io/file dir "out" "stale.txt"))))))

(deftest usage-test
  (testing "read-usage parses GNU time output, including a non-zero exit line"
    (let [dir (str (java.nio.file.Files/createTempDirectory "usage" (make-array java.nio.file.attribute.FileAttribute 0)))]
      (is (nil? (wd/read-usage dir)))
      (spit (str dir "/.command.usage") "Command exited with non-zero status 3\n1.50 1.20 0.10 20480\n")
      (is (= {:wall-secs 1.5 :user-secs 1.2 :sys-secs 0.1 :max-rss-kib 20480} (wd/read-usage dir)))))
  (testing "the wrapper measures local and apptainer tasks, not docker ones"
    (let [task {:dir "/w/x" :label "t" :hash "h"}]
      (is (str/includes? (wd/render-command-run task nil) "/usr/bin/time"))
      (is (str/includes? (wd/render-command-run (assoc task :container {:engine :apptainer}) ["apptainer" "run"]) "/usr/bin/time"))
      (is (not (str/includes? (wd/render-command-run (assoc task :container {:engine :docker}) ["docker" "run"]) "/usr/bin/time"))))))
