(ns replikativ.logging-test
  (:require [clojure.test :refer [deftest is testing]]
            [replikativ.logging :as log]
            [taoensso.trove :as trove]))

(defn- capture
  "The records `f` logs: [{:level :ns :coords :id :msg :data :error}]."
  [f]
  (let [records (atom [])]
    (binding [trove/*log-fn* (fn [ns coords level id lazy_]
                               (swap! records conj
                                      (merge {:ns ns :coords coords :level level :id id}
                                             (select-keys (force lazy_) [:msg :data :error]))))]
      (f))
    @records))

(deftest arities
  (let [[a b c d] (capture #(do (log/info "plain")
                                (log/warn ::id "message")
                                (log/error ::id {:k 1})
                                (log/debug ::id "message" {:k 2})))]
    (is (= {:level :info :id nil :msg "plain"} (select-keys a [:level :id :msg])))
    (is (= {:level :warn :id ::id :msg "message"} (select-keys b [:level :id :msg])))
    (is (= {:level :error :id ::id :data {:k 1}} (select-keys c [:level :id :data])))
    (is (= {:level :debug :id ::id :msg "message" :data {:k 2}}
           (select-keys d [:level :id :msg :data])))
    (is (= "replikativ.logging-test" (:ns a)))))

(deftest coords
  (let [[r] (capture #(log/info ::id "here"))]
    (is (pos-int? (first (:coords r))) "the call site's line, not the macro's")))

(deftest errors
  (let [e (ex-info "boom" {})
        data {:error e :k 1}
        [a b c] (capture #(do (log/warn ::id "failed" data)
                              (log/warn ::id {:error "a string stays data"})
                              (log/warn ::id "no error" {:k 1})))]
    (testing "an exception under :error becomes the record's error"
      (is (identical? e (:error a)))
      (is (= {:k 1} (:data a))))
    (testing "anything else under :error stays in the data"
      (is (nil? (:error b)))
      (is (= {:error "a string stays data"} (:data b))))
    (is (nil? (:error c)))))

(deftest data-is-evaluated-once
  (let [n (atom 0)
        [r] (capture #(log/info ::id "msg" (do (swap! n inc) {:k 1})))]
    (is (= {:k 1} (:data r)))
    (is (= 1 @n))))

(deftest runtime-level
  (let [level-of (fn [retry?] (if retry? :warn :error))
        [a b] (capture #(do (log/log (level-of true) ::id "retrying" {:n 1})
                            (log/log (level-of false) ::id {:n 2})))]
    (is (= [:warn "retrying" {:n 1}] [(:level a) (:msg a) (:data a)]))
    (is (= [:error nil {:n 2}] [(:level b) (:msg b) (:data b)]))))

(deftest raised-messages
  (let [message (fn [f] (try (f) (catch #?(:clj Exception :cljs :default) e [(ex-message e) (ex-data e)])))
        x "a b"]
    (is (= ["Bad \"a b\", not :k" {:x "a b"}] (message #(log/raise "Bad " x ", not " :k {:x x}))))
    (is (= ["Bad a b." {}] (message #(log/raise (str "Bad " x ".") {}))) "text is not quoted again")
    (is (= ["Bad \"a b\"" {}] (message #(log/raise "Bad " (pr-str x) {}))))
    (let [n (atom 0)]
      (capture #(message (fn [] (log/raise "Bad" {:n (swap! n inc)}))))
      (is (= 1 @n) "data is evaluated once"))))
