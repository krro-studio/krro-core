(ns top.kzre.krro.session-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [top.kzre.krro.core.session :as sess])
  (:import
    (top.kzre.krro.core Identity)
    (top.kzre.krro.core.session ResourceProxy Session)
    (java.lang AutoCloseable)
    (java.util.concurrent ConcurrentHashMap Future ScheduledFuture)))

;; ── 测试资源类型 ──────────────────────────────────────

(defrecord TestDoc [id content]
  Identity
  (identity [_] id))

(defrecord TestConn [id])

;; ── 观察记录器 ────────────────────────────────────────

(def ^:dynamic *decode-log* nil)
(def ^:dynamic *dispose-log* nil)

(defn- log-decode! [id]
  (when *decode-log* (swap! *decode-log* conj id)))

(defn- log-dispose! [id kind]
  (when *dispose-log* (swap! *dispose-log* conj [kind id])))

;; ── 资源注册 ──────────────────────────────────────────

(defn- reg-test-resources! []
  (sess/reg-resource ::doc
                     {:class TestDoc
                      :encode-fn  (fn [doc] {:id (:id doc) :content (:content doc)})
                      :decode-fn  (fn [payload]
                                    (log-decode! (:id payload))
                                    (->TestDoc (:id payload) (:content payload)))
                      :dispose-fn (fn [{:keys [identity]}]
                                    (log-dispose! identity :doc))})

  (sess/reg-resource ::conn
                     {:class TestConn
                      :dispose-fn (fn [{:keys [identity]}]
                                    (log-dispose! identity :conn))}))

;; ── 全局状态重置 ──────────────────────────────────────

(defn- reset-session-state! []
  ;; 取消挂起的虚拟化任务
  ;; pending-virtualize 是 (atom {})，两个 @ 拿到 map
  (doseq [[_ f] @@#'sess/pending-virtualize]
    (when (instance? Future f)
      (.cancel ^Future f false)))
  (reset! @#'sess/pending-virtualize {})
  ;; 重建初始 history
  (let [init-version (@#'sess/version {} true)]
    (reset! @#'sess/history* {:current 0 :versions [init-version]}))
  ;; obj-cache 是直接存的 ConcurrentHashMap，单 @ 拿到 map 本身
  (.clear ^ConcurrentHashMap @#'sess/obj-cache)
  (reset! @#'sess/active-regions {})
  (reset! @#'sess/pin-counts {})
  (reset! @#'sess/session-registry {}))

;; ── fixtures ─────────────────────────────────────────

(use-fixtures :once
              (fn [f]
                (reg-test-resources!)
                (f)))

(use-fixtures :each
              (fn [f]
                (reset-session-state!)
                (sess/set-warm-ms! 60000)
                (sess/set-max-history-count! 100)
                (try
                  (f)
                  (finally
                    (reset-session-state!)
                    (sess/set-warm-ms! 60000)))))

;; ── 基本读取 ──────────────────────────────────────────

(deftest basic-commit-and-read
  (sess/commit {:x 1 :y "hello"})
  (sess/<>
    (sess/lets [r [:x]]
               (is (= 1 (:x r)))
               (is (= "hello" (:y r))))))

;; ── 虚拟化与物化 ──────────────────────────────────────

(deftest resource-virtualize-and-materialize
  (let [decode-log (atom [])]
    (binding [*decode-log* decode-log]
      (sess/commit {:doc (->TestDoc :d1 "hello")})
      (is (empty? @decode-log) "commit 时未 decode")
      (sess/<>
        (sess/lets [r [:doc]]
                   (let [d (:doc r)]
                     (is (instance? TestDoc d))
                     (is (= "hello" (:content d))))))
      (is (= [:d1] @decode-log) "deref 时 decode 一次"))))

;; ── 区域租约 ──────────────────────────────────────────

(deftest region-materializes-only-declared-paths
  (sess/commit {:a (->TestDoc :d1 "a")
                :b (->TestDoc :d2 "b")})
  (sess/<>
    (sess/lets [r [:a]]
               (is (instance? TestDoc (:a r)) "声明路径被物化")
               (is (instance? ResourceProxy (:b r)) "未声明路径保持 proxy"))))

(deftest multiple-region-bindings
  (sess/commit {:a (->TestDoc :d1 "a")
                :b (->TestDoc :d2 "b")})
  (sess/<>
    (sess/lets [ra [:a] rb [:b]]
               (is (instance? TestDoc (:a ra)))
               (is (instance? TestDoc (:b rb))))))

(deftest nested-regions-share-materialized
  (sess/commit {:a (->TestDoc :d1 "a")
                :b (->TestDoc :d2 "b")})
  (sess/<>
    (sess/lets [outer [:a]]
               (is (instance? TestDoc (:a outer)))
               (sess/lets [inner [:b]]
                          (is (instance? TestDoc (:a inner)) "内层能看到外层已物化的资源")
                          (is (instance? TestDoc (:b inner)))))))

;; ── undo / redo ───────────────────────────────────────

(deftest undo-redo
  (sess/commit {:x 1})
  (sess/commit {:x 2})
  (sess/commit {:x 3})
  (sess/<>
    (sess/lets [r [:x]] (is (= 3 (:x r)))))
  (sess/undo!)
  (sess/<>
    (sess/lets [r [:x]] (is (= 2 (:x r)))))
  (sess/undo!)
  (sess/<>
    (sess/lets [r [:x]] (is (= 1 (:x r)))))
  (sess/redo!)
  (sess/<>
    (sess/lets [r [:x]] (is (= 2 (:x r))))))

;; ── commit 裁剪与释放 ─────────────────────────────────

(deftest commit-trims-and-disposes
  (let [dispose-log (atom [])]
    (binding [*dispose-log* dispose-log]
      (sess/set-max-history-count! 2)
      (sess/commit {:doc (->TestDoc :d1 "a")})
      (sess/commit {:doc (->TestDoc :d2 "b")})
      (sess/commit {:doc (->TestDoc :d3 "c")})
      (is (= [[:doc :d1]] @dispose-log) "超出上限的版本被 dispose"))))

(deftest snapshot-commit-discards-on-next-commit
  (sess/commit {:x 1})
  (sess/commit {:x 2} {:snapshot? true})
  (sess/commit {:x 3})
  (sess/<>
    (sess/lets [r [:x]] (is (= 3 (:x r)))))
  (sess/undo!)
  (sess/<>
    (sess/lets [r [:x]]
               (is (= 1 (:x r)) "snapshot 被丢弃，undo 跳过到 v1"))))

;; ── pin 保护 ──────────────────────────────────────────

(deftest pin-protects-from-virtualize
  (sess/set-warm-ms! 0)
  (sess/commit {:doc (->TestDoc :d1 "hello")})
  (sess/<>
    (sess/pin! sess/*session* :d1)
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r))))
    (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
        "pin 期间即使 warm-ms=0 也不虚拟化")
    (sess/unpin! :d1)))

(deftest pin-refcount
  (sess/set-warm-ms! 0)
  (sess/commit {:doc (->TestDoc :d1 "hello")})
  (sess/<>
    (sess/pin! sess/*session* :d1)
    (sess/pin! sess/*session* :d1)
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r))))
    (sess/unpin! :d1)
    (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
        "计数未归零，仍不虚拟化")
    (sess/unpin! :d1)
    (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1)))))

;; ── obj-cache 按 identity 共享 ────────────────────────

(deftest obj-cache-shared-by-identity
  (let [decode-log (atom [])]
    (binding [*decode-log* decode-log]
      (let [doc (->TestDoc :d1 "shared")]
        (sess/commit {:doc doc})
        (sess/commit {:doc doc})
        (sess/<>
          (sess/lets [r [:doc]]
                     (is (instance? TestDoc (:doc r))))
          (sess/lets [r [:doc]]
                     (is (instance? TestDoc (:doc r)))))
        (is (= 1 (count @decode-log))
            "跨 version 同 identity 只 decode 一次")))))

;; ── 防抖 warm-ms ──────────────────────────────────────

(deftest warm-ms-debounce
  (sess/set-warm-ms! 50)
  (sess/commit {:doc (->TestDoc :d1 "a")})
  (sess/<>
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r)))))
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "region 退出后 50ms 内不虚拟化")
  (Thread/sleep 300)
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "warm 窗口到期后虚拟化"))

(deftest warm-ms-cancels-pending
  (let [decode-log (atom [])]
    (binding [*decode-log* decode-log]
      (sess/set-warm-ms! 100)
      (sess/commit {:doc (->TestDoc :d1 "a")})
      (sess/<>
        (sess/lets [r [:doc]]
                   (is (instance? TestDoc (:doc r)))))
      (Thread/sleep 20)
      (sess/<>
        (sess/lets [r [:doc]]
                   (is (instance? TestDoc (:doc r)))))
      (is (= 1 (count @decode-log))
          "warm 窗口内再次访问命中 cache"))))

;; ── 嵌套 <> 复用外层会话 ──────────────────────────────

(deftest nested-session-reuses
  (sess/commit {:x 1})
  (let [session-count (atom 0)]
    (with-redefs [sess/session (let [orig sess/session]
                                 (fn []
                                   (swap! session-count inc)
                                   (orig)))]
      (sess/<>
        (sess/<>
          (sess/lets [r [:x]]
                     (is (= 1 (:x r)))))))
    (is (= 1 @session-count) "嵌套 <> 只打开一个会话")))

;; ── Session 直接使用（低层 API） ──────────────────────

(deftest session-returns-session
  (sess/commit {:x 1})
  (let [s (sess/session)]
    (try
      (is (instance? Session s))
      (is (= 1 (:x @s)))
      (finally
        (.close ^AutoCloseable s)))))(ns top.kzre.krro.session-test
                                         (:require
                                           [clojure.test :refer [deftest is testing use-fixtures]]
                                           [top.kzre.krro.core.session :as sess])
                                         (:import
                                           (top.kzre.krro.core Identity)
                                           (top.kzre.krro.core.session ResourceProxy Session)
                                           (java.lang AutoCloseable)
                                           (java.util.concurrent ConcurrentHashMap Future ScheduledFuture)))

;; ── 测试资源类型 ──────────────────────────────────────

(defrecord TestDoc [id content]
  Identity
  (identity [_] id))

(defrecord TestConn [id])

;; ── 观察记录器 ────────────────────────────────────────

(def ^:dynamic *decode-log* nil)
(def ^:dynamic *dispose-log* nil)

(defn- log-decode! [id]
  (when *decode-log* (swap! *decode-log* conj id)))

(defn- log-dispose! [id kind]
  (when *dispose-log* (swap! *dispose-log* conj [kind id])))

;; ── 资源注册 ──────────────────────────────────────────

(defn- reg-test-resources! []
  (sess/reg-resource ::doc
                     {:class TestDoc
                      :encode-fn  (fn [doc] {:id (:id doc) :content (:content doc)})
                      :decode-fn  (fn [payload]
                                    (log-decode! (:id payload))
                                    (->TestDoc (:id payload) (:content payload)))
                      :dispose-fn (fn [{:keys [identity]}]
                                    (log-dispose! identity :doc))})

  (sess/reg-resource ::conn
                     {:class TestConn
                      :dispose-fn (fn [{:keys [identity]}]
                                    (log-dispose! identity :conn))}))

;; ── 全局状态重置 ──────────────────────────────────────

(defn- reset-session-state! []
  ;; 取消挂起的虚拟化任务
  ;; pending-virtualize 是 (atom {})，两个 @ 拿到 map
  (doseq [[_ f] @@#'sess/pending-virtualize]
    (when (instance? Future f)
      (.cancel ^Future f false)))
  (reset! @#'sess/pending-virtualize {})
  ;; 重建初始 history
  (let [init-version (@#'sess/version {} true)]
    (reset! @#'sess/history* {:current 0 :versions [init-version]}))
  ;; obj-cache 是直接存的 ConcurrentHashMap，单 @ 拿到 map 本身
  (.clear ^ConcurrentHashMap @#'sess/obj-cache)
  (reset! @#'sess/active-regions {})
  (reset! @#'sess/pin-counts {})
  (reset! @#'sess/session-registry {}))

;; ── fixtures ─────────────────────────────────────────

(use-fixtures :once
              (fn [f]
                (reg-test-resources!)
                (f)))

(use-fixtures :each
              (fn [f]
                (reset-session-state!)
                (sess/set-warm-ms! 60000)
                (sess/set-max-history-count! 100)
                (try
                  (f)
                  (finally
                    (reset-session-state!)
                    (sess/set-warm-ms! 60000)))))

;; ── 基本读取 ──────────────────────────────────────────

(deftest basic-commit-and-read
  (sess/commit {:x 1 :y "hello"})
  (sess/<>
    (sess/lets [r [:x]]
               (is (= 1 (:x r)))
               (is (= "hello" (:y r))))))

;; ── 虚拟化与物化 ──────────────────────────────────────

(deftest resource-virtualize-and-materialize
  (let [decode-log (atom [])]
    (binding [*decode-log* decode-log]
      (sess/commit {:doc (->TestDoc :d1 "hello")})
      (is (empty? @decode-log) "commit 时未 decode")
      (sess/<>
        (sess/lets [r [:doc]]
                   (let [d (:doc r)]
                     (is (instance? TestDoc d))
                     (is (= "hello" (:content d))))))
      (is (= [:d1] @decode-log) "deref 时 decode 一次"))))

;; ── 区域租约 ──────────────────────────────────────────

(deftest region-materializes-only-declared-paths
  (sess/commit {:a (->TestDoc :d1 "a")
                :b (->TestDoc :d2 "b")})
  (sess/<>
    (sess/lets [r [:a]]
               (is (instance? TestDoc (:a r)) "声明路径被物化")
               (is (instance? ResourceProxy (:b r)) "未声明路径保持 proxy"))))

(deftest multiple-region-bindings
  (sess/commit {:a (->TestDoc :d1 "a")
                :b (->TestDoc :d2 "b")})
  (sess/<>
    (sess/lets [ra [:a] rb [:b]]
               (is (instance? TestDoc (:a ra)))
               (is (instance? TestDoc (:b rb))))))

(deftest nested-regions-share-materialized
  (sess/commit {:a (->TestDoc :d1 "a")
                :b (->TestDoc :d2 "b")})
  (sess/<>
    (sess/lets [outer [:a]]
               (is (instance? TestDoc (:a outer)))
               (sess/lets [inner [:b]]
                          (is (instance? TestDoc (:a inner)) "内层能看到外层已物化的资源")
                          (is (instance? TestDoc (:b inner)))))))

;; ── undo / redo ───────────────────────────────────────

(deftest undo-redo
  (sess/commit {:x 1})
  (sess/commit {:x 2})
  (sess/commit {:x 3})
  (sess/<>
    (sess/lets [r [:x]] (is (= 3 (:x r)))))
  (sess/undo!)
  (sess/<>
    (sess/lets [r [:x]] (is (= 2 (:x r)))))
  (sess/undo!)
  (sess/<>
    (sess/lets [r [:x]] (is (= 1 (:x r)))))
  (sess/redo!)
  (sess/<>
    (sess/lets [r [:x]] (is (= 2 (:x r))))))

;; ── commit 裁剪与释放 ─────────────────────────────────

(deftest commit-trims-and-disposes
  (let [dispose-log (atom [])]
    (binding [*dispose-log* dispose-log]
      (sess/set-max-history-count! 2)
      (sess/commit {:doc (->TestDoc :d1 "a")})
      (sess/commit {:doc (->TestDoc :d2 "b")})
      (sess/commit {:doc (->TestDoc :d3 "c")})
      (is (= [[:doc :d1]] @dispose-log) "超出上限的版本被 dispose"))))

(deftest snapshot-commit-discards-on-next-commit
  (sess/commit {:x 1})
  (sess/commit {:x 2} {:snapshot? true})
  (sess/commit {:x 3})
  (sess/<>
    (sess/lets [r [:x]] (is (= 3 (:x r)))))
  (sess/undo!)
  (sess/<>
    (sess/lets [r [:x]]
               (is (= 1 (:x r)) "snapshot 被丢弃，undo 跳过到 v1"))))

;; ── pin 保护 ──────────────────────────────────────────

(deftest pin-protects-from-virtualize
  (sess/set-warm-ms! 0)
  (sess/commit {:doc (->TestDoc :d1 "hello")})
  (sess/<>
    (sess/pin! sess/*session* :d1)
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r))))
    (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
        "pin 期间即使 warm-ms=0 也不虚拟化")
    (sess/unpin! :d1)))

(deftest pin-refcount
  (sess/set-warm-ms! 0)
  (sess/commit {:doc (->TestDoc :d1 "hello")})
  (sess/<>
    (sess/pin! sess/*session* :d1)
    (sess/pin! sess/*session* :d1)
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r))))
    (sess/unpin! :d1)
    (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
        "计数未归零，仍不虚拟化")
    (sess/unpin! :d1)
    (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1)))))

;; ── obj-cache 按 identity 共享 ────────────────────────

(deftest obj-cache-shared-by-identity
  (let [decode-log (atom [])]
    (binding [*decode-log* decode-log]
      (let [doc (->TestDoc :d1 "shared")]
        (sess/commit {:doc doc})
        (sess/commit {:doc doc})
        (sess/<>
          (sess/lets [r [:doc]]
                     (is (instance? TestDoc (:doc r))))
          (sess/lets [r [:doc]]
                     (is (instance? TestDoc (:doc r)))))
        (is (= 1 (count @decode-log))
            "跨 version 同 identity 只 decode 一次")))))

;; ── 防抖 warm-ms ──────────────────────────────────────

(deftest warm-ms-debounce
  (sess/set-warm-ms! 50)
  (sess/commit {:doc (->TestDoc :d1 "a")})
  (sess/<>
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r)))))
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "region 退出后 50ms 内不虚拟化")
  (Thread/sleep 300)
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "warm 窗口到期后虚拟化"))

(deftest warm-ms-cancels-pending
  (let [decode-log (atom [])]
    (binding [*decode-log* decode-log]
      (sess/set-warm-ms! 100)
      (sess/commit {:doc (->TestDoc :d1 "a")})
      (sess/<>
        (sess/lets [r [:doc]]
                   (is (instance? TestDoc (:doc r)))))
      (Thread/sleep 20)
      (sess/<>
        (sess/lets [r [:doc]]
                   (is (instance? TestDoc (:doc r)))))
      (is (= 1 (count @decode-log))
          "warm 窗口内再次访问命中 cache"))))

;; ── 嵌套 <> 复用外层会话 ──────────────────────────────

(deftest nested-session-reuses
  (sess/commit {:x 1})
  (let [session-count (atom 0)]
    (with-redefs [sess/session (let [orig sess/session]
                                 (fn []
                                   (swap! session-count inc)
                                   (orig)))]
      (sess/<>
        (sess/<>
          (sess/lets [r [:x]]
                     (is (= 1 (:x r)))))))
    (is (= 1 @session-count) "嵌套 <> 只打开一个会话")))

;; ── Session 直接使用（低层 API） ──────────────────────

(deftest session-returns-session
  (sess/commit {:x 1})
  (let [s (sess/session)]
    (try
      (is (instance? Session s))
      (is (= 1 (:x @s)))
      (finally
        (.close ^AutoCloseable s)))))

(deftest nested-regions-both-declare-same-path
  (let [decode-log  (atom [])
        dispose-log (atom [])]
    (binding [*decode-log* decode-log
              *dispose-log* dispose-log]
      (sess/commit {:doc (->TestDoc :d1 "shared")})
      (sess/<>
        (sess/lets [outer [:doc]]
                   (is (instance? TestDoc (:doc outer)))
                   (sess/lets [inner [:doc]]
                              (is (instance? TestDoc (:doc inner)))
                              (is (identical? (:doc outer) (:doc inner))
                                  "内外层拿到同一个物化对象")))
        ;; inner 退出后 outer 还声明着，:d1 仍物化
        (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
            "inner 退出不虚拟化，outer 仍持有")
        (sess/lets [r [:doc]]
                   (is (instance? TestDoc (:doc r)))))
      ;; 所有 region 退出后 warm 窗口内仍物化
      (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1)))
      (is (= [:d1] @decode-log) "只 decode 一次")
      (is (empty? @dispose-log) "dispose 未触发"))))

(deftest nested-regions-both-declare-same-path
  (let [decode-log (atom [])]
    (binding [*decode-log* decode-log]
      (sess/commit {:doc (->TestDoc :d1 "shared")})
      (sess/<>
        (sess/lets [outer [:doc]]
                   (is (instance? TestDoc (:doc outer)))
                   (sess/lets [inner [:doc]]
                              (is (instance? TestDoc (:doc inner)))
                              (is (identical? (:doc outer) (:doc inner))
                                  "内外层拿到同一个物化对象"))
                   ;; ← 在 outer 作用域内，inner 已关闭
                   (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
                       "inner 退出不虚拟化，outer 仍持有")))
      (is (= [:d1] @decode-log) "只 decode 一次"))))

(deftest nested-regions-both-declare-virtualize-after-outer-exit
  (sess/set-warm-ms! 0)
  (let [decode-log (atom [])]
    (binding [*decode-log* decode-log]
      (sess/commit {:doc (->TestDoc :d1 "shared")})
      (sess/<>
        (sess/lets [outer [:doc]]
                   (sess/lets [inner [:doc]]
                              (is (instance? TestDoc (:doc inner))))
                   ;; ← 在 outer 作用域内，inner 已关闭
                   (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
                       "inner 退出后 outer 仍持物化状态")))
      ;; outer 已关闭，warm-ms=0 立即虚拟化
      (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
          "outer 退出后虚拟化")
      (is (= [:d1] @decode-log) "全程只 decode 一次"))))