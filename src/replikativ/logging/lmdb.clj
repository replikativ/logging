(ns replikativ.logging.lmdb
  "Optional JVM sink for replikativ.logging.diagnostics. One writer per directory."
  (:require [clojure.java.io :as io]
            [konserve.core :as k]
            [konserve-lmdb.store :as store]
            [konserve-lmdb.native :as native]
            [replikativ.logging.writer :as writer])
  (:import [java.io File RandomAccessFile]))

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
  "For a dedicated collector process only. Exhausted storage can cause
   a fatal native SIGBUS even with ordinary LMDB flags."
  [path & opts]
  (apply writer/start! write-batch! close-current! path opts))

(defn project-reduce
  "From a separate process, reduce fields over [from-ms,to-ms) in each segment.
   f receives accumulator and values. Keep it quick. Readers defer rotation."
  [path from-ms to-ms paths f init]
  (let [dir (.getCanonicalFile (io/file path))]
    (writer/claim! dir)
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
      (finally (writer/unclaim! dir)))))
