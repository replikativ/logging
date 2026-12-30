(ns replikativ.logging.journal-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [replikativ.logging.journal :as journal])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest resume-after-interrupted-batch
  (let [dir (.toFile (Files/createTempDirectory "journal" (make-array FileAttribute 0)))
        append (fn [t]
                 (let [w (journal/start! dir :retained 1)]
                   ((:sink w) {:time t :kind ::test})
                   (is ((:stop! w)))
                   (is (= 1 (:written ((:stats w)))))))]
    (try
      (append 10)
      (spit (first (filter #(.endsWith (.getName %) ".edn") (file-seq dir))) "{:time " :append true)
      (append 11)
      (is (= [[10] [11]] (journal/project-reduce dir 10 12 [[:time]] conj [])))
      (is (= [[11]] (journal/project-reduce dir 11 12 [[:time]] conj [])))
      (finally (doseq [f (reverse (file-seq dir))] (io/delete-file f))))))
