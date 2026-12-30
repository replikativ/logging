(ns replikativ.logging.lmdb-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [replikativ.logging.lmdb :as l]
            [replikativ.logging :as log]
            [replikativ.logging.diagnostics :as d]
            [taoensso.trove :as trove])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- trial [f]
  (let [dir (.toFile (Files/createTempDirectory "diagnostic-fixture" (make-array FileAttribute 0)))]
    (try (f dir)
         (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))

(defn- emit! [writer]
  (let [h (d/handler {:sinks [(:sink writer)]})]
    (binding [trove/*log-fn* (:log-fn h)]
      (log/warn ::delayed "secret" {:private "secret"}))))

(deftest reads-restarts-and-ranges
  (trial
   (fn [dir]
     (dotimes [_ 2]
       (let [w (l/start! dir)]
         (emit! w)
         ((:sink w) {:time 50 :kind ::fixed})
         (is ((:stop! w)))
         (is (= 2 (:written ((:stats w)))))))
     (is (= [[::fixed] [::fixed]] (l/project-reduce dir 50 51 [[:kind]] conj [])))
     (is (= [[:warn ::delayed nil nil] [:warn ::delayed nil nil]]
            (l/project-reduce dir 51 Long/MAX_VALUE [[:level] [:kind] [:msg] [:private]] conj []))))))

(deftest overload-and-failed-write
  (trial
   (fn [dir]
     (let [started (promise) resume (promise)]
       (with-redefs-fn
         {#'l/write-batch! (fn [& _] (deliver started true) (deref resume 5000 nil)
                             (throw (java.io.IOException. "secret")))}
         (fn []
           (let [w (l/start! dir :capacity 1)]
             (emit! w)
             (is (deref started 5000 false))
             (dotimes [_ 10] (emit! w))
             (is (= 9 (:dropped ((:stats w)))))
             (deliver resume true)
             (is ((:stop! w)))
             (is (= 11 (:dropped ((:stats w)))))
             (is (= 2 (:failures ((:stats w)))))
             (is (= "java.io.IOException" (:last-error ((:stats w))))))))))))

(deftest retention-and-exclusive-ownership
  (trial
   (fn [dir]
     (let [w (l/start! dir :retained 1)]
       (is (thrown? IllegalStateException (l/start! dir)))
       (is (thrown? IllegalStateException (l/project-reduce dir 0 100 [[:kind]] conj [])))
       (emit! w)
       (is ((:stop! w))))
     (let [first-dir (first (#'l/segments dir))]
       (is (.renameTo first-dir (io/file dir "events-0000000000000000001")))
       (let [w (l/start! dir :retained 1)]
         (emit! w)
         (is ((:stop! w))))
       (is (= 1 (count (#'l/segments dir))))
       (is (= [[::delayed]] (l/project-reduce dir 0 Long/MAX_VALUE [[:kind]] conj [])))))))

(deftest bounded-segments-and-early-stop
  (trial
   (fn [dir]
     (let [w (l/start! dir :retained 2 :segment-bytes 4194304 :capacity 5000)]
       (dotimes [i 4000] ((:sink w) {:time i :pad (apply str (repeat 1100 "x"))}))
       (is ((:stop! w)))
       (is (= 4000 (:written ((:stats w)))))
       (is (= 2 (count (#'l/segments dir))))
       (let [calls (atom 0)]
         (is (= 1 (l/project-reduce dir 0 4000 [[:time]] (fn [_ _] (reduced (swap! calls inc))) 0)))
         (is (= 1 @calls)))
       (is (= [[3999]] (l/project-reduce dir 3999 4000 [[:time]] conj [])))))))

(deftest empty-store
  (trial
   (fn [dir]
     (let [w (l/start! dir)]
       (is ((:stop! w)))
       (is (= [] (l/project-reduce dir 0 Long/MAX_VALUE [[:kind]] conj [])))))))
