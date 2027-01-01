(ns top.kzre.krro.session-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [top.kzre.krro.core.session :as sess])
  (:import
    (top.kzre.krro.core Identity)
    (top.kzre.krro.core.session ResourceProxy Session)
    (java.lang AutoCloseable)
    (java.util.concurrent ConcurrentHashMap Future)))

;; ── 测试资源类型 ──────────────────────────────────────

(defrecord TestDoc [id content]
  Identity
  (identity [_] id))

;; ── 观察记录器（全局 atom，跨线程可见） ────────────────

(def ^:private encode-log (atom []))
(def ^:private decode-log (atom []))
(def ^:private dispose-log (atom []))

(defn- reset-logs! []
  (reset! encode-log [])
  (reset! decode-log [])
  (reset! dispose-log []))

;; ── 资源注册 ──────────────────────────────────────────

(defn- reg-test-resources! []
  (sess/reg-resource ::doc
                     {:class TestDoc
                      :encode-fn  (fn [doc]
                                    (swap! encode-log conj (:id doc))
                                    {:id (:id doc) :content (:content doc)})
                      :decode-fn  (fn [payload]
                                    (swap! decode-log conj (:id payload))
                                    (->TestDoc (:id payload) (:content payload)))
                      :dispose-fn (fn [{:keys [identity]}]
                                    (swap! dispose-log conj identity))}))

;; ── 全局状态重置 ──────────────────────────────────────

(defn- reset-session-state! []
  (doseq [[_ f] @@#'sess/pending-virtualize]
    (when (instance? Future f)
      (.cancel ^Future f false)))
  (reset! @#'sess/pending-virtualize {})
  (let [init-version (@#'sess/version {} true)]
    (reset! @#'sess/history* {:current 0 :versions [init-version]}))
  (.clear ^ConcurrentHashMap @#'sess/obj-cache)
  (.clear ^ConcurrentHashMap @#'sess/payload-cache)
  (reset! @#'sess/active-regions {})
  (reset! @#'sess/pin-counts {})
  (reset! @#'sess/session-registry {})
  (reset-logs!))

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

;; ── 基础读写 ──────────────────────────────────────────

(deftest basic-commit-and-read
  (sess/commit {:x 1 :y "hello"})
  (sess/<>
    (sess/lets [r [:x]]
               (is (= 1 (:x r)))
               (is (= "hello" (:y r))))))

;; ── 热数据进入 ────────────────────────────────────────

(deftest hot-data-enters-materialized
  (sess/commit {:doc (->TestDoc :d1 "hot")})
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "热数据 commit 后 obj 进 cache")
  (is (nil? (.get ^ConcurrentHashMap @#'sess/payload-cache :d1))
      "热数据 commit 后 payload 未生成")
  (is (empty? @encode-log) "commit 不调 encode-fn")
  (is (empty? @decode-log) "commit 不调 decode-fn"))

(deftest hot-data-not-immediately-virtualized
  (sess/set-warm-ms! 60000)
  (sess/commit {:doc (->TestDoc :d1 "hot")})
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "commit 后立即检查：仍物化"))

(deftest hot-data-virtualized-after-warm-window
  (sess/set-warm-ms! 50)
  (sess/commit {:doc (->TestDoc :d1 "hot")})
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "commit 后立即：物化")
  (Thread/sleep 300)
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "warm 到期后：obj 从 cache 移除")
  (is (some? (.get ^ConcurrentHashMap @#'sess/payload-cache :d1))
      "payload 进 cache")
  (is (= [:d1] @encode-log) "encode-fn 调用一次"))

;; ── 冷数据进入 ────────────────────────────────────────

(deftest cold-data-proxy-entry
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "cold"})})
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "冷数据 commit 后：obj 不在 cache")
  (is (some? (.get ^ConcurrentHashMap @#'sess/payload-cache :d1))
      "payload 进 cache")
  (is (empty? @encode-log) "冷数据 commit 不调 encode-fn")
  (is (empty? @decode-log) "冷数据 commit 不调 decode-fn"))

(deftest cold-data-no-access-never-decoded
  (sess/set-warm-ms! 50)
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "cold"})})
  (Thread/sleep 300)
  (is (empty? @decode-log)
      "冷数据不访问：始终不 decode"))

(deftest cold-data-decode-on-access
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "cold"})})
  (sess/<>
    (sess/lets [r [:doc]]
               (let [d (:doc r)]
                 (is (instance? TestDoc d))
                 (is (= "cold" (:content d))))))
  (is (= [:d1] @decode-log) "首次访问 decode 一次"))

(deftest cold-data-decoded-once-across-regions
  (sess/set-warm-ms! 100)
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "cold"})})
  (sess/<>
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r)))))
  (Thread/sleep 20)
  (sess/<>
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r)))))
  (is (= 1 (count @decode-log))
      "warm 窗口内第二次访问命中 cache"))

;; ── 区域租约 ──────────────────────────────────────────

(deftest region-materializes-only-declared-paths-cold
  (sess/commit {:a (sess/proxy ::doc :d1 {:id :d1 :content "a"})
                :b (sess/proxy ::doc :d2 {:id :d2 :content "b"})})
  (sess/<>
    (sess/lets [r [:a]]
               (is (instance? TestDoc (:a r)) "声明路径被物化")
               (is (instance? ResourceProxy (:b r)) "未声明路径保持 proxy"))))

(deftest region-hot-data-shared-with-undeclared-paths
  (sess/commit {:a (->TestDoc :d1 "a")
                :b (->TestDoc :d2 "b")})
  (sess/<>
    (sess/lets [r [:a]]
               (is (instance? TestDoc (:a r)) "声明路径物化")
               (is (instance? TestDoc (:b r))
                   "未声明路径：热数据已物化，查 cache 命中返回 obj"))))

(deftest multiple-region-bindings
  (sess/commit {:a (sess/proxy ::doc :d1 {:id :d1 :content "a"})
                :b (sess/proxy ::doc :d2 {:id :d2 :content "b"})})
  (sess/<>
    (sess/lets [ra [:a] rb [:b]]
               (is (instance? TestDoc (:a ra)))
               (is (instance? TestDoc (:b rb))))))

(deftest nested-regions-share-materialized
  (sess/commit {:a (sess/proxy ::doc :d1 {:id :d1 :content "a"})
                :b (sess/proxy ::doc :d2 {:id :d2 :content "b"})})
  (sess/<>
    (sess/lets [outer [:a]]
               (is (instance? TestDoc (:a outer)))
               (sess/lets [inner [:b]]
                          (is (instance? TestDoc (:a inner)) "内层能看到外层已物化的资源")
                          (is (instance? TestDoc (:b inner)))))))

(deftest nested-regions-both-declare-same-path
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "shared"})})
  (sess/<>
    (sess/lets [outer [:doc]]
               (is (instance? TestDoc (:doc outer)))
               (sess/lets [inner [:doc]]
                          (is (instance? TestDoc (:doc inner)))
                          (is (identical? (:doc outer) (:doc inner))
                              "内外层拿到同一个物化对象"))
               (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
                   "inner 退出不虚拟化，outer 仍持有")))
  (is (= [:d1] @decode-log) "只 decode 一次"))

(deftest nested-regions-both-declare-virtualize-after-outer-exit
  (sess/set-warm-ms! 0)
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "shared"})})
  (sess/<>
    (sess/lets [outer [:doc]]
               (sess/lets [inner [:doc]]
                          (is (instance? TestDoc (:doc inner))))
               (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
                   "inner 退出后 outer 仍持物化状态")))
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "outer 退出后虚拟化")
  (is (= [:d1] @decode-log) "全程只 decode 一次"))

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
  (sess/set-max-history-count! 2)
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "a"})})
  (sess/commit {:doc (sess/proxy ::doc :d2 {:id :d2 :content "b"})})
  (sess/commit {:doc (sess/proxy ::doc :d3 {:id :d3 :content "c"})})
  (is (= [:d1] @dispose-log) "超出上限的版本被 dispose"))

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

;; ── pin 保护与 unpin 重新调度 ─────────────────────────

(deftest pin-protects-from-warm-virtualize
  (sess/set-warm-ms! 100)
  (sess/commit {:doc (->TestDoc :d1 "hot")})
  (sess/<>
    (sess/pin! sess/*session* :d1))
  (Thread/sleep 300)
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "pin 期间即使 warm 到期也不虚拟化")
  (is (empty? @encode-log) "encode-fn 未被调用"))

(deftest unpin-reschedules-virtualize
  (sess/set-warm-ms! 100)
  (sess/commit {:doc (->TestDoc :d1 "hot")})
  (sess/<>
    (sess/pin! sess/*session* :d1))
  (Thread/sleep 300)
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "pin 期间保持物化")
  (sess/unpin! :d1)
  (Thread/sleep 300)
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "unpin 后 warm 到期：虚拟化")
  (is (= [:d1] @encode-log) "encode-fn 调用一次"))

(deftest pin-refcount
  (sess/set-warm-ms! 100)
  (sess/commit {:doc (->TestDoc :d1 "hot")})
  (sess/<>
    (sess/pin! sess/*session* :d1)
    (sess/pin! sess/*session* :d1))
  (sess/unpin! :d1)
  (Thread/sleep 300)
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "计数未归零：不虚拟化")
  (sess/unpin! :d1)
  (Thread/sleep 300)
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "计数归零：虚拟化"))

;; ── 跨 version identity 共享 ──────────────────────────

(deftest hot-data-shared-by-identity
  (let [doc (->TestDoc :d1 "shared")]
    (sess/commit {:doc doc})
    (sess/commit {:doc doc})
    (sess/<>
      (sess/lets [r [:doc]]
                 (is (instance? TestDoc (:doc r))))
      (sess/lets [r [:doc]]
                 (is (instance? TestDoc (:doc r)))))
    (is (empty? @decode-log) "热数据：cache 命中，不 decode")
    (is (empty? @encode-log) "warm 窗口内不 encode")))

(deftest cold-data-payload-shared-by-identity
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "v1"})})
  (sess/commit {:doc (sess/proxy ::doc :d1 {:id :d1 :content "v2"})})
  (sess/<>
    (sess/lets [r [:doc]]
               (is (= "v2" (:content (:doc r))))))
  (is (= [:d1] @decode-log) "跨 version 同 identity 只 decode 一次"))

;; ── warm-ms 行为 ──────────────────────────────────────

(deftest warm-ms-debounce-hot
  (sess/set-warm-ms! 50)
  (sess/commit {:doc (->TestDoc :d1 "a")})
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "commit 后 50ms 内不虚拟化")
  (Thread/sleep 300)
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "warm 窗口到期后虚拟化")
  (is (some? (.get ^ConcurrentHashMap @#'sess/payload-cache :d1))))

(deftest warm-ms-reset-by-region
  (sess/set-warm-ms! 100)
  (sess/commit {:doc (->TestDoc :d1 "a")})
  (Thread/sleep 50)
  (sess/<>
    (sess/lets [r [:doc]]
               (is (instance? TestDoc (:doc r)))))
  (Thread/sleep 50)
  (is (some? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "region 退出后 50ms 内仍物化")
  (Thread/sleep 200)
  (is (nil? (.get ^ConcurrentHashMap @#'sess/obj-cache :d1))
      "region 退出后的 warm 窗口到期才虚拟化")
  (is (= [:d1] @encode-log) "encode-fn 只调一次"))

;; ── 嵌套 <> ───────────────────────────────────────────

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

;; ── 低层 API ──────────────────────────────────────────

(deftest session-returns-session
  (sess/commit {:x 1})
  (let [s (sess/session)]
    (try
      (is (instance? Session s))
      (is (= 1 (:x @s)))
      (finally
        (.close ^AutoCloseable s)))))