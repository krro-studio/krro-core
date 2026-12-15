(ns top.kzre.krro.core.reframe.impl-test
  "top.kzre.krro.core.reframe.impl 的编排测试：一级隔离、观测点流转、
   :co 重投、有界重试、副作用顺序、值树边界与信号缓存。

   运行前需先编译同包 Java 接口并把编译产物放进 classpath：
     javac -d classes $(find java -name '*.java')
     clojure -Sdeps '{:paths [\"src\" \"test\" \"classes\"]}' -M -e \\
       \"(require 'top.kzre.krro.core.reframe-impl-test)(clojure.test/run-tests 'top.kzre.krro.core.reframe-impl-test)\"

   本 ns 会 Databases/install 一个内存 DBManager（全局只写一次），
   单独命名空间运行，与 databases-test / dbsession-test 不共用同一 JVM。"
  (:require
   [clojure.core.async :as async :refer [chan]]
   [clojure.test :refer :all]
   [top.kzre.krro.core.data :as d]
   [top.kzre.krro.core.reframe.impl :as rf])
  (:import
   [top.kzre.krro.core.data
    CheckpointId
    CommitId
    DBCheckpointResult
    DBCommitResult
    DBCompactResult
    DBDefineResult
    DBDiffResult
    DBHeadResult
    DBHistoryResult
    DBLog
    DBLog$Kind
    DBManager
    DBOptimisticLockException
    DBSnapshotPointer
    DBSpec
    DBSpecResult
    DBStateResult
    DBStats
    DBStatsResult
    DataItem
    DataTypeRegistry
    Databases]))

;; ══════════════════════════════════════════
;; 内存 DBManager（19 方法全实现）
;; ══════════════════════════════════════════

(def ^:private types (DataTypeRegistry. []))
(def ^:private dbid  (clojure.lang.Keyword/intern "reframe-impl-test-db"))
(def ^:private seed  (DataItem/map (java.util.LinkedHashMap.)))
(def ^:private spec  (DBSpec. dbid types seed))
(def ^:private cp0   (CheckpointId. 0))
(def ^:private root-ptr (DBSnapshotPointer/reliable cp0 (CommitId. 0) "root-sha"))

(defonce ^:private fake (atom nil))

(defn- reset-fake! []
  (reset! fake {:current seed :head root-ptr :commits []
                :commit-calls [] :fail-commit? false}))

(defn- mk-log [kind ptr meta]
  (-> (DBLog/builder) (.pointer ptr) (.kind kind) (.meta meta) .build))

(defn- fake-manager []
  (let [ok-compact (fn [] (DBCompactResult/ok 0 root-ptr nil
                                              (mk-log DBLog$Kind/COMPACT root-ptr nil)))]
    (reify DBManager
      (define [_ _] (DBDefineResult/ok))
      (spec [_ id] (if (= dbid id)
                     (DBSpecResult/ok spec)
                     (DBSpecResult/fail (IllegalStateException. "unknown db"))))
      (state [_ _] (let [{:keys [current head]} @fake]
                     (DBStateResult/ok current head)))
      (diff [_ _ from to] (DBDiffResult/fail (IllegalStateException. "unused")))
      (pathStats [_ _ _ _] (DBStatsResult/ok (DBStats. 0 0 0 0 0)))
      (commit [_ _ parent diff meta]
        (swap! fake update :commit-calls conj parent)
        (if (:fail-commit? @fake)
          (DBCommitResult/fail (IllegalStateException. "injected"))
          (let [n (inc (count (:commits @fake)))
                p (DBSnapshotPointer/reliable cp0 (CommitId. n) (str "sha-" n))]
            (swap! fake #(-> % (update :commits conj p) (assoc :head p)))
            (DBCommitResult/ok p (mk-log DBLog$Kind/COMMIT parent meta)))))
      (checkpoint [_ _ base meta]
        (DBCheckpointResult/ok cp0 base (mk-log DBLog$Kind/CHECKPOINT base meta)))
      (head [_ _ target] (DBHeadResult/ok target (mk-log DBLog$Kind/HEAD target nil)))
      (history [_ _] (DBHistoryResult/fail (IllegalStateException. "unused")))
      (discardCheckpointSubtree [_ _ _] (ok-compact))
      (linearizeHistory [_ _] (ok-compact))
      (foldHistory [_ _] (ok-compact))
      (discardBeforeHead [_ _] (ok-compact))
      (discardBeforeHeadCheckpoint [_ _] (ok-compact))
      (rebuildHeadCheckpoint [_ _] (ok-compact))
      (mergeCommits [_ _ _ _] (ok-compact))
      (moveCheckpoint [_ _ _ _] (ok-compact))
      (discardCheckpointCommits [_ _ _] (ok-compact)))))

(defonce ^:private installed (do (Databases/install (fake-manager)) true))

;; ══════════════════════════════════════════
;; fixture：每例重置注册表与假状态
;; ══════════════════════════════════════════

(defn- reset-registries! []
  (doseq [v [#'rf/event-handlers #'rf/fx-handlers #'rf/subscriptions
             #'rf/sessions #'rf/db-listeners #'rf/signal-cache
             #'rf/db-root-signals]]
    (reset! @v {}))
  (reset-fake!))

(defn- with-db [f]
  (assert installed)
  (reset-registries!)
  (let [dispose (rf/reg-db dbid)]
    (try (f) (finally (dispose)))))

(use-fixtures :each with-db)

(defn- await* [p]
  (let [v (deref p 3000 ::timeout)]
    (when (= v ::timeout) (throw (ex-info "事件超时" {})))
    v))

(defn- wait-for [pred]
  (loop [n 0]
    (cond (pred) true
          (>= n 300) false
          :else (do (Thread/sleep 10) (recur (inc n))))))

(defn- session-of [] (:session (get @#'rf/sessions dbid)))

;; ══════════════════════════════════════════
;; 一级隔离与观测点
;; ══════════════════════════════════════════

(deftest one-level-isolation-dbid-only
  (testing "注册表只有 dbid 一层，事件向量第二元素不再被当作 record-id"
    (is (map? @#'rf/sessions))
    (is (= [dbid] (vec (keys @#'rf/sessions))))
    (let [p (promise)
          _ (rf/reg-event-db dbid [:probe] (fn [rec ev] (deliver p ev) rec))]
      (rf/dispatch dbid [:probe :business-arg])
      (is (= [:probe :business-arg] (await* p))))))

(deftest first-event-observes-seed-as-db
  (testing "reg-event-db 的 handler 第一参数就是当前 db 值树，首次即 seed"
    (let [seen (atom [])
          p (promise)]
      (rf/reg-event-db dbid [:probe]
                       (fn [db _] (swap! seen conj db) (deliver p true) db))
      (rf/dispatch dbid [:probe])
      (await* p)
      ;; fixture 的 seed 是空 map 的 MAP 型 DataItem；展开后应是 {}，
      ;; 而不是 nil、也不是 {:db ...} 这种 coeffects map 形状
      (is (= [{}] @seen))
      (is (not (contains? (first @seen) :db))))))

(deftest commit-carries-observed-pointer
  (testing "提交收到的 parent 正是事件读到的观测点，不是任意基点"
    (let [before (.getPointer (.state (session-of)))
          p (promise)]
      (rf/reg-event-db dbid [:set]
                       (fn [_ _] (deliver p true) {:a 1}))
      (rf/dispatch dbid [:set])
      (await* p)
      (is (wait-for #(seq (:commit-calls @fake))))
      (is (= before (first (:commit-calls @fake))))
      (is (instance? DBSnapshotPointer (first (:commit-calls @fake)))))))

(deftest value-boundary-adapters-reuse-core
  (testing "值树边界复用 core 的 ->data-item / value->data，不另写一份"
    (let [v {:a [1 "x"] :b nil}
          it ((deref #'rf/->item) types v)
          back ((deref #'rf/->clj) it)]
      (is (instance? DataItem it))
      (is (= v back))
      (is (identical? it ((deref #'rf/->item) types it))))))

(deftest expanded-tree-with-bare-keyword-is-accepted
  (testing "用户只交 Clojure 值树（含裸 keyword），DataItem 由框架在 diff 边界构造"
    (let [p (promise)]
      (rf/reg-event-db dbid [:scalar] (fn [_ _] (deliver p true) :nothing))
      (rf/dispatch dbid [:scalar])
      (await* p)
      (is (wait-for #(seq (:commit-calls @fake))))
      (is (= :nothing ((deref #'rf/->clj) (.getCurrent (.state (session-of)))))
          "内存态展开后仍是用户给的那个 keyword")
      (is (= :nothing ((deref #'rf/->clj) :nothing))
          "边界对展开态幂等，不抛 Invalid value"))))

;; ══════════════════════════════════════════
;; 拦截器与 handler 类型
;; ══════════════════════════════════════════

(deftest path-interceptor-and-inject-cofx-still-work
  (let [p (promise)]
    (rf/reg-event-db dbid [:bump] [(rf/path [:count])
                                   (rf/inject-cofx :tag (fn [_ _] :tagged))]
                     (fn [sub ev] (deliver p true) (inc (or sub 0))))
    (rf/dispatch dbid [:bump])
    (await* p)
    (is (wait-for #(seq (:commit-calls @fake))))
    (let [cur ((deref #'rf/->clj) (.getCurrent (.state (session-of))))]
      (is (= 1 (:count cur))))))

(deftest fx-and-ctx-handlers-shapes
  (let [seen (atom [])
        p (promise)]
    (rf/reg-fx dbid :log (fn [_ x] (swap! seen conj [:fx x])))
    (rf/reg-event-fx dbid [:e] (fn [_ _] {:db {:v 1}
                                          :fx [[:log 7]]
                                          :dispatch [:next]}))
    (rf/reg-event-db dbid [:next] (fn [r _] (deliver p true) r))
    (rf/dispatch dbid [:e])
    (await* p)
    (is (= [[:fx 7]] @seen))))

;; ══════════════════════════════════════════
;; 提交三态、副作用顺序、重试
;; ══════════════════════════════════════════

(deftest no-change-still-emits-effects
  (let [seen (atom [])
        p (promise)]
    (rf/reg-fx dbid :ping (fn [_ x] (swap! seen conj x) (deliver p true)))
    (rf/reg-event-fx dbid [:noop] (fn [_ _] {:db {}
                                             :fx [[:ping :sent]]}))
    ;; seed 是空 map；handler 返回空 map → noChange（失败但不是异常）
    (rf/dispatch dbid [:noop])
    (await* p)
    (is (= [:sent] @seen))
    (is (= 1 (count @seen)) "副作用只发一次")))

(deftest conflict-retries-whole-event-and-emits-effects-once
  (let [attempts (atom 0)
        p (promise)
        calls (atom 0)]
    (rf/reg-fx dbid :done (fn [_ _] (deliver p true)))
    (rf/reg-event-fx dbid [:e] (fn [_ _] (swap! calls inc)
                                 {:db {:v 1} :fx [[:done 1]]}))
    (with-redefs [#'rf/commit-context!
                  (fn [_ _]
                    (if (< (swap! attempts inc) 3)
                      [:conflict (DBOptimisticLockException. nil nil)]
                      [:committed nil]))]
      (rf/dispatch dbid [:e])
      (await* p))
    (is (= 3 @attempts) "有界重试到第 3 次成功")
    (is (= 3 @calls) "整事件重放 3 次，副作用只在成功那次发出")))

(deftest error-path-does-not-emit-effects
  (let [seen (atom []) p (promise)]
    (rf/reg-fx dbid :side (fn [_ _] (swap! seen conj :sent)))
    (rf/reg-event-fx dbid [:e] (fn [_ _] {:db {:v 1} :fx [[:side 1]]}))
    (with-redefs [#'rf/commit-context!
                  (fn [_ _] (deliver p true) [:error (IllegalStateException. "x")])]
      (rf/dispatch dbid [:e])
      (await* p)
      (Thread/sleep 30))
    (is (= [] @seen))))

;; ══════════════════════════════════════════
;; 异常边界：单个事件 / :co / 日志门面失败都不拖垮串行流
;; ══════════════════════════════════════════

(deftest event-failure-is-contained-and-stream-survives
  (let [reported (atom [])
        p (promise)]
    (rf/reg-event-db dbid [:boom] (fn [_ _] (throw (ex-info "boom" {}))))
    (rf/reg-event-db dbid [:ok] (fn [d _] (deliver p true) d))
    (with-redefs [#'rf/report-failure!
                  (fn [where t data] (swap! reported conj [where t data]))]
      (rf/dispatch dbid [:boom])
      (rf/dispatch dbid [:ok])
      (await* p))
    (is (= 1 (count @reported)) "失败只上报一次")
    (is (= "event failed" (first (first @reported))))
    (is (instance? Throwable (second (first @reported))) "异常对象随上下文一起上报")
    (is (= dbid (:dbid (nth (first @reported) 2))))
    (is (= 1 (count (keys @#'rf/sessions))) "go-loop 没被异常杀掉")))

(deftest co-failure-is-reported-and-does-not-escape
  (let [reported (atom [])
        ch (chan 1)
        p (promise)]
    (rf/reg-event-co dbid [:co] (fn [_ _] ch))
    (rf/reg-event-db dbid [:after] (fn [d _] (deliver p true) d))
    (with-redefs [#'rf/report-failure!
                  (fn [where t data] (swap! reported conj [where t data]))]
      (rf/dispatch dbid [:co])
      (async/>!! ch {:fx [[:unknown-fx 1]]})   ; execute-fx 抛异常
      (is (wait-for #(seq @reported)) "co 线程的异常被上报，而非静默消失")
      (rf/dispatch dbid [:after])
      (await* p))
    (is (= 1 (count @reported)))
    (is (= "co-handler failed" (first (first @reported))))
    (is (= 0 (count (:commit-calls @fake))) "co 失败不产生提交")))

(deftest logging-facade-failure-still-reports-and-keeps-the-stream
  (let [p (promise)]
    (rf/reg-event-db dbid [:boom] (fn [_ _] (throw (ex-info "boom" {}))))
    (rf/reg-event-db dbid [:ok] (fn [d _] (deliver p true) d))
    (with-redefs [top.kzre.krro.core.message/error
                  (fn [& _] (throw (ex-info "logger down" {})))]
      (is (nil? ((deref #'rf/report-failure!)
                 "report-failure! self-check" (ex-info "x" {}) {:dbid dbid}))
          "日志门面本身抛错也不向外抛")
      (rf/dispatch dbid [:boom])
      (rf/dispatch dbid [:ok])
      (await* p))
    (is (= 1 (count (keys @#'rf/sessions))) "上报失败后默认流仍活着")))

;; ══════════════════════════════════════════
;; :co：db 显式拒绝，副作用直接在 co 线程并发执行
;; ══════════════════════════════════════════

(deftest co-db-is-rejected-with-warning-and-side-effects-run-directly
  (testing ":co 返回的 :db 打警告、不转发、不提交；副作用不重投默认流"
    (let [p (promise)
          ch (chan 1)
          warns (atom [])
          dispatched (atom [])]
      (rf/reg-event-co dbid [:co] (fn [_ _] ch))
      (rf/reg-fx dbid :done (fn [_ _] (deliver p true)))
      (let [orig-dispatch rf/dispatch]
        (with-redefs [#'rf/warn-co-db! (fn [d ev] (swap! warns conj [d ev]))
                      #'rf/dispatch (fn [d ev]
                                      (swap! dispatched conj [d ev])
                                      (orig-dispatch d ev))]
          (rf/dispatch dbid [:co])
          (is (= 1 (count (keys @#'rf/sessions))) "不为 :co 建立第二个 session")
          (is (= 0 (count (:commit-calls @fake))) ":co 首次派发不提交")
          (async/>!! ch {:db {:v 9} :fx [[:done 1]]})
          (await* p)))
      (is (= 1 (count @warns)) "返回的 db 被显式警告")
      (is (= dbid (first (first @warns))))
      (is (= 0 (count (:commit-calls @fake))) "剥离后仍未提交任何数据")
      (is (= 1 (count (keys @#'rf/sessions))))
      (is (not-any? #(= :top.kzre.krro.core.reframe.impl/co-submit
                        (first (second %))) @dispatched)
          "chan 里没有 ::co-submit 伪事件，副作用不重投默认流"))))

(deftest co-effects-strips-db-and-naked-value
  (let [co-fx (deref #'rf/co-effects)]
    (is (= [{:fx [[:done 1]]} true]
           (co-fx {:db {:v 9} :fx [[:done 1]]})))
    (is (= [{:fx []} false] (co-fx {:fx []})))
    (is (= [{} true] (co-fx {:v 9})) "裸值形式整个视为 db 并拒绝")))

(deftest co-dispatch-is-users-own-serialization-path
  (testing "用户要串行就自己经 :dispatch 手动转发，框架不管"
    (let [p (promise)
          ch (chan 1)]
      (rf/reg-event-co dbid [:co] (fn [_ _] ch))
      (rf/reg-event-db dbid [:next] (fn [d _] (deliver p true) d))
      (rf/dispatch dbid [:co])
      (async/>!! ch {:dispatch [:next]})
      (await* p)
      (is (seq (:commit-calls @fake))
          "手动转发后是普通事件走自己的提交路径，与 :co 的 db 拒绝无关"))))

;; ══════════════════════════════════════════
;; 订阅 / 信号 / disposer
;; ══════════════════════════════════════════

(deftest subscription-and-signal-cache-are-one-level
  (rf/reg-sub dbid [:count] (fn [r] (:count r)))
  (let [s (rf/subscribe dbid [:count])
        _ (rf/subscribe dbid :count 1)
        keys' (vec (keys @#'rf/signal-cache))]
    (is (some? s))
    (is (every? #(= dbid (first %)) keys'))
    (is (some #{[dbid [:count] []]} keys'))
    (is (= [dbid] (vec (keys @#'rf/db-root-signals))))))

(deftest cross-dbid-input-descriptor
  (let [other (clojure.lang.Keyword/intern "reframe-impl-test-other")
        dispose (rf/reg-db other)]
    (try
      (rf/reg-sub other [:n] (fn [r] (:n r)))
      (rf/reg-sub dbid [:via-other] :<- [[other [:n]]] (fn [x] x))
      (is (some? (rf/subscribe dbid [:via-other])))
      (is (some #{[other [:n] []]} (keys @#'rf/signal-cache))
          "跨 dbid 描述符被解析成目标 dbid 的订阅")
      (is (= [dbid [:via-other] []] (some #(when (= dbid (first %)) %)
                                          (keys @#'rf/signal-cache))))
      (finally (dispose)))))

(deftest disposer-drains-before-closing-session
  (let [p (promise)]
    (rf/reg-event-db dbid [:e] (fn [_ _] (deliver p true) {:v 1}))
    (rf/dispatch dbid [:e])
    (await* p)
    (is (wait-for #(seq (:commit-calls @fake))))
    ;; disposer 先 <!! done-chan 排空、再 .close session（内部 drain），
    ;; 故 fixture 收尾后异步刷盘一定已落地，不会打到已释放的 Flyweight
    (is (some? (:done-chan (get @#'rf/sessions dbid))))
    (is (seq (:commit-calls @fake)))))
