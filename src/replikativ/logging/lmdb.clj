(ns replikativ.logging.lmdb
  "Optional JVM sink for replikativ.logging.diagnostics. One writer per directory."
  (:require [clojure.java.io :as io]
            [konserve.core :as k]
            [konserve-lmdb.store :as store]
            [konserve-lmdb.native :as native]
            [taoensso.trove :as trove])
  (:import [java.io File RandomAccessFile]
           [java.util.concurrent ArrayBlockingQueue TimeUnit]))

;; A second handle on the same environment in one process can invalidate
;; LMDB locks. Reserve the canonical directory before opening any files.
(defonce ^:private active (atom #{}))

(defn- claim! [dir]
  (when (contains? (first (swap-vals! active conj dir)) dir)
    (throw (IllegalStateException. "Directory already in use by this JVM"))))

(defn- release! [dir owner]
  (try (.close ^RandomAccessFile owner)
       (finally (swap! active disj dir))))

(defn- number-of [^File f] (parse-long (subs (.getName f) 7)))

(defn- rotate? [file max-bytes now]
  (or (nil? file)
      (>= (- now (number-of file)) 86400000)
      (>= (.length (io/file file "data.mdb")) (quot max-bytes 2))))

(defn- segments [^File dir]
  (sort-by #(.getName ^File %)
           (filter #(and (re-matches #"events-[0-9]{19}" (.getName ^File %))
                         (.isDirectory ^File %)
                         (not (java.nio.file.Files/isSymbolicLink (.toPath ^File %))))
                   (or (.listFiles dir) (throw (java.io.IOException. "Cannot list diagnostics"))))))

(defn- open-segment! [dir max-bytes retained now]
  ;; Only rotation needs the reader guard. Do not wait behind a REPL.
  (with-open [guard (RandomAccessFile. (io/file dir ".segments") "rw")
              lock (or (.tryLock (.getChannel guard))
                       (throw (java.io.IOException. "Rotation deferred by reader")))]
    (let [files (segments dir)
          latest (last files)
          rotate? (rotate? latest max-bytes now)
          new-id (max now (inc (or (some-> latest number-of) 0)))
          target (if rotate? (io/file dir (format "events-%019d" new-id)) latest)]
      (doseq [f (drop (if rotate? (dec retained) retained) (reverse files))]
        (doseq [name ["data.mdb" "lock.mdb"]
                :let [file (io/file f name)] :when (.exists file)]
          (io/delete-file file))
        (io/delete-file f))
      {:file target
       :store (store/connect-store (str target) :navigable? true :map-size max-bytes)})))

(defn- close-current! [current]
  (when-let [db (:store @current)]
    (vreset! current nil)
    (store/release-store db)))

(defn- write-batch! [dir max-bytes retained current rows]
  (let [now (System/currentTimeMillis)]
    (when-let [file (:file @current)]
      (when (rotate? file max-bytes now)
        (close-current! current)))
    (when-not @current
      (vreset! current (open-segment! dir max-bytes retained now)))
    (k/multi-assoc (:store @current)
                   (mapv (fn [row] [[(:time row) (str (random-uuid))] row]) rows)
                   {:sync? true})))

(defn start!
  "Use an existing private local directory. :sink accepts ONLY sanitized
   diagnostic rows. :stop! drains accepted work and waits up to five seconds.
   :stats reports writes, drops and failures without logging recursively."
  [path & {:keys [capacity segment-bytes retained]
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

(defn project-reduce
  "From a separate process, reduce fields over [from-ms,to-ms) in each segment.
   f receives accumulator and values. Keep it quick. Readers defer rotation."
  [path from-ms to-ms paths f init]
  (let [dir (.getCanonicalFile (io/file path))]
    (claim! dir)
    (try
      (with-open [guard (RandomAccessFile. (io/file dir ".segments") "r")
                  lock (.lock (.getChannel guard) 0 Long/MAX_VALUE true)]
        (reduce
         (fn [acc file]
           (let [db (store/connect-store (str file) :flags native/MDB_RDONLY :navigable? true)]
             (try
               (store/project-reduce db {:from [from-ms] :to [to-ms] :keys? false}
                                     paths (fn [a vs] (let [v (f a vs)] (if (reduced? v) (reduced v) v))) acc)
               (finally (store/release-store db)))))
         init (segments dir)))
      (finally (swap! active disj dir)))))
