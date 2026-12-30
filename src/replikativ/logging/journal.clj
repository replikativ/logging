(ns replikativ.logging.journal
  "Local EDN diagnostics. No memory mappings in the application process."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [replikativ.logging.writer :as writer])
  (:import [java.io BufferedInputStream ByteArrayOutputStream File]
           [java.nio.file Files LinkOption StandardOpenOption]))

(defn ^:no-doc segments [^File dir]
  (sort-by #(.getName ^File %)
           (filter #(and (re-matches #"events-[0-9]{19}\.edn" (.getName ^File %))
                         (Files/isRegularFile (.toPath ^File %) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
                   (or (.listFiles dir) (throw (java.io.IOException. "Cannot list journal"))))))

(defn- append! [dir limit retained current rows]
  (let [now (System/currentTimeMillis)
        data (.getBytes (str "\n" (apply str (map #(str (pr-str %) "\n") rows))) "UTF-8")
        [^File file since] (or @current
                               (when-let [^File latest (last (segments dir))]
                                 (vreset! current [latest (parse-long (subs (.getName latest) 7 26))])))]
    (when (or (nil? file) (> (+ (.length file) (alength data)) limit) (>= (- now since) 86400000))
      (let [files (segments dir)
            last-id (some-> ^File (last files) .getName (subs 7 26) parse-long)
            id (max now (inc (or last-id 0)))
            fresh (io/file dir (format "events-%019d.edn" id))]
        (doseq [old (drop (dec retained) (reverse files))] (io/delete-file old))
        (when-not (.createNewFile fresh) (throw (java.io.IOException. "Journal name collision")))
        (vreset! current [fresh now])))
    (Files/write (.toPath ^File (first @current)) data
                 (into-array java.nio.file.OpenOption [StandardOpenOption/APPEND LinkOption/NOFOLLOW_LINKS]))))

(defn start!
  "Write sanitized events into an existing private directory. The bounded
   queue drops failed batches and returns counters via :stats."
  [path & opts]
  (apply writer/start! append! (constantly nil) path opts))

(defn ^:no-doc reduce-lines
  "Read complete LF-terminated records in a fixed byte window. Pass the next
   byte offset to step even for blank or damaged lines. Leave a partial last
   record for the next scan."
  [^File file start end step init]
  (with-open [ch (Files/newByteChannel (.toPath file)
                                       (into-array java.nio.file.OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))
              in (BufferedInputStream. (java.nio.channels.Channels/newInputStream
                                        (.position ch start)))]
    (let [line (ByteArrayOutputStream.)]
      (loop [pos (long start) acc init]
        (if (>= pos end)
          acc
          (let [b (.read in)]
            (cond
              (= -1 b) acc
              (= 10 b)
              (let [row (try (edn/read-string (.toString line "UTF-8"))
                             (catch RuntimeException _ nil))
                    v (step acc (inc pos) (when (int? (:time row)) row))]
                (.reset line)
                (if (reduced? v) @v (recur (inc pos) v)))
              :else (do (.write line b) (recur (inc pos) acc)))))))))

(defn project-reduce
  "Scan retained EDN lines in [from-ms,to-ms). Ignore incomplete lines left
   by interrupted writes. A concurrent rotation may remove an older file."
  [path from-ms to-ms paths f init]
  (reduce
   (fn [acc ^File file]
     (try
       (reduce-lines file 0 (.length file)
                     (fn [a _ row]
                       (if (and row (<= from-ms (:time row)) (< (:time row) to-ms))
                         (let [v (f a (mapv #(get-in row %) paths))]
                           (if (reduced? v) (reduced v) v))
                         a)) acc)
       (catch java.nio.file.NoSuchFileException e
         (if (.exists file) (throw e) acc))))
   init (segments (io/file path))))
