(ns top.kzre.krro.core.reframe.impl
  "基于 DBSession 的多实例事件流框架，对齐 re-frame API 风格。

   ## 与 top.kzre.krro.core.reframe.reframe 的关系

   旧 ns 是 ^:deprecated 的两级隔离（app-id + record-id）实现，用 getter /
   setter 读写状态，本轮**完全不改动它**，两个 ns 并存以保证兼容。本 ns 是
   迁移目标：状态源换成 DBSession，隔离层级收成一级 dbid。

   使用约定：同一个 dbid 不要同时被两个 ns 管理，因为状态源不同（一个是
   DBSession 内存态，一个是外部 getter / setter）。

   ## 一级隔离

   dbid 即 Keyword、DBSpec.id、Databases/createSession 的入参，三者同一。
   所有注册表从 app-id → record-id → ... 收成 dbid → ...；事件向量第一元素
   仍是 event-id，第二元素**不再保留 record-id**，其余全是业务参数。术语
   随之统一：旧 ns 的 record 在本 ns 全部叫 db，**数据关键字一律 :db**
   （coeffects :db / effects :db / :original-db / 输入描述符 :db）。

   ## 观测点

   DBSession 的提交要求携带观测点（base = 本次事件读到的 DBSnapshotPointer），
   因此不再走 getter / setter：每个 dbid 由 reg-db 持有唯一一个 DBSession，
   并配一条 chan 64 + go-loop 的**串行事件流**。串行化是本实例内乐观锁成立
   的前提——从 .state 读观测点到 .commit 之间不会被同实例的其他事件推进；
   外部（其他 Session 实例、存储层重放）造成的冲突走有界重试整事件；
   门面的 get() 不对外暴露，用户拿不到存储层句柄。

   冲突重试重读 .state、重放 handler，副作用只在成功那一次发出，绝不重复发。

   ## 值树边界

   handler、path 拦截器、订阅看到的都是 Clojure 持久化值树（map/vector +
   裸叶子），与旧 ns 完全一致：**DataItem 是对用户不可见的封闭承载**，
   只在 .commit 边界直接调 `DataItem/wrap` 包一次顶层，并把该 dbid 的
   `DataTypeRegistry` 递进去（实例须命中注册集才包成 INSTANCE）——判据
   全是 Java 类型，故实现在封闭值类，不跨 Clojure Var。拆壳只是
   `(if (instance? DataItem v) (.getData ^DataItem v) v)` 一行，直接内联在
   两处读取点，不留函数、不留公开 var。`DataItem/wrap` 只做 O(1) 顶层分派：
   不递归、不重建、不物化 IProxy 叶子；子项的形态判定 / INSTANCE 包装与
   解包 / 合法性校验由 Kotlin 编解码标准在写盘读盘遍历时零开销承担，顶层非法值直接
   抛，不由框架替用户修补。

   ## :co 异步分支：显式拒绝 db 提交，副作用并发执行

   :co 在当前模型下提交数据几乎总是错的：它计算期间默认事件流持续推进，
   算出的 db 基于旧状态，等结果回来时观测点早已过期；即便重投拿新鲜 base，
   提交的仍是旧状态下算出的值，会覆盖中间事件的结果，冲突重试也救不了
   （重试就得重跑整段开销计算）。除非计算期间默认线程几乎不投入事件，
   而那在真实负载下几乎不可能。

   因此**显式拒绝 :co 的 db 提交**：handler 返回的 :db（含裸值形式）
   一律打警告并丢弃，不转发、不提交。:co 只做复杂开销的**副作用计算**，
   产出 fx / dispatch / dispatch-n 等，并**直接在 co 线程执行**——副作用
   并发就是正确语义，与旧 ns 一致；若用户希望串行，由用户自己经
   :dispatch / :dispatch-n 手动转发成事件，框架不管。不把 effects 打包
   成伪事件重投默认流，避免排队、绕路与时序失真。

   ## 异常边界：单个事件失败不拖垮整条流

   事件处理跑在 core.async 的 go 线程里，异常一旦从 go 块逃逸，调度线程池
   往往既不打印也不回传，整个 dbid 的串行流就此静默终止。因此每个事件的
   处理、每条 `:co` 的异步计算都各自包一层 `Throwable` 捕获，统一经
   `report-failure!` 上报（日志门面本身失效时退回 stderr 打印堆栈），
   **绝不把异常再抛回 go 块**；捕获后 go-loop 照常 `recur`，后续事件继续
   处理。`variable/*debug*` 只影响是否额外打印堆栈，不再用于重抛。

   **不为 :co 维护独立 session、不开第二条提交路径**——否则并发提交点
   变多，乐观锁失败率会大大提升。

   底层响应式原语使用 top.kzre.krro.core.util.signal。"
  (:require
    [clojure.core.async :as async :refer [<! chan close! go go-loop]]
    [top.kzre.krro.core.data]
    [top.kzre.krro.core.message :as msg]
    [top.kzre.krro.core.util.signal :as sig]
    [top.kzre.krro.core.variable :as variable])
  (:import [top.kzre.krro.core.data DataItem Databases DBSession
            DBLogMeta DBOptimisticLockException DBStorageCorruptException]
           [top.kzre.krro.core.util Result]))

;; require top.kzre.krro.core.data：Clojure 求值内核在该 ns，Databases
;; 门面只静态取两个 RT Var 并 invoke、不加载 ns；本 ns 的 :require 就是
;; 调用方负责加载的那一处。顶层包装由 DataItem.wrap(registry, data) 提供，
;; registry 在 reg-db 时经 session 自己的 getSpec() 取一次并随 session
;; 存下；拆壳只是内联的一行，都不依赖这个 ns 的 Var，也不碰 DBManager：
;; 门面的 get() 是包内装配入口，用户必须总是通过 Session 操作。

(declare subscribe execute-fx invalidate-db-signal process-event dispatch start-co! report-failure!)

;; ═══════════════════════════════════════
;; 内部状态（一级：dbid → ...）
;; ═══════════════════════════════════════

(def ^:private event-handlers (atom {}))
(def ^:private fx-handlers    (atom {}))
(def ^:private subscriptions  (atom {}))
(def ^:private sessions       (atom {}))
(def ^:private db-listeners   (atom {}))
(def ^:private signal-cache   (atom {}))
(def ^:private db-root-signals (atom {}))

(def ^:private max-commit-retries 3)

;; ═══════════════════════════════════════
;; Signal 适配层
;; ═══════════════════════════════════════

(defn- get-db-root-signal
  "获取或创建 db 根 signal。getter 只读 DBSession 内存态（提交返回即已
   推进），只拆最外一层 DataItem 壳。Signal 未实现 IObj，元信息
   保存在 db-root-signals / signal-cache 的 key 中。"
  [dbid]
  (let [cache-key [dbid :root]
        existing  (get @signal-cache cache-key)]
    (if existing
      existing
      (let [{:keys [session]} (get @sessions dbid)
            _ (when-not session
                (throw (ex-info (str "Session not found for dbid " dbid)
                                {:dbid dbid})))
            s (sig/source
                (fn [] (let [c (.getCurrent (.state session))]
                         (if (instance? DataItem c) (.getData ^DataItem c) c))))]
        (swap! db-root-signals assoc dbid s)
        (swap! signal-cache assoc cache-key s)
        s))))

(defn- resolve-input-descriptor
  "把输入描述符解析为实际的 Signal。
     :db                → 当前 DB 的根 signal
     keyword            → 同一 dbid 下的订阅
     [dep-dbid dep-qid] → 跨 dbid 订阅（原跨 record 描述符的 reinterpret）"
  [dbid in]
  (cond
    (= in :db)
    (get-db-root-signal dbid)

    (vector? in)
    (let [[dep-dbid dep-qid] in]
      (subscribe dep-dbid dep-qid))

    (keyword? in)
    (subscribe dbid in)

    :else
    (throw (ex-info (str "Invalid input descriptor: " in)
                    {:input in}))))

(defn- create-signal [dbid query-id params compute-fn inputs]
  (let [input-signals (mapv #(resolve-input-descriptor dbid %) inputs)]
    (sig/signal
      (fn [& input-vals]
        (apply compute-fn (concat input-vals params)))
      input-signals)))

;; ═══════════════════════════════════════
;; 拦截器工厂（形状与旧 ns 一致，数据关键字统一为 :db）
;; ═══════════════════════════════════════

(defn path
  [path-vec]
  {:before (fn [context]
             (update-in context [:coeffects :db] #(get-in % path-vec)))
   :after  (fn [context]
             (let [original-db (get-in context [:coeffects :original-db])
                   new-db      (get-in context [:effects :db])]
               (-> context
                   (assoc-in [:effects :db]
                             (assoc-in original-db path-vec new-db))
                   (update :coeffects dissoc :original-db))))})

(defn inject-cofx
  [id handler]
  {:before (fn [context]
             (let [cofx (:coeffects context)
                   ev   (:event cofx)
                   val  (handler cofx ev)]
               (assoc-in context [:coeffects id] val)))})

;; ═══════════════════════════════════════
;; 注册 API
;; ═══════════════════════════════════════

(defn- register-event [dbid event-id interceptors handler handler-type]
  (when (get-in @event-handlers [dbid event-id])
    (throw (ex-info (str "Event already registered for dbid " dbid ": " event-id)
                    {:dbid dbid :event-id event-id})))
  (swap! event-handlers assoc-in [dbid event-id]
         {:handler handler :interceptors interceptors :handler-type handler-type}))

(defn reg-event-db
  "handler 接 `(fn [db event-v] new-db)`：第一参数是**当前 db 的 Clojure
   值树**（首次事件即 seed），返回值就是新的 db 值树。
   术语随一级隔离统一为 db。不要返回 `{:db ...}`——那是 coeffects map
   形状，属于 reg-event-fx；这里返回它会被当成新 db 值树存进去。"
  ([dbid event-id handler] (reg-event-db dbid event-id [] handler))
  ([dbid event-id interceptors handler]
   (register-event dbid event-id interceptors handler :db)))

(defn reg-event-fx
  "handler 接 `(fn [cofx event-v] effects)`：cofx 里的 `:db` 是当前 db
   值树，effects 可含 `:db`（新状态）、`:fx`、`:dispatch`、`:dispatch-n`、
   `:meta`。"
  ([dbid event-id handler] (reg-event-fx dbid event-id [] handler))
  ([dbid event-id interceptors handler]
   (register-event dbid event-id interceptors handler :fx)))

(defn reg-event-ctx
  ([dbid event-id handler] (reg-event-ctx dbid event-id [] handler))
  ([dbid event-id interceptors handler]
   (register-event dbid event-id interceptors handler :ctx)))

(defn reg-event-co
  "注册复杂开销的异步副作用计算：handler 返回 chan，结果只用于
   fx / dispatch / dispatch-n 等副作用。**返回的 :db 会被打警告并丢弃，
   不转发、不提交**——:co 在当前模型下提交数据几乎总是错的。"
  ([dbid event-id handler] (reg-event-co dbid event-id [] handler))
  ([dbid event-id interceptors handler]
   (register-event dbid event-id interceptors handler :co)))

(defn reg-fx [dbid fx-id handler]
  (swap! fx-handlers assoc-in [dbid fx-id] handler))

(defn reg-sub
  ([dbid query-id compute-fn]
   (reg-sub dbid query-id :<- [:db] compute-fn))
  ([dbid query-id _arrow inputs compute-fn]
   (let [inputs (mapv (fn [in]
                        (cond
                          (= in :db)    :db
                          (vector? in)   (let [[dep-dbid dep-qid] in]
                                           [dep-dbid dep-qid])
                          (keyword? in)  in
                          :else (throw (ex-info (str "Invalid input descriptor: " in) {}))))
                      inputs)]
     (swap! subscriptions assoc-in [dbid query-id]
            {:inputs inputs :compute-fn compute-fn}))))

(defn- dispose-db-signals!
  "销毁某个 db 的所有 signal：按 (first k) == dbid 过滤 signal-cache，
   逐个 dispose、批量移除、清理 root-signal 索引。不级联清理下游——
   下游属于其他 dbid，deref 已 dispose 的 signal 返回旧值，不崩溃。"
  [dbid]
  (let [to-remove (reduce-kv
                    (fn [acc k _]
                      (if (= (first k) dbid) (conj acc k) acc))
                    []
                    @signal-cache)]
    (doseq [k to-remove]
      (when-let [s (get @signal-cache k)]
        (sig/dispose! s)))
    (swap! signal-cache #(reduce dissoc % to-remove))
    (swap! db-root-signals dissoc dbid)))

(defn reg-db
  "为一个 dbid 建立唯一 DBSession 持有 + 串行事件流，返回 disposer。

   不再有 getter / setter：DB 要求提交时携带观测点，观测点由事件处理时
   从 .state 读取。disposer 顺序有硬约束——先 close! 并等 go-loop 排空，
   再 .close session；反过来会有 in-flight 事件打在已释放的 Flyweight 上。"
  [dbid]
  (when (get @sessions dbid)
    (throw (ex-info (str "DB already registered: " dbid) {:dbid dbid})))
  (let [^Result created (Databases/createSession dbid)]
    ;; Ⅲ 档：没有任何 bootstrap 落点才失败，reframe 抛异常、强行中断注册。
    ;; 不 swap! sessions、不建 chan / go-loop、不返回 disposer；上层
    ;; instanceof 读 reason，走 Databases/verify → recover 强制恢复流程。
    ;; 历史链断裂等只要能落到最近完好祖先就返回 success，不进这条路径。
    (when (.isFailure created)
      (let [cause  (.getException created)
            reason (when (instance? DBStorageCorruptException cause)
                     (.getReason ^DBStorageCorruptException cause))]
        (throw (ex-info (str "DB 创建失败（无 bootstrap 落点，需走强制恢复流程）: " dbid)
                        {:dbid dbid :cause cause :reason reason}))))
    ;; Ⅰ 档 bootstrap 落点 / Ⅱ 档带病加载都返回 success，降级事实由 Java 侧
    ;; msg/error 持久通知，这里正常注册、不重复上报。
    (let [session    (-> created .getValue .get)
        ;; 顶层包装要判实例是否命中注册集：定义元数据由 session 自己给
        ;; （不是存储层句柄），reg-db 取一次随 session 存下，不重复查。
        types      (.getTypes (.getSpec session))
        event-chan (chan 64)
        done-chan  (chan)
        stop-loop  (go-loop []
                     (if-let [event-v (<! event-chan)]
                       (do
                         ;; 每个事件独立捕获：一个 handler / fx / 日志门面的
                         ;; 异常都不许逃逸出 go 块，否则整条串行流静默终止
                         (try
                           (process-event dbid event-v)
                           (catch Throwable t
                             (report-failure! "process-event failed" t
                                              {:dbid dbid :event event-v})))
                         (recur))
                         (close! done-chan)))]
    (swap! sessions assoc dbid
           {:session session :types types :event-chan event-chan
            :stop-loop stop-loop :done-chan done-chan})
    #(do
       (close! event-chan)
       (async/<!! done-chan)          ; 排空已入队事件，避免竞态打到已释放 session
       (dispose-db-signals! dbid)
       (.close session)
       (swap! sessions dissoc dbid)))))

;; ═══════════════════════════════════════
;; 订阅查询
;; ═══════════════════════════════════════

(defn subscribe
  [dbid query-id & params]
  (let [_ (when-not (get @sessions dbid)
            (throw (ex-info (str "DB not registered for " dbid) {:dbid dbid})))
        sub-meta (get-in @subscriptions [dbid query-id])
        _ (when-not sub-meta
            (throw (ex-info (str "Subscription not found: " query-id)
                            {:query-id query-id})))
        cache-key [dbid query-id (vec params)]
        existing  (get @signal-cache cache-key)]
    (if existing
      existing
      (let [new-sig (create-signal dbid query-id (vec params)
                                   (:compute-fn sub-meta) (:inputs sub-meta))]
        (swap! signal-cache assoc cache-key new-sig)
        new-sig))))

;; ═══════════════════════════════════════
;; 存储变化监听
;; ═══════════════════════════════════════

(defn on-db-change
  [dbid callback]
  (let [id (keyword (str (gensym "listener")))]
    (swap! db-listeners assoc-in [dbid id] callback)
    #(swap! db-listeners update dbid dissoc id)))

(defn- notify-db-listeners [dbid]
  (when-let [listeners (get @db-listeners dbid)]
    (doseq [cb (vals listeners)] (cb))))

;; ═══════════════════════════════════════
;; 事件处理引擎
;; ═══════════════════════════════════════

(defn- base-context
  "只读一次 .state：:db 与观测点必须来自同一个 CAS 版本。
   旧实现调用 base-context 两次取原始数据，在乐观锁模型下会让
   数据与观测点对不上，这里一次性把两者放进 coeffects。"
  [dbid event-v]
  (let [{:keys [session]} (get @sessions dbid)
        _ (when-not session
            (throw (ex-info (str "Session not found for " dbid) {:dbid dbid})))
        mem     (.state session)
        db      (let [c (.getCurrent mem)]
                  (if (instance? DataItem c) (.getData ^DataItem c) c))
        pointer (.getPointer mem)]
    {:coeffects {:db db, :original-db db,
                 :pointer pointer, :event event-v, :dbid dbid}
     :effects {}}))

(defn- apply-interceptors
  [interceptors context handler-fn handler-type]
  (let [ctx-before (reduce (fn [ctx interceptor]
                             (if-let [f (:before interceptor)] (f ctx) ctx))
                           context interceptors)
        event-v (get-in ctx-before [:coeffects :event])
        ctx-after-handler
        (case handler-type
          :db
          (let [db (get-in ctx-before [:coeffects :db])]
            (assoc-in ctx-before [:effects :db] (handler-fn db event-v)))

          :fx
          (let [cofx   (get-in ctx-before [:coeffects])
                result (handler-fn cofx event-v)
                {:keys [db fx dispatch dispatch-n]
                 :as result-map} (if (map? result) result {:db result})
                old-db   (get-in ctx-before [:coeffects :db])
                final-db (or db old-db)]
            (-> ctx-before
                (assoc :effects result-map)
                (assoc-in [:effects :db] final-db)
                (assoc-in [:effects :fx] (or fx []))
                (cond-> (some? dispatch)   (assoc-in [:effects :dispatch] dispatch)
                        (some? dispatch-n) (assoc-in [:effects :dispatch-n] dispatch-n))))

          :ctx (handler-fn ctx-before))

        ctx-final (reduce (fn [ctx interceptor]
                            (if-let [f (:after interceptor)] (f ctx) ctx))
                          ctx-after-handler
                          (reverse interceptors))]
    ctx-final))

(defn- report-failure!
  "异步线程里的异常统一上报点：带 throwable 走装配层日志门面，并附 where /
   dbid / event 上下文。日志门面本身不可用或抛错时退回 stderr 打印，保证
   异常信息至少可见一次。**本函数不向外抛异常**——go 块的异常在 core.async
   调度线程里往往没有可靠输出，重抛等于静默终止整条事件流。"
  [where t data]
  (try
    (msg/error t where data)
    (catch Throwable log-t
      (binding [*out* *err*]
        (println (str "[reframe.impl] " where " " (pr-str data)))
        (.printStackTrace ^Throwable t)
        (println "[reframe.impl] 日志门面本身失败:")
        (.printStackTrace ^Throwable log-t))))
  (when variable/*debug*
    (.printStackTrace ^Throwable t))
  nil)

(defn- warn-co-db!
  ":co 返回的 :db 一律显式拒绝：优先走 message/warn，装配里没有该 var 时
   退回 error 级别并带 WARN 文案，保证这条拒绝在任何装配下都可见。"
  [dbid event-v]
  (let [text (str "WARN co handler 返回的 :db 被拒绝，不转发、不提交："
                  ":co 只做复杂开销的副作用计算")
        data {:dbid dbid :event event-v}]
    (if-let [w (ns-resolve 'top.kzre.krro.core.message 'warn)]
      (w text data)
      (msg/error (ex-info text data) text))))

(defn- co-effects
  "把 :co 的 chan 结果规范化成 [effects rejected-db?]。

   map 形式若有 :db 一律剥离；裸值形式整个视为 :db 并给出空 effects。
   被剥离时由调用方打警告——**不转发、不提交**，剩下的只有副作用。"
  [result]
  (if (map? result)
    (if (contains? result :db)
      [(dissoc result :db) true]
      [result false])
    [{} true]))

(defn- commit-context!
  "把 effects 提交到唯一 DBSession，携带观测点。

   base 是乐观锁读点（不是任意基点、不是分支起点）：来自本次事件的
   .state.getPointer()。返回 [:committed] / [:no-change] / [:conflict e] /
   [:error e]；Result 容器的三态由 isSuccess + getException 判别——
   noChange 是 Result.failure(null)：失败但不携带异常，冲突按异常类型区分。

   effects 里没有 :db 时不提交（纯副作用事件），不能把 nil 当成新状态。
   :co 完全不进本函数——它的副作用在 co 线程直接执行，没有提交路径。"
  [dbid ctx]
  (let [{:keys [session types]} (get @sessions dbid)
        _ (when-not session
            (throw (ex-info (str "Session gone for " dbid) {:dbid dbid})))
        effects (:effects ctx)
        absent  ::absent
        db      (get effects :db absent)
        pointer (get-in ctx [:coeffects :pointer])
        meta    (or (:meta effects) (DBLogMeta/empty))]
    (if (= db absent)
      [:no-change]
      (let [^Result r (.commit session pointer
                                       (DataItem/wrap types db) meta)]
        (cond
          (.isSuccess r) [:committed]
          (nil? (.getException r)) [:no-change]
          (instance? DBOptimisticLockException (.getException r))
          [:conflict (.getException r)]
          :else [:error (.getException r)])))))

(defn- run-once
  "普通事件重放一次：读新鲜观测点 → 拦截器 / handler → 提交，返回
   [tag err ctx]。:co 不经过这里——它在自己的 go 线程里直接执行副作用。"
  [dbid event-v]
  (let [base (base-context dbid event-v)
        entry (get-in @event-handlers [dbid (first event-v)])
        _ (when-not entry
            (throw (ex-info (str "No handler for event " (first event-v)
                                 " in dbid " dbid)
                            {:dbid dbid :event-id (first event-v)})))
        {:keys [handler interceptors handler-type]} entry
        ctx (apply-interceptors interceptors base handler handler-type)
        [tag err] (commit-context! dbid ctx)]
    [tag err ctx]))

(defn- apply-effects!
  "副作用唯一顺序封装：fx → dispatch → dispatch-n → invalidate → notify。
   普通事件只在提交成功（或 no-change）那一次调用，绝不因重试重复发；
   :co 则直接在自己的 go 线程调用一次——**副作用并发是正确语义**，
   用户若要串行，自己经 :dispatch / :dispatch-n 手动转发成事件，框架不管。"
  [dbid effects]
  (let [fx-list            (or (:fx effects) [])
        dispatch-event     (:dispatch effects)
        dispatch-n-events  (:dispatch-n effects)]
    (when (seq fx-list) (execute-fx dbid fx-list))
    (when dispatch-event   (dispatch dbid dispatch-event))
    (when dispatch-n-events (doseq [ev dispatch-n-events] (dispatch dbid ev)))
    (invalidate-db-signal dbid)
    (notify-db-listeners dbid)))

(defn- process-event [dbid event-v]
  (let [_ (when-not (get @sessions dbid)
            (throw (ex-info (str "Session not registered for " dbid) {:dbid dbid})))
        entry (get-in @event-handlers [dbid (first event-v)])]
    (if (= :co (:handler-type entry))
      ;; :co 完全脱离提交引擎：异步计算，副作用在 co 线程直接执行
      (start-co! dbid event-v (base-context dbid event-v))
      (loop [n 0]
        (let [[tag err ctx] (try (run-once dbid event-v)
                                 (catch Throwable t [:error t nil]))
              attempts (inc n)]
          (case tag
            :conflict
            (if (< attempts max-commit-retries)
              (recur attempts)          ; 重读 .state、整事件重放
              (report-failure! "commit conflict exhausted retries" err
                               {:dbid dbid :event event-v :attempts attempts}))

            :error
            (report-failure! "event failed" err
                             {:dbid dbid :event event-v})

            ;; :committed / :no-change
            (apply-effects! dbid (:effects ctx))))))))

(defn- start-co!
  ":co 分支：跑 :before 拦截器 → handler 返回 chan → 异步等结果 →
   剥离结果里的 :db（打警告、不转发、不提交）→ **在 co 的 go 线程直接
   调 apply-effects! 执行剩下的副作用**，与旧 ns 一致。

   副作用并发是正确语义，框架不把它们重投默认流；用户若希望串行，
   自己经 :dispatch / :dispatch-n 手动转发成事件。不维护独立 session、
   不开第二条提交路径：并发提交点不多一个，乐观锁失败率不上升。

   结果等待与副作用执行的整段包在 go 块的 Throwable 捕获里，异常经
   report-failure! 上报后**不重抛**，不影响默认事件流继续跑。"
  [dbid event-v ctx]
  (let [entry (get-in @event-handlers [dbid (first event-v)])
        {:keys [handler interceptors]} entry
        ctx-before (reduce (fn [c i] (if-let [f (:before i)] (f c) c))
                           ctx interceptors)
        cofx (get-in ctx-before [:coeffects])
        ch   (handler cofx event-v)]
    (go
      (try
        (let [result (<! ch)
              [effects rejected-db?] (co-effects result)]
          (when rejected-db? (warn-co-db! dbid event-v))
          (apply-effects! dbid effects))
        (catch Throwable t
          (report-failure! "co-handler failed" t
                           {:dbid dbid :event event-v}))))))

(defn- invalidate-db-signal [dbid]
  (when-let [s (get @db-root-signals dbid)]
    (sig/mark-dirty! s)))

(defn- execute-fx [dbid fx-vec]
  (doseq [[fx-id & args] fx-vec]
    (cond
      (get-in @fx-handlers [dbid fx-id])
      (apply (get-in @fx-handlers [dbid fx-id]) dbid args)

      :else
      (throw (ex-info (str "Unknown fx: " fx-id " for dbid: " dbid)
                      {:dbid dbid :fx-id fx-id})))))

;; ═══════════════════════════════════════
;; 派发
;; ═══════════════════════════════════════

(defn dispatch
  [dbid event-v]
  (let [{:keys [event-chan]} (get @sessions dbid)]
    (when-not event-chan
      (throw (ex-info (str "DB not registered for " dbid) {:dbid dbid})))
    (async/put! event-chan event-v))
  nil)
