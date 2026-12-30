(ns replikativ.logging.index-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [konserve.core :as k]
            [replikativ.logging.index :as idx]
            [replikativ.logging.journal :as journal])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- trial [f]
  (let [dir (.toFile (Files/createTempDirectory "journal-index" (make-array FileAttribute 0)))
        cache (io/file dir "cache")]
    (.mkdir cache)
    (try (f dir cache)
         (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))

(deftest incremental-repl
  (trial
   (fn [dir cache]
     (let [row {:time 5 :kind ::timeout :ns "áé" :run (random-uuid)}
           w (journal/start! dir)
           query #(idx/project-reduce dir cache 5 6 [[:kind] [:ns] [:run]] conj [])]
       (doseq [t [4 5 5 6]] ((:sink w) (assoc row :time t)))
       (is ((:stop! w)))
       (is (= 4 (idx/refresh! dir cache)))
       (is (= 0 (idx/refresh! dir cache)))
       (is (= (journal/project-reduce dir 5 6 [[:kind] [:ns] [:run]] conj []) (query)))
       (is (= 2 (count (query))))
       (let [file (first (journal/segments dir))]
         (spit file (pr-str row) :append true)
         (is (= 0 (idx/refresh! dir cache)))
         (spit file "\n{:broken\n" :append true)
         (is (= 1 (idx/refresh! dir cache)))
         (is (= 3 (count (query))))
         (spit file "{:time 7}\n")
         (is (empty? (query)))
         (is (thrown? Exception (idx/refresh! cache cache))))))))

(deftest interrupted-index-and-retention
  (trial
   (fn [dir cache]
     (let [a (io/file dir "events-0000000000000000001.edn")
           b (io/file dir "events-0000000000000000002.edn")
           query #(idx/project-reduce dir cache 0 1000 [[:time]] conj [])
           write k/multi-assoc
           calls (atom 0)]
       (spit a (apply str (for [n (range 600)] (str (pr-str {:time n}) "\n"))))
       (with-redefs [k/multi-assoc (fn [& args]
                                     (when (and (= 3 (count args)) (= 2 (swap! calls inc)))
                                       (throw (java.io.IOException.)))
                                     (apply write args))]
         (is (thrown? java.io.IOException (idx/refresh! dir cache))))
       (is (= 344 (idx/refresh! dir cache)))
       (spit b "{:time 601}\n")
       (is (= 601 (count (query))))
       (is (= [0] (idx/project-reduce dir cache 0 1000 [[:time]] (fn [_ v] (reduced v)) nil)))
       (is (.delete a))
       (is (= [[601]] (query)))
       (is (= 0 (idx/refresh! dir cache)))
       (is (thrown? IllegalStateException
                    (idx/project-reduce dir cache 0 1000 [[:time]]
                                        (fn [_ _] (idx/refresh! dir cache)) nil)))
       (let [other (io/file dir "other")]
         (.mkdir other)
         (is (thrown? clojure.lang.ExceptionInfo (idx/refresh! other cache)))
         (is (= [[601]] (query))))))))
