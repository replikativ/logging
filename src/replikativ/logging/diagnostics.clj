(ns replikativ.logging.diagnostics
  "JVM diagnostics. One Trove handler fans out bounded records. No global installation."
  (:require [taoensso.trove :as trove]))

(def ^:private routine #{:info :warn :error :fatal})

(defn- label [x]
  (when (and (keyword? x) (<= (count (str x)) 160)) x))

(defn- opaque-id [x]
  (cond (uuid? x) x
        (and (string? x) (= 36 (count x))) (parse-uuid x)))

(defn- record [ns-name coords level kind event fields]
  (let [{:keys [data error]} (when event @event)
        source (str ns-name)
        run (opaque-id (:run data))
        exception (cond
                    (instance? Throwable error) (.getName (class error))
                    (contains? (:exception fields) (:exception data)) (:exception data))]
    (reduce-kv
     (fn [m field allowed]
       (let [v (get data field)]
         (if (and (not= field :exception) (keyword? v) (contains? allowed v)) (assoc m field v) m)))
     (cond-> {:time (System/currentTimeMillis) :level level
              :ns (subs source 0 (min 160 (count source)))}
       (label kind) (assoc :kind kind)
       (int? (first coords)) (assoc :line (first coords))
       run (assoc :run run)
       exception (assoc :exception exception))
     fields)))

(defn- claim! [trace kind]
  (when kind
    (loop []
      (let [{:keys [until left kinds] :as t} @trace]
        (when (and (contains? kinds kind) (pos? left) (< (System/nanoTime) until))
          (or (compare-and-set! trace t (update t :left dec)) (recur)))))))

(defn handler
  "Returns :log-fn, :trace!, :stop-trace! and :stats. Pass :next for the
   original handler (it still sees the original event). Sinks run inline,
   so use a bounded offer for I/O. :fields allows extra keyword values and
   a set of explicit :exception class names."
  [{:keys [sinks fields next levels] :or {levels routine fields {}}}]
  (when-not (and (seq sinks) (every? ifn? sinks)
                 (set? levels) (map? fields) (<= (count fields) 16)
                 (every? (fn [[k vs]] (and (label k) (set? vs)
                                           (if (= k :exception)
                                             (every? #(and (string? %) (<= (count %) 160)) vs)
                                             (every? label vs))
                                           (not (#{:ns :kind :time :line :level :run} k)))) fields))
    (throw (IllegalArgumentException. "Expected sinks and a map of fields to allowed keyword sets")))
  (let [trace (atom nil)
        failures (atom 0)
        deliver (fn [ns-name coords level kind event]
                  (try
                    (let [row (record ns-name coords level kind event fields)]
                      (doseq [sink sinks]
                        (try (sink row) (catch Exception _ (swap! failures inc)))))
                    (catch Exception _ (swap! failures inc))))]
    {:log-fn (fn [ns-name coords level kind event]
               (when (and (#{:trace :debug :info :warn :error :fatal} level)
                          (or (contains? levels level) (claim! trace kind)))
                 (binding [trove/*log-fn* nil]
                   (deliver ns-name coords level kind event)))
               (when next (next ns-name coords level kind event)))
     :trace! (fn [kinds duration-ms events]
               (when-not (and (set? kinds) (seq kinds) (every? label kinds)
                              (pos-int? duration-ms) (<= duration-ms 3600000)
                              (pos-int? events) (<= events 100000))
                 (throw (IllegalArgumentException. "Trace needs event kinds, 1–3600000 ms and 1–100000 events")))
               (reset! trace {:kinds kinds :until (+ (System/nanoTime) (* 1000000 duration-ms)) :left events}))
     :stop-trace! #(reset! trace nil)
     :stats #(hash-map :failures @failures)}))
