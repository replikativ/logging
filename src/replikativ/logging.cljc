(ns replikativ.logging
  "Unified structured logging for replikativ projects using trove facade.

   All log calls require a namespaced keyword ID for structured filtering.

   Provides level macros (trace, debug, info, warn, error), a raise macro
   for logging + throwing, and timing utilities.

   Usage:
     (require '[replikativ.logging :as log])

     ;; message only (for backwards compatibility)
     (log/info \"Using config\")

     ;; ID + message
     (log/info :datahike/connector \"Using config\")

     ;; ID + message + data
     (log/info :datahike/connector \"Using config\" {:config c})

     ;; ID + data only
     (log/info :datahike/connector {:config c})

     ;; An exception under :error in the data becomes the record's error,
     ;; so backends print its stack trace
     (log/warn :datahike/gc \"Background GC failed\" {:error e})

     ;; Level chosen at run time
     (log/log (if retry? :warn :error) :datahike/op \"Failed\" {:error e})

     ;; Error logging + throw
     (log/raise \"Invalid input\" {:type :validation-error :input x})

     ;; Timing
     (log/with-timing :info :component/op \"msg\" (body))"
  (:require [taoensso.trove :as trove])
  #?(:cljs (:require-macros [replikativ.logging])))

(defn error-of
  "The platform error (`Throwable`, `js/Error`) under `:error` in `data`, or
   nil. The level macros hand it to Trove as the record's `:error`, so
   backends print its stack trace. Not part of the API: the macros call it."
  {:no-doc true}
  [data]
  (let [e (when (map? data) (get data :error))]
    (when #?(:clj (instance? Throwable e) :cljs (instance? js/Error e))
      e)))

(defn- emit
  "The `trove/log!` call for one log macro call `form`: with its line and
   column, and with an error under `:error` in `data` lifted to the
   record's `:error`."
  [form level id msg data]
  (let [{:keys [line column]} (meta form)
        opts (cond-> {:level level}
               (some? id) (assoc :id id)
               (some? msg) (assoc :msg msg)
               line (assoc :coords [line column]))]
    (if (some? data)
      (let [d (gensym "data") e (gensym "error")]
        `(trove/log! ~(assoc opts
                             :let [d data e `(error-of ~d)]
                             :data `(if ~e (dissoc ~d :error) ~d)
                             :error e)))
      `(trove/log! ~opts))))

(defn- emit-arity
  "The arities the level macros share: `[msg]`, `[id msg-or-data]` (a
   literal map is data) and `[id msg data]`."
  [form level args]
  (case (count args)
    1 (emit form level nil (first args) nil)
    2 (let [[id x] args]
        (if (map? x)
          (emit form level id nil x)
          (emit form level id x nil)))
    3 (let [[id msg data] args]
        (emit form level id msg data))
    (throw (ex-info "A log call takes [msg], [id msg-or-data] or [id msg data]"
                    {:form form}))))

(defmacro trace
  {:arglists '([msg] [id msg-or-data] [id msg data])}
  [& args]
  (emit-arity &form :trace args))

(defmacro debug
  {:arglists '([msg] [id msg-or-data] [id msg data])}
  [& args]
  (emit-arity &form :debug args))

(defmacro info
  {:arglists '([msg] [id msg-or-data] [id msg data])}
  [& args]
  (emit-arity &form :info args))

(defmacro warn
  {:arglists '([msg] [id msg-or-data] [id msg data])}
  [& args]
  (emit-arity &form :warn args))

(defmacro error
  {:arglists '([msg] [id msg-or-data] [id msg data])}
  [& args]
  (emit-arity &form :error args))

(defmacro log
  "Logs at `level`, a keyword chosen at run time, e.g.
   `(log/log (if retrying? :warn :error) :myapp/op \"Failed\" {:error e})`.
   Otherwise as the level macros."
  {:arglists '([level id msg-or-data] [level id msg data])}
  [level & args]
  (when-not (#{2 3} (count args))
    (throw (ex-info "log takes [level id msg-or-data] or [level id msg data]" {:form &form})))
  (emit-arity &form level args))

(defmacro raise
  "Logging an error and throwing an exception with message and structured data.
   Arguments:
   - Any number of strings that describe the error. Anything else is printed with
     `pr-str`, except for a call of `str` or `pr-str`, which gives text already
   - Last argument is a map of data that helps understanding the source of the error"
  [& fragments]
  (let [text? (fn [m] (or (string? m) (and (seq? m) (contains? '#{str pr-str} (first m)))))
        coords [(:line (meta &form)) (:column (meta &form))]]
    `(let [msg# (str ~@(map (fn [m] (if (text? m) m (list 'pr-str m))) (butlast fragments)))
           data# ~(last fragments)]
       (trove/log! {:level :error
                    :msg msg#
                    :data data#
                    :coords ~coords})
       (throw (ex-info msg# data#)))))

(defmacro with-timing
  "Execute body and log duration at specified level. Returns the result of body."
  [level id msg & body]
  (let [cljs? (:ns &env)]
    `(let [start# ~(if cljs? `(js/performance.now) `(/ (System/nanoTime) 1e6))
           result# (do ~@body)
           duration-ms# (- ~(if cljs? `(js/performance.now) `(/ (System/nanoTime) 1e6)) start#)]
       (trove/log! {:level ~level
                    :id ~id
                    :msg ~msg
                    :data {:duration-ms duration-ms#}})
       result#)))

(defmacro debug-timing
  "Execute body and log duration at DEBUG level."
  [id msg & body]
  `(with-timing :debug ~id ~msg ~@body))

(defmacro info-timing
  "Execute body and log duration at INFO level."
  [id msg & body]
  `(with-timing :info ~id ~msg ~@body))
