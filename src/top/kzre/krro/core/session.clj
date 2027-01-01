(ns top.kzre.krro.core.session
  "从旧的单一原子 map 管无资源数据，迁移到
   有限历史、身份去重的中心存储会话。

   资源按身份 (identity) 管理；区域只影响物化策略。
   ResourceProxy 是显式 deftype 容器，用 instance? 判断，不用 keyword 标记。
   ResourceEntry 是 defrecord 显式声明。

   两种数据进入形式：
     热数据 — 物化对象 → commit 时包装 proxy（payload=nil），obj 进 obj-cache，
             进入 warm 窗口；首次虚拟化时才调 encode-fn
     冷数据 — ResourceProxy（含 payload）→ commit 时直接登记，
             payload 进 payload-cache；不 decode，等 region 声明

   物化对象和 payload 按 identity 全局共享：
     obj-cache:     identity → obj       (物化态)
     payload-cache: identity → payload   (虚拟态)
   Version.resources 只存 identity → ResourceEntry（proxy 可含首次引入的 payload）。

   句柄生命周期：
     物化 → 虚拟化：encode-fn 释放/转移句柄，产出 payload
     虚拟化 → 物化：decode-fn 从 payload 获取句柄，产出对象
     Version 不可达：dispose-fn 接收 {:identity id :bean obj :virtual payload}

   pin! 是引用计数式保护。
   commit 后自动调度 warm 虚拟化——热数据在窗口内保持物化，到期后无引用则虚拟化。

   公开 DSL：
     (proxy kw id payload)    构造冷数据代理
     (<> body...)             打开会话；嵌套复用外层
     (lets [r path ...] ...)  声明观察区域；绑定符号自动 deref
     (set-warm-ms! n)         防抖窗口毫秒数"
  (:refer-clojure :exclude [proxy])
  (:require
    [clojure.walk :as walk])
  (:import
    (clojure.lang IDeref)
    (java.lang AutoCloseable)
    (java.util Collections IdentityHashMap Map$Entry Set)
    (java.util.concurrent ConcurrentHashMap Executors ScheduledExecutorService
                          ScheduledFuture ThreadFactory TimeUnit)
    (java.util.concurrent.atomic AtomicLong)
    (top.kzre.krro.core Identity)))

;; ── ResourceProxy：显式容器 ──────────────────────────

(deftype ResourceProxy
  [resource-type identity payload])

(defn- proxy? [x] (instance? ResourceProxy x))
(defn- proxy-type [^ResourceProxy x] (.-resource-type x))
(defn- proxy-identity [^ResourceProxy x] (.-identity x))
(defn- proxy-payload [^ResourceProxy x] (.-payload x))

(defn proxy
  "构造一个虚拟态资源代理。payload 是 encode-fn 的输出（或等价物）。
   用于以冷数据形式引入资源——commit 时不 decode，等 region 声明后物化。
   id 应与 Identity 接口返回的值一致。"
  [kw id payload]
  {:pre [(keyword? kw)]}
  (->ResourceProxy kw id payload))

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
   ^IdentityHashMap resources   ;; identity → ResourceEntry
   ^:boolean snapshot?])

(defrecord Resource
  [pred class dispose-fn encode-fn decode-fn])

;; ── 全局状态 ──────────────────────────────────────────

(def ^:private resource-registry (atom {}))
(def ^:private active-regions (atom {}))   ;; region-id → observed-ids (Set)
(def ^:private pin-counts (atom {}))       ;; identity → refcount

(def ^:private obj-cache (ConcurrentHashMap.))
(def ^:private payload-cache (ConcurrentHashMap.))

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
                     :virtual payload，无 encode-fn 时为 nil"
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

(defn- decode-payload [kw payload]
  (let [decode-fn (:decode-fn (get @resource-registry kw))]
    (when decode-fn (decode-fn payload))))

(defn- encode-obj [kw obj]
  (let [encode-fn (:encode-fn (get @resource-registry kw))]
    (when encode-fn (encode-fn obj))))

;; ── 剪枝式 walk ──────────────────────────────────────

(defn- walk-resources
  "遇到 ResourceProxy → 用 (handler (proxy-type x) x) 处理；
   遇到物化资源 → 用 (handler (resource-type x) x) 处理并停止递归；
   非资源容器递归。"
  [handler data]
  (cond
    (proxy? data)
    (handler (proxy-type data) data)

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
;;
;; 物化对象 + encode-fn → 包装 proxy（payload=nil），obj 进 obj-cache（热数据）
;; ResourceProxy（含 payload）→ 直接登记，payload 进 payload-cache（冷数据）
;; 物化对象 + 无 encode-fn → 保留 obj，有 dispose-fn 则登记

(defn- version [data snapshot?]
  (let [resources (IdentityHashMap.)]
    (let [transformed
          (walk-resources
            (fn [kw x]
              (if (proxy? x)
                ;; 冷数据：已经 proxy，直接登记，不 decode
                (let [id (proxy-identity x)]
                  (when-not (.containsKey resources id)
                    (.put resources id (->ResourceEntry kw x))
                    (when-let [p (proxy-payload x)]
                      (.put payload-cache id p)))
                  x)
                ;; 热数据或不可虚拟化对象
                (let [id        (obj-identity x)
                      reg       (get @resource-registry kw)
                      encode-fn (:encode-fn reg)
                      dispose?  (some? (:dispose-fn reg))]
                  (if encode-fn
                    ;; 热数据：proxy payload=nil（延迟 encode），obj 立即进 cache
                    (let [proxy (->ResourceProxy kw id nil)]
                      (.put resources id (->ResourceEntry kw proxy))
                      (.put obj-cache id x)
                      proxy)
                    ;; 无 encode-fn → 不可虚拟化，保留 obj
                    (do
                      (when dispose?
                        (.put resources id (->ResourceEntry kw nil)))
                      x)))))
            data)]
      (->Version transformed resources snapshot?))))

;; ── 物化/虚拟化原语 ───────────────────────────────────

(defn- materialize-resource!
  "确保 id 物化，返回 obj。version 不含该 id 时返回 nil。
   查找顺序：obj-cache → payload-cache → proxy.payload（冷数据首次引入）"
  [version id]
  (when-let [^ResourceEntry entry (some-> ^IdentityHashMap (.-resources ^Version version) (.get id))]
    (or (.get obj-cache id)
        (let [payload (or (.get payload-cache id)
                          (some-> ^ResourceProxy (:proxy entry) proxy-payload))]
          (when payload
            (let [obj (decode-payload (:kw entry) payload)]
              (when obj
                (.put obj-cache id obj)
                (when-not (.containsKey payload-cache id)
                  (.put payload-cache id payload))
                obj)))))))

(defn- try-virtualize! [version id]
  (when-let [^ResourceEntry entry (some-> ^IdentityHashMap (.-resources ^Version version) (.get id))]
    (when-let [proxy (:proxy entry)]
      (when-let [obj (.get obj-cache id)]
        (let [encode-fn (:encode-fn (get @resource-registry (:kw entry)))]
          (if encode-fn
            (let [payload (encode-fn obj)]
              (.put payload-cache id payload)
              (.remove obj-cache id obj)
              true)
            false))))))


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
  "设置虚拟化防抖窗口（毫秒）。region 退出或 commit 后，资源在窗口期内
   不被虚拟化；窗口内若被新 region 声明则取消挂起的虚拟化。
   0 表示立即虚拟化。"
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

;; ── 手动虚拟化 ────────────────────────────────────────
;; 放在 pin! / unpin! 之后

;; ── 手动虚拟化 ────────────────────────────────────────

(defn virtualize!
  "手动虚拟化指定 id 的资源。绕过 warm-ms 防抖窗口立即执行。
   遵守 pin / active-region 保护——如果资源当前被观察到
   （pin 或 active region 声明），则跳过（不报错）。

   返回 true 表示成功执行了虚拟化；false 表示跳过
   （被保护、已虚拟、无 encode-fn 不可虚拟化、或 id 不存在）。

   根本动机：下沉已存在的热数据。
     proxy 入口只能「从外部引入新冷数据」——要求用户已有 payload
     并走一次 commit。但用户在 session 下产生的数据通常是物化的
     （正在编辑、刚构建、刚从网络拉取），提交后就是热数据。
     如果它们是冷的（如写盘后、从服务器拉到的快照、外部导入的
     数据集），用户不该被迫伪造 proxy 重新进入。

     virtualize! 让用户在当前状态里直接把某个 id 下沉：
       - 不产生新版本（不污染历史）
       - 不需要用户构造 payload（encode-fn 内部处理）
       - 不要求 id 在某个特定 version（遍历 history 找 kw）

   单向 API：没有对称的物化 API。物化只有一个规则——被观察到
   就物化（region 声明或 pin! 保护）。虚拟化是主动判断（冷数据），
   物化是被动响应（声明观察）。

   典型用法：写盘后释放。
     (let [doc (edit r)]
       (write-to-disk! doc)
       (sess/commit {:doc doc})
       (sess/virtualize! (:id doc)))
     encode-fn 可以复用已写盘的状态——比如检测到文件已存在就跳过
     重复写盘，只释放句柄。这要求 encode-fn 幂等（可重复调用）。

   注意：region 内调用会跳过（资源仍被观察）。
     如需在 region 内下沉，先关闭 region 或调 unpin! 解除保护。"
  [id]
  (cond
    (id-still-referenced? id)
    false

    :else
    (if-let [obj (.get ^ConcurrentHashMap obj-cache id)]
      (let [kw (or (some (fn [v]
                           (when-let [e (.get ^IdentityHashMap (.-resources ^Version v) id)]
                             (:kw e)))
                         (:versions @history*))
                   (resource-type obj))]
        (if-let [encode-fn (when kw (:encode-fn (get @resource-registry kw)))]
          (let [payload (encode-fn obj)]
            (.put ^ConcurrentHashMap payload-cache id payload)
            (.remove ^ConcurrentHashMap obj-cache id obj)
            true)
          false))
      false)))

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

(defn- schedule-initial-warm!
  "commit 后对已物化的资源调度 initial warm 虚拟化。
   已被 region 引用或已 pin 的跳过（schedule-virtualize! 的检查会兜底）。"
  [version]
  (let [delay-ms (warm-ms)
        ids      (let [s (Collections/newSetFromMap (IdentityHashMap.))]
                   (doseq [^Map$Entry e (.entrySet ^IdentityHashMap (.-resources version))]
                     (.add s (.getKey e)))
                   s)]
    (doseq [id ids]
      (when (.get obj-cache id)         ;; 只调度已物化的
        (if (pos? delay-ms)
          (schedule-virtualize! version id delay-ms)
          (when-not (id-still-referenced? id)
            (try-virtualize! version id)))))))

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
                payload (or (.get payload-cache id)
                            (some-> ^ResourceProxy proxy proxy-payload))]
            (.remove obj-cache id)
            (.remove payload-cache id)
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
                (or (materialize-resource! version id) x)
                (or (.get obj-cache id) x)))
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

(defn region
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

(defn- find-version-for-id [id]
  (some (fn [v]
          (when (.containsKey ^IdentityHashMap (.-resources ^Version v) id)
            v))
        (:versions @history*)))

(defn unpin! [id]
  (swap! pin-counts
         (fn [m]
           (if-let [c (get m id)]
             (if (> c 1) (assoc m id (dec c)) (dissoc m id))
             m)))
  ;; 归零后：若仍物化、无 region 引用，重新调度 warm 虚拟化
  (when (and (not (contains? @pin-counts id))
             (not (some (fn [[_ ^Set ids]] (.contains ids id)) @active-regions))
             (.get obj-cache id))
    (when-let [v (find-version-for-id id)]
      (let [delay-ms (warm-ms)]
        (if (pos? delay-ms)
          (schedule-virtualize! v id delay-ms)
          (try-virtualize! v id)))))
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
                      `(let [~reg-sym (region *session* [~path])]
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
   - 被丢弃版本锁外 dispose
   - 提交后对物化资源调度 initial warm 虚拟化"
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
     (schedule-initial-warm! new-version)
     new-version)))