(ns top.kzre.krro.core.session
  "从旧的单一原子 map 管无资源数据，迁移到
   有限历史、身份去重的中心存储会话。

   资源按身份 (identity) 管理；区域只影响物化策略。
   ResourceProxy 是显式 deftype 容器，用 instance? 判断，不用 keyword 标记。
   ResourceEntry 是 defrecord 显式声明。

   资源四类（按 encode-fn / dispose-fn 有无）：
     物化+持有句柄     (无 encode-fn, 有 dispose-fn) → 不包装，登记 resources
     虚拟化+持有句柄   (有 encode-fn, 有 dispose-fn) → 包装 proxy；句柄生命周期
                                                     由 encode-fn 释放、decode-fn 获取
     物化+不持有句柄   (无 encode-fn, 无 dispose-fn) → 不包装，不登记
     虚拟化+不持有句柄 (有 encode-fn, 无 dispose-fn) → 包装 proxy

   物化对象按 identity 全局共享（obj-cache: identity → obj）：
   Version.resources 只存虚拟形态元信息（identity → {:kw :proxy}），
   创建后只读，不需要锁。同一 identity 跨 Version 只有一个物化对象。

   句柄生命周期约定：
     物化 → 虚拟化：encode-fn 负责释放/转移句柄，产出虚拟 payload
     虚拟化 → 物化：decode-fn 负责从 payload 获取句柄，产出物化对象
     Version 不可达：dispose-fn 负责释放，接收
                     {:identity id :bean obj :virtual payload}

   pin! 是引用计数式保护：pin 期间（count > 0）资源不会被虚拟化。
   唯一的公开物化入口——裸物化不提供。

   防抖：
     region 退出后资源不立即虚拟化，等 warm-ms 后再检查；窗口内若资源
     被新的 region 声明，取消挂起的虚拟化。warm-ms=0 表示立即虚拟化。

   公开 DSL：
     (<>)                     打开会话，退出自动关闭；嵌套时复用外层会话
     (lets [r path ...] ...)  声明一个或多个观察区域；绑定符号自动 deref，
                              拿到的是物化视图（不需要 @r）。每个绑定对应一个 path。
     (set-warm-ms! n)         配置防抖窗口毫秒数

   会话是同步的：不要在 body 结束后持有 Session/Region 做异步访问——
   拿新会话重新读取。"
  (:require
    [clojure.walk :as walk])
  (:import
    (top.kzre.krro.core Identity)
    (clojure.lang IDeref)
    (java.lang AutoCloseable)
    (java.util Collections IdentityHashMap Map$Entry Set)
    (java.util.concurrent ConcurrentHashMap Executors ThreadFactory
                          ScheduledExecutorService ScheduledFuture TimeUnit)
    (java.util.concurrent.atomic AtomicLong)
    (java.util.function Function)))

;; ── ResourceProxy：显式容器 ──────────────────────────

(deftype ResourceProxy
  [resource-type identity payload])

(defn- proxy? [x] (instance? ResourceProxy x))
(defn- proxy-type [^ResourceProxy x] (.-resource-type x))
(defn- proxy-identity [^ResourceProxy x] (.-identity x))
(defn- proxy-payload [^ResourceProxy x] (.-payload x))

;; ── 身份 ──────────────────────────────────────────────

(defn- obj-identity
  [obj]
  (cond
    (proxy? obj)              (proxy-identity obj)
    (instance? Identity obj)  (.identity ^Identity obj)
    :else                     obj))

;; ── 记录类型 ──────────────────────────────────────────

(defrecord ResourceEntry
  [kw      ;; resource-type keyword
   proxy]) ;; ResourceProxy；nil 表示无 encode-fn（不可虚拟化）

(defrecord Version
  [data
   ^IdentityHashMap resources   ;; identity → ResourceEntry（只读）
   ^:boolean snapshot?])

(defrecord Resource
  [pred class dispose-fn encode-fn decode-fn])

;; ── 全局状态 ──────────────────────────────────────────

(def ^:private resource-registry (atom {}))
(def ^:private active-regions (atom {}))   ;; region-id → observed-ids (Set)
(def ^:private pin-counts (atom {}))       ;; identity → refcount

;; ── 资源注册 ──────────────────────────────────────────

(defn reg-resource
  "注册资源类型。opts 支持：
     :pred        (fn [obj] -> boolean?)
     :class       Class（instance? 检查）
     :encode-fn   (fn [obj] -> payload)      物化→虚拟，可释放/转移句柄
     :decode-fn   (fn [payload] -> obj)      虚拟→物化，可获取句柄
     :dispose-fn  (fn [{:keys [identity bean virtual]}] -> any)
                     Version 不可达时释放。
                     :bean    当前物化对象，虚拟态为 nil
                     :virtual proxy 的 payload，无 encode-fn 时为 nil"
  [kw opts]
  (swap! resource-registry assoc kw (map->Resource opts)))

(defn resource-type
  "获取 obj 的资源类型, 如果不是已注册资源，返回 nil。"
  [obj]
  (loop [rs (seq @resource-registry)]
    (when rs
      (let [[kw {:keys [class pred]}] (first rs)]
        (if (or (and (some? class) (instance? class obj))
                (and pred (pred obj)))
          kw
          (recur (next rs)))))))

;; ── 编解码原语 ────────────────────────────────────────

(defn- decode-proxy [^ResourceProxy proxy]
  (let [kw        (proxy-type proxy)
        decode-fn (:decode-fn (get @resource-registry kw))]
    (if decode-fn (decode-fn (proxy-payload proxy)) proxy)))

;; ── 剪枝式 walk ──────────────────────────────────────

(defn- walk-resources
  [handler data]
  (cond
    (proxy? data)
    data

    :else
    (if-let [kw (resource-type data)]
      (handler kw data)
      (cond
        (map? data)    (into (empty data)
                             (map (fn [[k v]] [k (walk-resources handler v)]))
                             data)
        (vector? data) (mapv #(walk-resources handler %) data)
        (set? data)    (into #{} (map #(walk-resources handler %)) data)
        (seq? data)    (doall (map #(walk-resources handler %) data))
        :else          data))))

;; ── 版本构造 ──────────────────────────────────────────

(defn- version [data snapshot?]
  (let [resources (IdentityHashMap.)]
    (let [transformed
          (walk-resources
            (fn [kw x]
              (let [id        (obj-identity x)
                    reg       (get @resource-registry kw)
                    encode-fn (:encode-fn reg)
                    dispose?  (some? (:dispose-fn reg))]
                (if encode-fn
                  (let [payload (encode-fn x)
                        proxy   (->ResourceProxy kw id payload)]
                    (.put resources id (->ResourceEntry kw proxy))
                    proxy)
                  (do
                    (when dispose?
                      (.put resources id (->ResourceEntry kw nil)))
                    x))))
            data)]
      (->Version transformed resources snapshot?))))

;; ── 物化缓存（按 identity 全局共享） ──────────────────
;;
;; 同一 identity 跨 Version 只有一个物化对象。
;; ConcurrentHashMap 保证 computeIfAbsent 只 decode 一次。

(def ^:private obj-cache (ConcurrentHashMap.))

(defn- compute-if-absent [^ConcurrentHashMap m k f]
  (.computeIfAbsent m k
                    (reify Function
                      (apply [_ _] (f)))))

(defn- materialize-resource!
  "确保 id 物化，返回 obj。version 不含该 id 时返回 nil。"
  [version id]
  (when-let [entry (some-> ^IdentityHashMap (.-resources ^Version version) (.get id))]
    (or (.get obj-cache id)
        (when-let [proxy (:proxy entry)]
          (compute-if-absent obj-cache id #(decode-proxy proxy))))))

(defn- try-virtualize!
  "尝试虚拟化。可虚拟化（有 proxy）且当前物化的资源都可虚拟化。
   虚拟化从全局 obj-cache 移除——同一 identity 跨 version 共享。"
  [version id]
  (when-let [entry (some-> ^IdentityHashMap (.-resources ^Version version) (.get id))]
    (when (:proxy entry)
      (let [obj (.get obj-cache id)]
        (when (and obj (.remove obj-cache id obj))
          true)))))

;; ── 历史 ──────────────────────────────────────────────

(def ^:private history*
  (atom {:current 0 :versions [(version {} true)]}))

(def ^:private max-history-count* (atom 100))

(defn set-max-history-count! [n]
  {:pre [(integer? n)]}
  (reset! max-history-count* n))

(defn max-history-count [] @max-history-count*)

(defn ^:private undo* [{:keys [current] :as h}]
  (assoc h :current (max (dec current) 0)))

(defn undo! [] (swap! history* undo*))

(defn- redo* [{:keys [current versions] :as h}]
  (assoc h :current (min (inc current) (max 0 (dec (count versions))))))

(defn redo! [] (swap! history* redo*))

;; ── 防抖调度 ──────────────────────────────────────────

(def ^:private warm-ms* (atom 5000))

(defn set-warm-ms!
  "设置虚拟化防抖窗口（毫秒）。region 退出后，资源在窗口期内不被虚拟化；
   窗口内若被新 region 声明则取消挂起的虚拟化。0 表示立即虚拟化。"
  [n]
  {:pre [(integer? n) (>= n 0)]}
  (reset! warm-ms* n))

(defn warm-ms [] @warm-ms*)

(def ^:private scheduler
  (delay
    (Executors/newSingleThreadScheduledExecutor
      (reify ThreadFactory
        (newThread [_ r]
          (doto (Thread. ^Runnable r "session-warm-virtualize")
            (.setDaemon true)))))))

(def ^:private pending-virtualize
  "id → ScheduledFuture。全局索引；资源 id 应全局唯一（Identity 接口保证）。"
  (atom {}))

(defn- id-still-referenced? [id]
  (or (contains? @pin-counts id)
      (some (fn [[_ ^Set ids]] (.contains ids id)) @active-regions)))

(defn- cancel-pending-virtualize! [id]
  (when-let [^ScheduledFuture f (get @pending-virtualize id)]
    (.cancel f false)
    (swap! pending-virtualize dissoc id)))

(defn- schedule-virtualize!
  [version id delay-ms]
  (cancel-pending-virtualize! id)
  (let [f (.schedule
            ^ScheduledExecutorService @scheduler
            ^Runnable (fn []
                        (when-not (id-still-referenced? id)
                          (try-virtualize! version id)))
            (long delay-ms)
            TimeUnit/MILLISECONDS)]
    (swap! pending-virtualize assoc id f)))

;; ── 会话 ──────────────────────────────────────────────

(def ^:private session-registry (atom {}))
(def ^:private next-id* (AtomicLong. 0))
(defn- next-id [] (.getAndIncrement ^AtomicLong next-id*))

(def ^:private dispose-lock (Object.))

(defn- identity-set ^Set [] (Collections/newSetFromMap (IdentityHashMap.)))

(defn- collect-ids ^Set [versions]
  (let [s (identity-set)]
    (doseq [v versions
            :let [rs ^IdentityHashMap (:resources v)]]
      (doseq [^Map$Entry e (.entrySet rs)]
        (.add s (.getKey e))))
    s))

(defn- version-held? [version]
  (or (some #(identical? version (:version %)) (vals @session-registry))
      (some #(identical? version %) (:versions @history*))))

(defn- dispose-version! [version other-versions]
  (let [registry  @resource-registry
        other-ids (collect-ids other-versions)]
    (doseq [^Map$Entry e (.entrySet ^IdentityHashMap (:resources version))]
      (let [id    (.getKey e)
            entry ^ResourceEntry (.getValue e)
            kw    (:kw entry)
            proxy (:proxy entry)]
        (when-not (.contains other-ids id)
          (let [obj     (.get obj-cache id)
                payload (when proxy (proxy-payload proxy))]
            (.remove obj-cache id)
            (when-let [f (:dispose-fn (get registry kw))]
              (try
                (f {:identity id
                    :bean     obj
                    :virtual  payload})
                (catch Throwable t
                  (binding [*out* *err*]
                    (println "[session] dispose resource failed:"
                             kw "-" (.getMessage t))))))))))))

(defn- dispose-version [version]
  (try
    (let [[release? other-versions]
          (locking dispose-lock
            (if (version-held? version)
              [false nil]
              (do
                (swap! history* update :versions
                       (fn [vs] (vec (remove #(identical? version %) vs))))
                [true (concat (:versions @history*)
                              (map :version (vals @session-registry)))])))]
      (when release?
        (dispose-version! version other-versions)))
    (catch Throwable t
      (binding [*out* *err*]
        (println "[session] dispose-version failed:" (.getMessage t))))))

;; ── Session ───────────────────────────────────────────

(defrecord Session
  [session-id version]
  IDeref
  (deref [_]
    (let [data (:data version)]
      (walk/postwalk
        (fn [x]
          (if (proxy? x)
            (or (materialize-resource! version (proxy-identity x)) x)
            x))
        data)))
  AutoCloseable
  (close [_]
    (let [removed? (locking dispose-lock
                     (when (contains? @session-registry session-id)
                       (swap! session-registry dissoc session-id)
                       true))]
      (when removed?
        (dispose-version version)))))

(defn session
  "对当前版本开启资源会话，返回 Session。用户应使用 (<>) DSL。"
  []
  (locking dispose-lock
    (let [v       (nth (:versions @history*) (:current @history*))
          sid     (next-id)
          session (->Session sid v)]
      (swap! session-registry assoc sid session)
      session)))

;; ── 区域租约 ──────────────────────────────────────────

(defn- collect-ids-at-paths [data paths]
  (let [ids (identity-set)]
    (doseq [path paths]
      (let [sub (get-in data path)]
        (walk/postwalk
          (fn [x]
            (when (proxy? x)
              (.add ids (proxy-identity x)))
            x)
          sub)))
    ids))

(defrecord Region
  [region-id session paths observed-ids]
  IDeref
  (deref [_]
    (let [version (:version session)
          data    (:data version)]
      (walk/postwalk
        (fn [x]
          (if (proxy? x)
            (let [id (proxy-identity x)]
              (if (contains? observed-ids id)
                ;; 本 region 声明：物化（cache-first，miss 则 decode）
                (or (materialize-resource! version id) x)
                ;; 未声明：只查 cache，命中返回 obj，miss 保持 proxy
                (or (.get ^ConcurrentHashMap obj-cache id) x)))
            x))
        data)))
  AutoCloseable
  (close [_]
    (let [removed? (locking dispose-lock
                     (when (contains? @active-regions region-id)
                       (swap! active-regions dissoc region-id)
                       true))]
      (when removed?
        (let [version  (:version session)
              delay-ms (warm-ms)]
          (doseq [id observed-ids]
            (when-not (id-still-referenced? id)
              (if (pos? delay-ms)
                (schedule-virtualize! version id delay-ms)
                (try-virtualize! version id)))))))))

(defn region*
  "内部函数，供 lets 宏使用。paths 是路径列表（每个路径是一个 vector）。"
  [session paths]
  (let [version (:version session)
        data    (:data version)
        ids     (collect-ids-at-paths data paths)
        rid     (next-id)]
    (swap! active-regions assoc rid ids)
    (doseq [id ids]
      (cancel-pending-virtualize! id)
      (materialize-resource! version id))
    (->Region rid session paths ids)))

;; ── 物化 / pin ────────────────────────────────────────

(defn pin!
  "物化资源并 pin。pin 期间（引用计数 > 0）该资源不会被虚拟化，
   直到对应次数的 unpin! 调用。返回 id。
   这是唯一的公开物化入口——物化必须伴随保护，不提供裸物化。"
  [session id]
  (swap! pin-counts update id (fnil inc 0))
  (materialize-resource! (:version session) id)
  id)

(defn unpin!
  "减少 pin 计数。归零后解除保护。"
  [id]
  (swap! pin-counts
         (fn [m]
           (if-let [c (get m id)]
             (if (> c 1) (assoc m id (dec c)) (dissoc m id))
             m)))
  nil)

;; ── 动态变量 + 宏 API ─────────────────────────────────

(def ^:dynamic *session* nil)

(defmacro <>
  "打开会话，退出自动关闭。嵌套时复用外层会话，不重复打开。
   body 内通过 (lets ...) 声明观察区域并读取数据。"
  [& body]
  (let [s (gensym "session__")]
    `(if *session*
       (do ~@body)
       (with-open [~s (session)]
         (binding [*session* ~s]
           ~@body)))))

(defmacro lets
  "在 *session* 上声明一个或多个观察区域。
   绑定形式： (lets [r1 path1 r2 path2] body...)
   每个绑定右侧是一个 path（如 [:layers 0]）。
   符号自动 deref——拿到的是物化视图，不需要 @r。
   多个绑定串行嵌套：内层在外层作用域内进入/退出。
   region 退出时安排延迟虚拟化（受 warm-ms 控制）。"
  [bindings & body]
  (if (empty? bindings)
    `(do ~@body)
    (let [pairs (partition 2 bindings)
          form  (reduce
                  (fn [inner [sym path]]
                    (let [reg-sym (gensym "region__")]
                      `(let [~reg-sym (region* *session* [~path])]
                         (try
                           (let [~sym @~reg-sym]
                             ~inner)
                           (finally
                             (.close ~reg-sym))))))
                  `(do ~@body)
                  (reverse pairs))]
      form)))

;; ── commit ────────────────────────────────────────────

(defn commit
  "提交新版本。
   - snapshot? true 表示临时快照，下次提交时丢弃并释放
   - 截断 redo 分支；当前是 snapshot 则先丢弃
   - 超出 max-history-count 从最旧裁剪
   - 被丢弃版本锁外 dispose"
  ([data] (commit data {}))
  ([data {:keys [snapshot?] :or {snapshot? false}}]
   (let [new-version (version data snapshot?)
         dropped (locking dispose-lock
                   (let [{:keys [current versions]} @history*
                         kept (subvec versions 0 (inc current))
                         kept (if (:snapshot? (peek kept)) (pop kept) kept)
                         all  (conj kept new-version)
                         max-c (max 1 (max-history-count))
                         [dropped remaining]
                         (if (> (count all) max-c)
                           (split-at (- (count all) max-c) all)
                           [[] all])
                         new-versions (vec remaining)]
                     (swap! history* assoc
                            :versions new-versions
                            :current  (dec (count new-versions)))
                     (vec dropped)))]
     (doseq [v dropped]
       (dispose-version v))
     new-version)))