(ns fleur.runtime-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [fleur.runtime :as rt]))

(deftest make-runtime-defaults-test
  (testing "outdir and tmpdir are created directories"
    (let [{:keys [outdir tmpdir]} (rt/make-runtime {})]
      (is (.isDirectory (io/file outdir)))
      (is (.isDirectory (io/file tmpdir)))
      (is (not= outdir tmpdir))))

  (testing "cores defaults to a positive number and ram to 256 MiB"
    (let [{:keys [cores ram]} (rt/make-runtime {})]
      (is (pos? cores))
      (is (= 256 ram)))))

(deftest make-runtime-resource-requirement-test
  (testing "cores/ram come from a ResourceRequirement when numeric"
    (let [tool {:requirements [{:class "ResourceRequirement"
                                :coresMin 3 :ramMin 512}]}
          {:keys [cores ram]} (rt/make-runtime tool)]
      (is (= 3 cores))
      (is (= 512 ram))))

  (testing "hints are also consulted"
    (let [tool {:hints [{:class "ResourceRequirement" :coresMax 8}]}]
      (is (= 8 (:cores (rt/make-runtime tool)))))))

(deftest make-runtime-explicit-opts-test
  (testing "explicit options win over requirements and defaults"
    (let [tool {:requirements [{:class "ResourceRequirement" :coresMin 3}]}
          rtm (rt/make-runtime tool {:outdir "/tmp/fixed-out" :cores 1 :ram 64})]
      (is (= "/tmp/fixed-out" (:outdir rtm)))
      (is (= 1 (:cores rtm)))
      (is (= 64 (:ram rtm))))))

(deftest find-requirement-test
  (testing "supports the map-keyed-by-class shape"
    (is (= {:dockerPull "img"}
           (rt/find-requirement {:hints {:DockerRequirement {:dockerPull "img"}}}
                                "DockerRequirement"))))
  (testing "returns nil when absent"
    (is (nil? (rt/find-requirement {} "ResourceRequirement")))))

(deftest make-runtime-resource-rounding-and-expressions-test
  (testing "float resources are rounded up; Min wins over Max"
    (let [rt (rt/make-runtime {:requirements [{:class "ResourceRequirement"
                                               :coresMin 1.25 :coresMax 1.75
                                               :ramMin 254.1 :tmpdirMin 255.1
                                               :outdirMax 256.9}]})]
      (is (= [2 255 256 257] ((juxt :cores :ram :tmpdirSize :outdirSize) rt)))))
  (testing "resource fields may be expressions over the bound inputs"
    (let [rt (rt/make-runtime {:inputs {:f {:value {:class "File" :size 3}}}
                               :requirements [{:class "ResourceRequirement"
                                               :coresMin "$(inputs.f.size)"}]})]
      (is (= 3 (:cores rt))))))
