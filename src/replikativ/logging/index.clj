(ns replikativ.logging.index
  "Operator-side LMDB cache over a local, append-only diagnostic journal."
  (:require [clojure.java.io :as io]
            [konserve.core :as k]
            [konserve-lmdb.store :as store]
            [replikativ.logging.journal :as journal]
            [replikativ.logging.writer :as writer])
  (:import [java.io File RandomAccessFile]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute BasicFileAttributes]))

(def ^:private sync-opts {:sync? true})

(defn- snapshot [dir]
  (into (sorted-map)
        (keep (fn [^File file]
                (try
                  (let [attrs (Files/readAttributes (.toPath file) BasicFileAttributes
                                                    (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))]
                    (when (.isRegularFile attrs)
                      [(.getName file) {:file file :size (.size attrs)
                                        :id (str (.fileKey attrs) "/" (.creationTime attrs))}]))
                  (catch java.nio.file.NoSuchFileException _ nil))))
        (journal/segments dir)))

(defn- expire! [db name]
  ;; Keep the checkpoint until the entire prefix is gone. A crash midway
  ;; through expiration will resume with the remaining keys.
  (loop []
    (let [ks (into [] (store/scan-keys db {:prefix [name] :limit 512}))]
      (when (seq ks)
        (k/multi-dissoc db ks sync-opts)
        (recur)))))

(defn- ingest! [db state name {:keys [file size id]}]
  (let [start (get-in state [:files name :offset] 0)
        commit! (fn [end batch]
                  (let [next-state (assoc-in state [:files name] {:id id :offset end})]
                    (k/multi-assoc db (conj batch [::checkpoint next-state]) sync-opts)
                    next-state))
        [saved rows end count-in]
        (journal/reduce-lines
         file start size
         (fn [[saved batch _ n] pos row]
           (let [batch (if row (conj batch [[name (:time row) pos] row]) batch)
                 n (if row (inc n) n)]
             (if (= 256 (count batch))
               [(commit! pos batch) [] pos n]
               [saved batch pos n])))
         [state [] start 0])]
    [(if (> end (get-in saved [:files name :offset] 0))
       (commit! end rows)
       saved)
     count-in]))

(defn- sync! [db dir files]
  (let [source (.getPath ^File dir)
        state (k/get db ::checkpoint {:source source :files {}} sync-opts)]
    (when-not (= source (:source state))
      (throw (ex-info "Use a separate index for each journal" {:type ::wrong-source})))
    (let [clean (reduce-kv
                 (fn [acc name {:keys [id offset]}]
                   (let [file (get files name)]
                     (if (and (= id (:id file)) (<= offset (:size file)))
                       acc
                       (do (expire! db name) (update acc :files dissoc name)))))
                 state (:files state))]
      (when (not= state clean) (k/assoc db ::checkpoint clean sync-opts))
      (second
       (reduce-kv (fn [[s total] name file]
                    (if (= (:size file) (get-in s [:files name :offset]))
                      [s total]
                      (let [[next-state n] (ingest! db s name file)]
                        [next-state (+ total n)])))
                  [clean 0] files)))))

(defn- with-index [source cache f]
  (let [dir (.getCanonicalFile (io/file source))
        root (.getCanonicalFile (io/file cache))]
    (when-not (and (.isDirectory dir) (.isDirectory root) (not= dir root))
      (throw (IllegalArgumentException. "Use distinct existing journal and private cache directories")))
    (writer/claim! root)
    (try
      (with-open [guard (RandomAccessFile. (io/file root ".writer") "rw")
                  lock (or (.tryLock (.getChannel guard))
                           (throw (IllegalStateException. "Index already in use")))]
        (let [files (snapshot dir)
              db (store/connect-store (str (io/file root "journal-index"))
                                      :navigable? true :map-size 4294967296)]
          (try (f db (keys files) (sync! db dir files))
               (finally (store/release-store db)))))
      (finally (writer/unclaim! root)))))

(defn refresh!
  "Catch up and expire rotated files. Return the number of new rows indexed."
  [source cache]
  (with-index source cache (fn [_ _ n] n)))

(defn project-reduce
  "Refresh from source and project fields in [from-ms,to-ms). Rows are in
   segment order, then timestamp and original byte position within a segment."
  [source cache from-ms to-ms paths f init]
  (with-index source cache
    (fn [db names _]
      (reduce (fn [acc name]
                (store/project-reduce db {:from [name from-ms] :to [name to-ms] :keys? false}
                                      paths (fn [a vs]
                                              (let [v (f a vs)]
                                                (if (reduced? v) (reduced v) v))) acc))
              init names))))
