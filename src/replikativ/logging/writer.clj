(ns replikativ.logging.writer
  "Internal bounded queue and exclusive directory ownership for diagnostic sinks."
  (:require [clojure.java.io :as io]
            [taoensso.trove :as trove])
  (:import [java.io RandomAccessFile]
           [java.util.concurrent ArrayBlockingQueue TimeUnit]))

;; A second handle on the same environment in one process can invalidate
;; LMDB locks. Reserve the canonical directory before opening any files.
(defonce ^:private active (atom #{}))

(defn claim! [dir]
  (when (contains? (first (swap-vals! active conj dir)) dir)
    (throw (IllegalStateException. "Directory already in use by this JVM"))))

(defn unclaim! [dir] (swap! active disj dir))

(defn- release! [dir owner]
  (try (.close ^RandomAccessFile owner)
       (finally (swap! active disj dir))))

(defn start!
  "Use an existing private local directory. :sink accepts ONLY sanitized
   diagnostic rows. :stop! drains accepted work and waits up to five seconds.
   :stats reports writes, drops and failures without logging recursively."
  [write-batch! close-current! path & {:keys [capacity segment-bytes retained]
                                       :or {capacity 1024 segment-bytes 67108864 retained 7}}]
  (let [dir (.getCanonicalFile (io/file path))]
    (when-not (and (.isDirectory dir) (pos-int? capacity) (pos-int? retained)
                   (integer? segment-bytes) (<= 4194304 segment-bytes Long/MAX_VALUE))
      (throw (IllegalArgumentException. "Invalid log directory or bounds")))
    (let [queue (ArrayBlockingQueue. capacity)
          stopped (atom false)
          counts (atom {:written 0 :dropped 0 :failures 0})
          _ (claim! dir)
          owner (try (RandomAccessFile. (io/file dir ".writer") "rw")
                     (catch Throwable t (swap! active disj dir) (throw t)))
          current (volatile! nil)
          worker (Thread.
                  (fn []
                    (binding [trove/*log-fn* nil]
                      (try
                        (while (or (not @stopped) (not (.isEmpty queue)))
                          (when-let [row (.poll queue 100 TimeUnit/MILLISECONDS)]
                            (let [batch (doto (java.util.ArrayList.) (.add row))]
                              (.drainTo queue batch 63)
                              (try
                                (write-batch! dir segment-bytes retained current batch)
                                (swap! counts update :written + (.size batch))
                                (catch Exception e
                                  (swap! counts #(-> % (update :dropped + (.size batch))
                                                     (update :failures inc)
                                                     (assoc :last-error (.getName (class e)))))
                                  (Thread/sleep 250))))))
                        (finally
                          (try (close-current! current) (finally (release! dir owner)))))))
                  "diagnostic-writer")]
      (try
        (when-not (.tryLock (.getChannel owner))
          (throw (IllegalStateException. "Diagnostics already have a writer")))
        (.createNewFile (io/file dir ".segments"))
        (.setDaemon worker true)
        (.start worker)
        (catch Throwable t (release! dir owner) (throw t)))
      {:sink (fn [row]
               (locking stopped
                 (when (or @stopped (not (.isAlive worker)) (not (.offer queue row)))
                   (swap! counts update :dropped inc))))
       :stats #(assoc @counts :queued (.size queue) :alive? (.isAlive worker))
       :stop! (fn []
                (locking stopped (reset! stopped true))
                (.join worker 5000)
                (not (.isAlive worker)))})))
