(ns replikativ.logging.diagnostics-test
  (:require [clojure.test :refer [deftest is]]
            [replikativ.logging :as log]
            [replikativ.logging.diagnostics :as d]
            [taoensso.trove :as trove]))

(deftest safe-fan-out
  (let [seen (atom []) calls (atom 0) run (random-uuid)
        h (d/handler {:fields {:stage #{:publish} :reason #{:busy}}
                      :next (fn [& _] (swap! calls inc))
                      :sinks [(fn [_] (log/info ::nested "nested") (throw (ex-info "sink" {})))
                              #(swap! seen conj %)]})]
    (binding [trove/*log-fn* (:log-fn h)]
      (log/error ::failure "private" {:run (str run) :stage :publish :reason :private
                                      :error (ex-info "private" {:input "private"})}))
    (is (= 1 @calls (:failures ((:stats h))) (count @seen)))
    (is (= {:run run :kind ::failure :stage :publish :exception "clojure.lang.ExceptionInfo"}
           (select-keys (first @seen) [:run :kind :stage :exception])))
    (is (not (.contains (pr-str @seen) "private")))))

(deftest trace-is-lazy-scoped-and-finite
  (let [calls (atom 0) h (d/handler {:sinks [(fn [_] nil)]})
        emit #(binding [trove/*log-fn* (:log-fn h)]
                (log/debug ::x (swap! calls inc)))]
    (emit)
    (is (zero? @calls))
    ((:trace! h) #{::x} 30000 3)
    (binding [trove/*log-fn* (:log-fn h)] (log/debug ::y (swap! calls inc)))
    (run! deref (repeatedly 16 #(future (emit))))
    (is (= 3 @calls))
    ((:trace! h) #{::x} 1 1)
    (Thread/sleep 5)
    (emit)
    (is (= 3 @calls))))

(deftest typed-failure-fields
  (let [seen (atom [])
        h (d/handler {:sinks [#(swap! seen conj %)] :fields {:exception #{"java.io.IOException"}}})]
    (binding [trove/*log-fn* (:log-fn h)]
      (log/error ::failure {:exception "java.io.IOException"})
      (log/error ::failure {:exception "private"}))
    (is (= ["java.io.IOException" nil] (mapv :exception @seen)))))
