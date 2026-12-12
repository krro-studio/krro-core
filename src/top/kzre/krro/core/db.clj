(ns top.kzre.krro.core.db
  "约束一共两处，保存时都会执行：
     DBDef 定义的表级约束（spec / primary-key / foreign-keys / id 生成）；
     data.clj 的叶子校验（标量 / IDataType / IProxy / map / vector），
       由 assert-leaves! 逐层遍历整行显式执行，不依赖 diff-at 的 identical?
       短路或变化路径 —— 用 `(:data-types db)` 判已注册 IDataType，
       IProxy 是合法叶子形态但不物化（物化与最终校验交给 diff-at）。

   本命名空间是 `rdb` 向 `data.clj/Database` 的迁移，操作对象是 Database，
   不再是裸 map 原子：写操作构造新 data 树后走一次 `d/db-update`，
   由 `diff-at` 的 `(identical? old new)` 短路保证只 diff 变化的子树，
   无需调用方指定路径，也不引入精细更新 API。

   DBDef / TableDef 是纯值约束定义，含 :extractor / :validator / :id-gen-fn
   等函数，绝不能放进 `(:data db)`（会被叶子校验拒绝、污染 AOF）。
   状态显式维护在 DBDef 的正式字段 `[state]` 上：`DBState` 是量化状态对象，
   按表承载 `:last-ids`，用 `state` 取出。不每次计算、不靠碰撞扫描推导。
   写操作演进该字段，通过 SaveResult 返回新 DBDef。

   一次写 = 一条 DiffEntry = 一条 AOF 条目；:entry 交给应用层做 fx。
   metadata 由应用层整包传入（默认 {}），引擎不解释。

   ## 错误边界

   内部辅助照常用 ex-info 抛异常，但**对外 API 一律 catch 住**：任何错误
   转成 `:error`（{:message :class :data}）写进 Result，并返回原数据
   （`:db` / `:db-def` 与入参 identical?，`:entry` nil），不外抛、
   不写半条 AOF。`create-table` 失败时返回原 dbdef 并附 `:error`。
   成功时 `:error` 恒为 nil。

   ## 调用约定：`[dbdef params]`

   所有操作 API 都是单一 arity：第一个位置参数固定为 `dbdef`（约束定义），
   第二个是 params map（本次调用的数据与选项）。定义与数据分开放，避免
   多 arity 重载带来的位置迷惑；**多态也由 params 的 key 区分**，不靠
   名称差异（`delete-by-id` 之类）或 arity。写/读/体检 API：
   `create-table` / `save` / `delete` / `query` / `transact` / `validate-db`；
   另有两个关联查询 `inner-join` / `left-join`（语义不同，不是选择器多态）。

   `transact` 把多个写操作在一个纯 fold 里累积，最后一次 `d/db-update`，
   因此「一句 swap! 保持事务一致性」有了可表达的 API，且事务边界仍是
   一条 DiffEntry = 一条 AOF 条目。

   必填参数由 `require-param!` 断言；参数取值统一走 `existing-param`，
   它用 EMPTY-STENCIL 区分「未提供」与「显式 nil」——没这个 key 才用兜底值，
   显式 nil 原样保留（如 `:pred nil` 表示全部行）。

   EMPTY-STENCIL 同时服务 id 生成：某表的 `:last-ids` 项未生成过即哨兵，
   用户自定义 `:id-gen-fn` 可用公开的 `stencil?` 判首条 id。

   `DBState` 是「Database 之外的状态」：`d/db-undo` / `db-jump` 只回退
   Database，它不回退、不进 `(:data db)`、不进 AOF。因此不存在
   「一个 DBDef 一个默认 id 起点」——每张表各有自己的 `:last-ids` 项。
   重启恢复状态的入口是 `create` 的 params `:state`，`state` 取当前状态；
   写路径显式演进它并通过 SaveResult 的 `:db-def` 交回新 DBDef。
   不提供 `:defaults`——行构造与默认值由使用方自己包装或在查询侧处理，
   本层只负责约束与差分。

     create         params，可带 :state（DBState 或普通 map）
     state          [^DBDef dbdef] -> DBState（取正式字段，缺省空状态）
     create-table  :table（必填），:primary-key :spec :foreign-keys
                    :id-gen-fn :id-gen? :last-id（该表自己的起点）
     save          :db :row :table（必填），:metadata
     delete        :db（必填）；:pred 与 :primary-key **恰好给一个**：
                    :pred 为 (fn [row] bool) 或显式 nil（全部行），
                    :primary-key 为主键值（按主键删，即 by-id 语义）；
                    另 :metadata
     query         :db（必填）；:pred / :primary-key **至多给一个**，
                    都不给 = 全部行；另 :idx :eq :order-by :limit :select
     transact      :db :ops（必填）；另 :metadata
     validate-db   :db（必填）；另 :idx
     inner-join    :db :table-a :table-b :join-on :merge（必填），另 :idx
     left-join     同上；左表行无右表匹配时 :merge 第二参数为 nil

   :join-on 为 {:local :左表列 :foreign :右表列}，:merge 为 (fn [a b] result)。
   :ops 是操作描述向量：{:op :save :table t :row r} 或
   {:op :delete :table t :pred f | :primary-key pk}。
   :eq 为 {col val} 的等值过滤（可用 TableDef 的 :indexes 现算索引加速），
   :order-by 为列名或 (fn [a b] int)，:limit 为整数，:select 为列向量或
   (fn [row] v)。派生索引只在本次查询内现算，绝不落进 (:data db)。

   `:idx` 为 :root / entry idx 时从任意历史节点读（纯读，不移动游标）。
   注意 params 里的 `:primary-key` 表示「主键值」（by-id 选择器），
   主键列名来自 TableDef 的 `:primary-key`，两者不要混。

   ## 命名约定

   `db` 是 Database 的固定缩写：params 的 `:db`、SaveResult 的 `:db`、
   内部标识符一律用它，不再使用全称。表标识一律用 `table`，
   不带 -id（`:table` / TableDef 的 `:table` / ex-data 的 `:table`）；
   表的数据（主键值 → 行 map）在内部叫 `tbl`。
   `:spec` 只做整行校验，不参与表归属判断。
   DBDef 的两个正式字段各司其职：`:tables` 是纯定义（TableDef 无状态字段），
   `:state` 是显式 DBState，其 `:last-ids` 按表量化。
   set-last-id 是状态唯一的演进入口，TableDef 本身不随写入变化。

   ## 关系型特性边界（按值可拓展的部分）

   取自 RDBMS、但能在「纯值判定 + 一条 entry 内闭合 + 派生不落盘」三条
   下成立的特性：`:unique`（含复合唯一）、派生 `:indexes`、引用完整性的
   完整形态（:set-null / :set-default / 级联递归 / extractor 回写）、
   `transact` 多操作组合、全快照 `validate-db`。
   事务隔离 / MVCC / 持久化索引 / 触发器 / 延迟约束 / 查询优化器不在此列：
   事件队列已串行，回滚是 `d/db-undo`，pack 由 effect 层负责。"
  (:require [clojure.spec.alpha :as s]
            [top.kzre.krro.core.data :as d])
  (:import (top.kzre.krro.core.data Database IProxy)))

;; ═══════════════════════════════════════════════════════════
;; 定义
;; ═══════════════════════════════════════════════════════════

;; 空哨兵：区分「尚未设置」与「显式给了 nil / 0 / 任意值」。
;; stencil? 公开，因为用户自定义 :id-gen-fn 的一元入参首次就是 EMPTY-STENCIL，
;; 实现方需要用它判断首条 id。
(def ^:private EMPTY-STENCIL ::unit)
(defn stencil? [x] (= x EMPTY-STENCIL))

(defn- existing-param
  "取 params 中 k 已存在的值，否则返回 default。
   用哨兵区分「未提供」与「显式 nil」：显式 nil 是调用方给的值，原样返回；
   只有没这个 key 才用 default（通常是非 nil 的兜底值）。"
  [params k default]
  (let [v (get params k EMPTY-STENCIL)]
    (if (stencil? v) default v)))

(defn- require-param!
  "断言 params 含 key，返回该值。显式 nil 是合法值（如 :pred nil 表示全部行）。
   ex-data 只带 key 与已有 keys，不塞整个 params。"
  [params k name]
  (let [v (existing-param params k EMPTY-STENCIL)]
    (when (stencil? v)
      (throw (ex-info (str "Missing required param: " name)
                      {:param k :available (vec (keys params))})))
    v))

(defn- error-info
  "把 Throwable 转成可放进 Result 的错误信息 map。"
  [^Throwable t]
  {:message (.getMessage t)
   :class   (class t)
   :data    (when (instance? clojure.lang.ExceptionInfo t) (ex-data t))})

(defmacro guarded
  "对外 API 的统一边界：body 内任何异常都不外抛，转成错误信息交给 on-error
   构造返回值（由各 API 返回原数据）。内部辅助继续用 ex-info 抛异常即可。"
  [on-error & body]
  `(try
     ~@body
     (catch Throwable t# (~on-error (error-info t#)))))

(defrecord DBState
  ;; 显式的量化状态对象。不声明字段：各表状态按 key 量化挂在实例上，
  ;; 目前是 :last-ids {table last-id}（每张表独立的 id 分配状态）。
  ;; 空实例用 (map->DBState {}) 构造，状态演进通过 assoc 生成新实例。
  [])

(defrecord DBDef
  ;; [tables] 是纯定义（TableDef 无状态字段）；[state] 是显式维护的
  ;; DBState 实例，按表量化 :last-ids。两者都是 DBDef 的正式字段。
  ;; 状态不靠每次计算或碰撞扫描得出：写路径演进它并交回新 DBDef。
  [tables
   state])

(defn state
  "取出 DBDef 的显式状态 DBState；未携带时返回空状态。
   DBState 是「Database 之外的状态」，由写路径显式维护，不随
   d/db-undo / db-jump 回退。"
  [^DBDef dbdef]
  (:state dbdef (map->DBState {})))

(defn- table-last-id
  "某张表当前的上一条 id；未生成过返回 EMPTY-STENCIL。"
  [^DBDef dbdef table]
  (get-in (state dbdef) [:last-ids table] EMPTY-STENCIL))

(defn- inc-id-fn
  "默认的 id 生成函数：给定上一条 id，产出下一条。
   首次调用时 last-id 是 EMPTY-STENCIL，故从 0 开始。
   用户自定义 :id-gen-fn 也是一元 (fn [last-id] id)，雪花算法忽略参数即可。"
  [x]
  (if (stencil? x)
    0
    (inc x)))

(defrecord ForeignKeyDef
  [column       ;; 本表列名；nil 时用 extractor
   extractor    ;; (fn [row] v)
   references   ;; {:table t :column c}
   on-delete    ;; :cascade | :restrict | :set-null | :set-default
   on-update    ;; :cascade | :restrict（默认 :restrict）
   validator    ;; (fn [child-row parent-row] bool)，可选
   default      ;; :set-default 时写入的值
   write-back]) ;; extractor 型 fk 的可选回写 (fn [child-row val] row')

(defrecord TableDef
  [table
   primary-key
   spec                                                     ;; 内部的数据定义约束通过spec指定，不再用notnull之类的了, primary-key,foreign-keys 单独约束
   foreign-keys
   unique                                                   ;; 唯一约束组向量 [[col...] ...]（跨行约束，spec 补不上）
   indexes                                                  ;; 派生索引列向量；只在查询时现算，不进 data 树
   id-gen-fn                                                ;; 参数化id-gen函数，用户可以自己写，如雪花算法等
   id-gen?])                                               ;; 是否自动生成id,冲突会继续用id往下生成

(defrecord SaveResult
  [db-def      ;; 演进后的 DBDef（其 [state] 可能已变）；失败时为原 dbdef
   db          ;; 新的 Database；失败时为原 :db
   entry       ;; 新 append 的 DiffEntry，ops 为空/失败时 nil（不写空 AOF 条目）
   rows        ;; 被写入 / 被删除的行
   keys        ;; 受影响的主键向量
   error])     ;; nil = 成功；否则 {:message :class :data}

(defrecord QueryResult [rows error])

(defrecord ValidationResult
  [errors    ;; 违规清单 [{:table :path :message :data} ...]；空向量 = 全库自洽
   error])   ;; nil = 体检完成（含发现违规）；否则 API 本身失败

(defn- normalize-unique
  "把 :unique 归一化成唯一约束组向量 [[col...] ...]。
   关键字 → 一组一列；关键字向量 → 每列各自一组（与旧 rdb 一致）；
   嵌套向量 → 复合唯一组；混合形式逐项处理。"
  [x]
  (cond
    (nil? x) []
    (keyword? x) [[x]]
    (vector? x) (mapv (fn [g] (if (vector? g) g [g])) x)
    :else (throw (ex-info ":unique must be a keyword or vector" {:unique x}))))

(defn- normalize-indexes
  "把 :indexes 归一化成索引列向量（派生索引只支持单列等值）。"
  [x]
  (cond
    (nil? x) []
    (keyword? x) [x]
    (vector? x) (do
                  (when-not (every? keyword? x)
                    (throw (ex-info ":indexes must contain keywords" {:indexes x})))
                  x)
    :else (throw (ex-info ":indexes must be a keyword or vector" {:indexes x}))))

(defn- normalize-dbstate
  "把 :state 入参规范化成显式量化的 DBState；即使传空值/空实例，也带上
   :last-ids {}（空状态同样是量化状态，而不是 nil）。"
  [s]
  (let [s (cond
            (instance? DBState s) s
            (map? s)              (map->DBState s)
            (nil? s)              (map->DBState {})
            :else (throw (ex-info ":state must be a DBState or map"
                                  {:state s})))]
    (if (contains? s :last-ids) s (assoc s :last-ids {}))))

(defn create
  "创建空 DBDef（[tables] 与 [state] 两个正式字段）。参数统一走 params map，
   单一 arity，无 (create) 重载。

   params:
     :state  可选，重启后恢复状态用。可以是 DBState 实例，也可以是普通
             map（如 {:last-ids {:users 100}}）。省略时为空状态
             (map->DBState {:last-ids {}})。

   状态显式维护在 DBDef 的 [state] 上：写路径演进它并通过 SaveResult 的
   :db-def 交回新 DBDef，不需要每次计算、也不靠从 0 碰撞扫描。
   d/db-undo / db-jump 只动 Database，该状态不回退、不进 (:data db)、
   不进 AOF。"
  [params]
  (->DBDef {} (normalize-dbstate (existing-param params :state nil))))

(defn- ->fk [x]
  (cond
    (instance? ForeignKeyDef x) x
    (map? x) (map->ForeignKeyDef (merge {:on-delete :restrict
                                         :on-update :restrict
                                         :default   nil} x))
    :else (throw (ex-info "Foreign key must be a map or ForeignKeyDef" {:fk x}))))

(defn create-table
  "在 DBDef 上定义一张表（纯值，返回新 DBDef）。

   params:
     :table        必填（表标识）
     :primary-key  默认 :id（主键列名）
     :spec         clojure.spec，仅对整行校验，不参与表归属
     :foreign-keys ForeignKeyDef 或普通 map 的向量
     :unique       唯一约束：关键字 / 关键字向量 / 嵌套向量（复合唯一）
     :indexes      派生索引列（关键字或向量），只在查询时现算
     :id-gen-fn    (fn [last-id] id)，默认 inc-id-fn
     :id-gen?      是否自动生成 id，默认 true
     :last-id      该表初始上一条 id；省略时取 DBState 的 :last-ids[table]，
                   未生成过为 EMPTY-STENCIL（哨兵只活在 DBState，不进 data 树）

   :last-id 写入 [state] 的 :last-ids，各表独立，不存在「全局默认起点」。
   返回的新 DBDef 的 [state] 已显式演进（不是计算出来的临时值）。"
  [^DBDef dbdef {:keys [table] :as params}]
  (guarded #(assoc dbdef :error %)
           (require-param! params :table "table")
           (let [primary-key  (existing-param params :primary-key :id)
                 spec         (existing-param params :spec nil)
                 foreign-keys (existing-param params :foreign-keys [])
                 unique       (normalize-unique (existing-param params :unique nil))
                 indexes      (normalize-indexes (existing-param params :indexes nil))
                 id-gen-fn    (existing-param params :id-gen-fn inc-id-fn)
                 id-gen?      (existing-param params :id-gen? true)
                 last-id      (existing-param params :last-id (table-last-id dbdef table))
                 fks          (mapv ->fk (or foreign-keys []))]
             (when (contains? (:tables dbdef) table)
               (throw (ex-info "Table already defined" {:table table})))
             (doseq [fk fks]
               (when-not (or (:column fk) (:extractor fk))
                 (throw (ex-info "Foreign key must have :column or :extractor" {:fk fk})))
               (when-not (and (get-in fk [:references :table])
                              (get-in fk [:references :column]))
                 (throw (ex-info "Foreign key :references needs :table and :column"
                                 {:fk fk})))
               (when-not (contains? #{:cascade :restrict :set-null :set-default}
                                    (:on-delete fk))
                 (throw (ex-info "Invalid :on-delete" {:fk fk})))
               (when-not (contains? #{:cascade :restrict} (:on-update fk))
                 (throw (ex-info "Invalid :on-update" {:fk fk})))
               ;; extractor 型 fk 想参与 :cascade / :set-null / :set-default 回写，
               ;; 必须提供 :write-back；:restrict 不需要。
               (when (and (nil? (:column fk))
                          (contains? #{:cascade :set-null :set-default} (:on-delete fk))
                          (nil? (:write-back fk)))
                 (throw (ex-info "extractor foreign key needs :write-back for this :on-delete"
                                 {:fk fk}))))
             (dissoc
               (assoc
                 (update dbdef :tables assoc table
                         (map->TableDef
                           {:table        table
                            :primary-key  primary-key
                            :spec         spec
                            :foreign-keys fks
                            :unique       unique
                            :indexes      indexes
                            :id-gen-fn    id-gen-fn
                            :id-gen?      id-gen?}))
                 :state (assoc-in (state dbdef) [:last-ids table] last-id))
               :error))))

(defn- table-defs [^DBDef db] (vals (:tables db)))

(defn- get-table [data table] (get data table {}))
(defn- set-table [data table tbl] (assoc data table tbl))

;; ═══════════════════════════════════════════════════════════
;; 约束校验
;; ═══════════════════════════════════════════════════════════

;; ── 第二处约束：data.clj 的叶子校验 ─────────────────
;; 规则与 data.clj 的 scalar? / valid-value? 对齐；key 为 Class 的
;; (:data-types db) 由 Database 提供。IProxy 直接放行且不调用 materialize：
;; 物化与物化后校验发生在 data.clj 的 diff / apply 阶段。
(defn- scalar? [x]
  (or (nil? x) (boolean? x) (number? x) (string? x) (keyword? x)
      (symbol? x) (char? x)
      (instance? java.util.UUID x)
      (instance? java.util.Date x)
      (instance? java.net.URI x)))

(defn- valid-leaf? [data-types v]
  (or (scalar? v)
      (some? (get data-types (class v)))     ; 已注册 IDataType 实例
      (instance? IProxy v)
      (map? v)
      (vector? v)))

(defn- assert-leaves!
  "逐层遍历整行，按 data.clj 的叶子规则校验；非法值抛内部 ex-info，
   由对外 API 的 guarded 转成 :error 并返回原数据。"
  [data-types table row]
  (letfn [(walk [path v]
            (cond
              (map? v)    (doseq [[k x] v] (walk (conj path k) x))
              (vector? v) (doseq [i (range (count v))] (walk (conj path i) (nth v i)))
              (valid-leaf? data-types v) nil
              :else (throw (ex-info "Invalid leaf value in row"
                                    {:table table :row row :path path
                                     :value v :value-class (class v)}))))]
    (walk [] row)))

(defn- fk-value [row fk]
  (if-let [col (:column fk)]
    (get row col)
    ((:extractor fk) row)))

(defn- fk-write
  "把新引用值写回子行。:column 型直接 assoc；extractor 型走可选的
   :write-back（create-table 已校验它需要时存在）。"
  [fk row val]
  (if-let [col (:column fk)]
    (assoc row col val)
    ((:write-back fk) row val)))

(defn- unique-check!
  "跨行唯一约束：扫给定 data 快照里的本表，排除自身（主键相同不算冲突）。
   :unique 的每组是列向量，复合唯一按组内各列的组合值比较。"
  [^TableDef td data row]
  (let [table (:table td)
        pk    (:primary-key td)
        pk-v  (get row pk)
        tbl   (get-table data table)]
    (doseq [group (:unique td)]
      (let [v (mapv #(get row %) group)]
        (when (some (fn [[k other]]
                      (and (not= k pk-v)
                           (= v (mapv #(get other %) group))))
                    tbl)
          (throw (ex-info "Unique constraint violation"
                          {:table table :columns group :value v :row row})))))))

(defn- validate-row!
  "两处约束一起执行：DBDef 表级约束（spec / primary-key / foreign-keys /
   unique），以及 data.clj 的叶子校验（assert-leaves!）。
   基于给定 data 快照校验，因此 transact 累积中的同批写入互相可见。"
  [data-types ^TableDef td data row]
  (let [pk     (:primary-key td)
        pk-val (get row pk)]
    (when (:spec td)
      (when-not (s/valid? (:spec td) row)
        (throw (ex-info "Spec validation failed for row"
                        {:table (:table td)
                         :row row
                         :explain (s/explain-data (:spec td) row)}))))
    (when (nil? pk-val)
      (throw (ex-info (str "Primary key " pk " cannot be nil")
                      {:table (:table td) :row row})))
    (doseq [fk (:foreign-keys td)]
      (let [ref-table (get-in fk [:references :table])
            ref-col   (get-in fk [:references :column])
            fk-val    (fk-value row fk)
            validator (:validator fk)]
        (when (some? fk-val)
          (let [parent (some #(when (= fk-val (get % ref-col)) %)
                             (vals (get-table data ref-table)))]
            (when-not parent
              (throw (ex-info (str "Foreign key violation: "
                                   (or (:column fk) "extractor") "=" fk-val
                                   " not found in " ref-table "." ref-col)
                              {:table (:table td) :row row :fk fk})))
            (when (and validator (not (validator row parent)))
              (throw (ex-info "Custom validator failed for foreign key"
                              {:table (:table td) :row row :fk fk
                               :parent parent}))))))))
  (unique-check! td data row)
  (assert-leaves! data-types (:table td) row))

(defn- referencing-fks
  "所有引用 table 的外键描述，带所属（子表）TableDef。"
  [^DBDef db table]
  (for [child-td (table-defs db)
        fk (:foreign-keys child-td)
        :when (= (get-in fk [:references :table]) table)]
    {:child-td child-td :fk fk}))

(defn- child-rows [data child-td fk parent-val parent-row]
  (let [validator (:validator fk)]
    (if (nil? parent-val)
      []
      (filter (fn [row]
                (and (= parent-val (fk-value row fk))
                     (or (nil? validator) (validator row parent-row))))
              (vals (get-table data (:table child-td)))))))

(declare cascade-update)

(defn- cascade-set
  "把 rows 的引用值改成 val（:set-null / :set-default / :on-update :cascade
   共用），并在累积 data 上继续向下传播引用列变化，使孙表也跟着更新。
   :column 型与提供 :write-back 的 extractor 型都支持。返回新 data。"
  [^DBDef db data child-td fk rows val visited]
  (let [cid (:table child-td)
        cpk (:primary-key child-td)]
    (reduce
      (fn [d row]
        (let [k       (get row cpk)
              new-row (fk-write fk row val)
              d       (set-table d cid (assoc (get-table d cid) k new-row))]
          (if (contains? visited [cid k])
            d
            (cascade-update db d child-td row new-row (conj visited [cid k])))))
      data rows)))

(defn- cascade-delete
  "递归删除，返回 [data' visited]。visited 防环。
   :cascade 递归删子行；:set-null / :set-default 回写子行引用值并向下传播；
   :restrict 遇子行抛内部 ex-info。
   子表外键可能引用父表的非主键列（:references :column），故匹配值取
   父行的引用列值，而不是被删行的主键值 pk。"
  [^DBDef db data table pks visited]
  (reduce
    (fn [acc pk]
      (if (contains? (second acc) [table pk])
        acc
        (let [[d vs] acc
              vs     (conj vs [table pk])
              parent (get (get-table d table) pk)
              d      (reduce
                       (fn [d' {:keys [child-td fk]}]
                         (let [parent-ref (get parent (get-in fk [:references :column]))
                               rows       (child-rows d' child-td fk parent-ref parent)
                               cpks       (mapv #(get % (:primary-key child-td)) rows)]
                           (case (:on-delete fk)
                             :cascade     (first (cascade-delete db d'
                                                                 (:table child-td)
                                                                 cpks vs))
                             :set-null    (cascade-set db d' child-td fk rows nil vs)
                             :set-default (cascade-set db d' child-td fk rows
                                                       (:default fk) vs)
                             :restrict    (do
                                            (when (seq rows)
                                              (throw
                                                (ex-info "Foreign key restrict on delete"
                                                         {:table table :pk pk
                                                          :child-table (:table child-td)
                                                          :fk fk})))
                                            d'))))
                       d
                       (referencing-fks db table))]
          [(set-table d table (dissoc (get-table d table) pk)) vs])))
    [data visited]
    pks))

(defn- cascade-update
  "父行被引用列变化时传播到子表，并递归到孙表（visited 防环）。
   :cascade 支持 :column 型与带 :write-back 的 extractor 型；无回写能力的
   extractor 型按 :restrict 处理。"
  [^DBDef db data ^TableDef td old-row new-row visited]
  (reduce
    (fn [acc {:keys [child-td fk]}]
      (let [ref-col (get-in fk [:references :column])
            old-val (get old-row ref-col)
            new-val (get new-row ref-col)]
        (if (= old-val new-val)
          acc
          (let [rows (child-rows acc child-td fk old-val old-row)
                mode (if (or (:column fk) (:write-back fk))
                       (:on-update fk)
                       :restrict)]
            (case mode
              :restrict (do
                          (when (seq rows)
                            (throw (ex-info "Foreign key restrict on update"
                                            {:table (:table td)
                                             :row new-row
                                             :child-table (:table child-td)
                                             :fk fk})))
                          acc)
              :cascade  (cascade-set db acc child-td fk rows new-val visited))))))
    data
    (referencing-fks db (:table td))))

;; ═══════════════════════════════════════════════════════════
;; id 生成
;; ═══════════════════════════════════════════════════════════

(defn- gen-id
  "返回 [id last-id']。把 DBState 里该表的 :last-ids 原样交给 :id-gen-fn
   （首次是 EMPTY-STENCIL，由 id-gen-fn 自己用 stencil? 处理），冲突则继续
   用生成的 id 往下推。
   生成器卡住时抛内部 ex-info，由对外 API 的 guarded 转成 :error、返回原数据。"
  [^DBDef dbdef ^TableDef td tbl]
  (loop [last (table-last-id dbdef (:table td))
         n    0]
    (when (> n 100000)
      (throw (ex-info "id-gen-fn did not produce a free id" {:last last})))
    (let [id ((:id-gen-fn td) last)]
      (if (contains? tbl id)
        (recur id (inc n))
        [id id]))))

(defn- set-last-id
  "只演进 DBDef 的 [state] 字段里该表的 :last-ids，不动表定义，
   返回新 DBDef。这是状态唯一的演进入口（显式维护，非计算得出）。"
  [^DBDef dbdef table last-id]
  (assoc dbdef :state (assoc-in (state dbdef) [:last-ids table] last-id)))

(defn- commit
  "构造新 data 树，走一次 d/db-update。未变化的顶层子树与旧值 identical?，
   diff-at 在 (identical? old new) 处短路，因此只 diff 变化的表；
   不需要调用方指定路径，也不引入精细更新 API。"
  [^DBDef dbdef ^Database db new-data metadata rows keys]
  (let [new-db (d/db-update db new-data metadata)
        entry  (when-not (identical? db new-db)
                 (d/current-entry new-db))]
    (->SaveResult dbdef new-db entry (vec rows) (vec keys) nil)))

;; ═══════════════════════════════════════════════════════════
;; 写
;; ═══════════════════════════════════════════════════════════

;; ── 纯变换核心 ────────────────────────────────────
;; 只在 (data 快照, DBDef) 上工作：不碰 Database、不调 d/db-update。
;; transact 就是靠把它们串在一个 fold 里，最后只 commit 一次。

(defn- save-row
  "返回 [dbdef' data' row' pk-val changed?]。行内容未变时 data' 与 data
   identical?，changed? 为 false。"
  [^DBDef dbdef data-types data table row]
  (let [td  (or (get-in dbdef [:tables table])
                (throw (ex-info "Table not defined" {:table table})))
        pk  (:primary-key td)
        tbl (get-table data table)
        [row' db']
        (if (and (:id-gen? td) (nil? (get row pk)))
          (let [[id last'] (gen-id dbdef td tbl)]
            [(assoc row pk id) (set-last-id dbdef table last')])
          [row dbdef])
        pk-val (get row' pk)
        _      (when (nil? pk-val)
                 (throw (ex-info "Primary key cannot be nil"
                                 {:table table :row row'})))
        unchanged (= (get tbl pk-val) row')]
    (if unchanged
      ;; 行内容未变：cascade-update 也不会触发（引用列相同）
      [db' data row' pk-val false]
      (let [data'  (set-table data table (assoc tbl pk-val row'))
            _      (validate-row! data-types td data' row')
            data'' (cascade-update db' data' td (get tbl pk-val) row'
                                   #{[table pk-val]})]
        [db' data'' row' pk-val true]))))

(defn- delete-hits
  "校验选择器并收集 [table k row] 命中，基于给定 data 快照。
   :pred 与 :primary-key 恰好给一个；:table 可选，给出时限定单表。"
  [^DBDef dbdef data params]
  (let [has-pk?   (contains? params :primary-key)
        has-pred? (contains? params :pred)
        _         (when (= has-pk? has-pred?)
                    (throw (ex-info "delete requires exactly one of :pred or :primary-key"
                                    {:available (vec (keys params))})))
        pk        (:primary-key params)
        _         (when (and has-pk? (nil? pk))
                    (throw (ex-info ":primary-key cannot be nil"
                                    {:param :primary-key})))
        pred      (:pred params)
        tds       (if-let [t (:table params)]
                    (if-let [td (get-in dbdef [:tables t])]
                      [td]
                      (throw (ex-info "Table not defined" {:table t})))
                    (table-defs dbdef))]
    (vec (mapcat
           (fn [td]
             (let [table (:table td)
                   tbl   (get-table data table)]
               (if has-pk?
                 (if (contains? tbl pk) [[table pk (get tbl pk)]] [])
                 (cond
                   (or (nil? pred) (fn? pred))
                   (for [[k row] tbl
                         :when (or (nil? pred) (pred row))]
                     [table k row])

                   :else []))))
           tds))))

(defn- delete-rows
  "返回 [data' rows keys]，纯。:on-delete 的完整形态都在 cascade-delete 里。"
  [^DBDef dbdef data params]
  (let [hits    (delete-hits dbdef data params)
        grouped (reduce (fn [m [table k row]]
                          (-> m
                              (update-in [table :pks] (fnil conj []) k)
                              (update-in [table :rows] (fnil conj []) row)))
                        {} hits)
        data'   (reduce (fn [d [table {:keys [pks]}]]
                          (first (cascade-delete dbdef d table pks #{})))
                        data grouped)
        rows    (vec (mapcat (comp :rows second) grouped))
        ks      (vec (mapcat (comp :pks second) grouped))]
    [data' rows ks]))

;; ── 对外写 API ────────────────────────────────────

(defn save
  "保存行，不区分 insert 和 update。

   params: :db (Database) :row (行 map) :table (表标识) 必填；
   :metadata 默认 {}。:table 指定归属表，:spec 仅用于整行校验，
   不参与表归属判断。

   行里主键有值：存在则 update，不存在则 insert（仍校验 spec / 外键 /
   unique / 叶子）；主键缺失且 :id-gen? 为真：用 [state] 里该表的
   :last-ids 与 :id-gen-fn 生成，冲突继续往下推。表索引就是主键值，
   因此索引与行内容恒一致。

   返回 SaveResult：:db-def 的 [state] 已显式演进，:db 为新 Database，
   :entry 是该文档新 append 的 DiffEntry（ops 为空时 nil）。"
  [^DBDef dbdef {:keys [db row] :as params}]
  (guarded #(->SaveResult dbdef db nil [] [] %)
           (require-param! params :db "db")
           (require-param! params :row "row")
           (let [table    (require-param! params :table "table")
                 metadata (existing-param params :metadata {})
                 [db' data' row' pk-val changed?]
                 (save-row dbdef (:data-types db) (:data db) table row)]
             (if changed?
               (commit db' db data' metadata [row'] [pk-val])
               (->SaveResult db' db nil [row'] [pk-val] nil)))))

(defn delete
  "删除行。多态由 params 的 key 区分，不用名称差异或 arity：
     {:db ... :pred f}           谓词删除；:pred 显式 nil = 全部行
     {:db ... :primary-key pk}   按主键值删除（by-id 语义，已合并）
   :pred 与 :primary-key 恰好给一个，同时给或都不给记入 :error（避免误删全库）。
   :table 可选，给出时把选择器限定到单表（不给则跨表）。
   :metadata 默认 {}；:on-delete 支持 :cascade / :set-null / :set-default /
   :restrict，后三者回写子行引用值并向下传播。
   返回 SaveResult。"
  [^DBDef dbdef {:keys [db] :as params}]
  (guarded #(->SaveResult dbdef db nil [] [] %)
           (require-param! params :db "db")
           (let [metadata   (existing-param params :metadata {})
                 [data' rows ks] (delete-rows dbdef (:data db) params)]
             (commit dbdef db data' metadata rows ks))))

(defn transact
  "把多个写操作合成一条 DiffEntry。

   params: :db :ops（必填），:metadata 默认 {}。
   :ops 是操作描述向量，逐项在一个纯 fold 里累积，每次校验都基于**累积中
   的 data**（同批写入的父行对子行可见），最后一次 d/db-update。
   操作描述：
     {:op :save   :table t :row r}
     {:op :delete :table t :pred f | :primary-key pk}   ; :table 可选，限定单表

   事务边界 = 一条 DiffEntry = 一条 AOF 条目；中间状态从未离开纯函数，
   不存在旧 rdb 的 swap! 嵌套重试问题。ops 全为空变化时 :entry 为 nil。
   返回 SaveResult，:rows / :keys 为本次所有操作的累计。"
  [^DBDef dbdef {:keys [db] :as params}]
  (guarded #(->SaveResult dbdef db nil [] [] %)
           (require-param! params :db "db")
           (let [ops      (require-param! params :ops "ops")
                 metadata (existing-param params :metadata {})
                 _        (when-not (vector? ops)
                            (throw (ex-info ":ops must be a vector" {:ops ops})))
                 acc      (reduce
                            (fn [acc {:keys [op table row] :as desc}]
                              (when-not (map? desc)
                                (throw (ex-info "op must be a map" {:op desc})))
                              (case op
                                :save
                                (let [_ (require-param! desc :table "table")
                                      _ (require-param! desc :row "row")
                                      [dbdef' data' row' k _]
                                      (save-row (:dbdef acc) (:data-types db)
                                                (:data acc) table row)]
                                  (-> acc
                                      (assoc :dbdef dbdef' :data data')
                                      (update :rows conj row')
                                      (update :keys conj k)))

                                :delete
                                (let [[data' rows ks]
                                      (delete-rows (:dbdef acc) (:data acc)
                                                   (select-keys desc [:table :pred
                                                                      :primary-key]))]
                                  (-> acc
                                      (assoc :data data')
                                      (update :rows into rows)
                                      (update :keys into ks)))

                                (throw (ex-info "Unknown op" {:op op :desc desc}))))
                            {:dbdef dbdef :data (:data db) :rows [] :keys []}
                            ops)]
             (commit (:dbdef acc) db (:data acc) metadata
                     (:rows acc) (:keys acc)))))

;; ═══════════════════════════════════════════════════════════
;; 读（可从任意历史节点出发）
;; ═══════════════════════════════════════════════════════════

(defn- data-of
  "idx = :root 读根快照；idx 为整数读任意历史节点（d/data-at 纯函数，
  不移动 current-idx）；nil 取当前 :data。"
  [^Database db idx]
  (cond
    (= idx :root) (d/data-at db nil)
    (some? idx)   (d/data-at db idx)
    :else         (:data db)))

;; ── 派生索引（只在查询内现算，绝不落进 (:data db)）────────
(defn- build-indexes
  "对 DBDef 声明的 :indexes 在 data 快照上现算
   {[table col] {val [row ...]}}。索引是求值结果，不需要维护 ops。"
  [data ^DBDef dbdef]
  (reduce (fn [m td]
            (let [table (:table td)]
              (reduce (fn [m col]
                        (assoc m [table col]
                                 (group-by #(get % col)
                                           (vals (get-table data table)))))
                      m (:indexes td))))
          {} (table-defs dbdef)))

(defn- index-lookup [indexes table col val]
  (get (get indexes [table col]) val))

(defn- eq-candidates
  "单表查询且 :eq 命中某个已声明索引时，用派生索引缩小候选集；
   其余 :eq 列随后再过滤。返回 nil 表示没有可用索引。"
  [tds indexes eq]
  (when (and (map? eq) (seq eq) (= 1 (count tds)))
    (let [table (:table (first tds))
          hit   (first (filter (fn [[c _]] (contains? indexes [table c])) eq))]
      (when hit
        (filter (fn [r] (every? (fn [[k v]] (= (get r k) v)) eq))
                (index-lookup indexes table (first hit) (second hit)))))))

(defn- apply-query-options
  ":eq / :order-by / :limit / :select 依次作用到 rows。"
  [rows {:keys [eq order-by limit select]}]
  (let [rows (if (map? eq)
               (filter (fn [r] (every? (fn [[k v]] (= (get r k) v)) eq)) rows)
               rows)
        rows (vec rows)
        rows (cond
               (keyword? order-by) (vec (sort-by order-by rows))
               (ifn? order-by)     (vec (sort order-by rows))
               :else               rows)
        rows (if (and (number? limit) (>= limit 0))
               (vec (take limit rows)) rows)
        rows (cond
               (coll? select) (mapv #(select-keys % select) rows)
               (ifn? select)  (mapv select rows)
               :else          rows)]
    rows))

(defn query
  "查询行。多态由 params 的 key 区分，不用名称差异或 arity：
     {:db ... :pred f}           谓词查询
     {:db ... :primary-key pk}   按主键值查询（by-id 语义，已合并）
     {:db ...}                   全部行
   :pred 与 :primary-key 至多给一个（同时给记入 :error）；:pred 显式 nil = 全部。
   :idx 可选，:root / entry idx 时从任意历史节点派生（纯读，不移动游标）。
   :table 可选，限定单表；配合 :eq {col val} 可用 TableDef 的 :indexes
   现算派生索引加速。:order-by 为列名或比较函数，:limit 为整数，
   :select 为列向量或 (fn [row] v)。都不落盘、不改状态。
   返回 QueryResult。"
  [^DBDef dbdef {:keys [db pred primary-key] :as params}]
  (guarded #(->QueryResult [] %)
           (require-param! params :db "db")
           (let [has-pk?   (contains? params :primary-key)
                 has-pred? (contains? params :pred)
                 _         (when (and has-pk? has-pred?)
                             (throw (ex-info "query accepts at most one of :pred or :primary-key"
                                             {:available (vec (keys params))})))
                 idx       (existing-param params :idx nil)
                 data      (data-of db idx)
                 tds       (if-let [t (:table params)]
                             (if-let [td (get-in dbdef [:tables t])]
                               [td]
                               (throw (ex-info "Table not defined" {:table t})))
                             (table-defs dbdef))
                 indexes   (build-indexes data dbdef)
                 eq        (:eq params)
                 base      (if has-pk?
                             (vec (for [td tds
                                        :let [tbl (get-table data (:table td))]
                                        :when (contains? tbl primary-key)]
                                    (get tbl primary-key)))
                             (vec (mapcat (fn [td]
                                            (let [tbl (get-table data (:table td))]
                                              (if pred (filter pred (vals tbl)) (vals tbl))))
                                          tds)))
                 cand      (eq-candidates tds indexes eq)
                 ;; 只在「无选择器、基础集就是该表全行」时用索引候选替换全表扫描；
                 ;; 有 :pred / :primary-key 时不能替换，否则会丢掉选择器结果。
                 base'     (if (and (some? cand) (not has-pk?) (nil? pred))
                             cand
                             base)
                 rows      (apply-query-options base' params)]
             (->QueryResult rows nil))))

;; ═══════════════════════════════════════════════════════════
;; 关联查询（inner join / left join）
;; ═══════════════════════════════════════════════════════════

(defn- join-rows
  "inner / left join 的公共实现。两表与 :join-on / :merge 都由 params 给出，
   :idx 可选（:root / entry idx 时从任意历史节点派生）。纯读，不移动游标。"
  [^DBDef dbdef kind {:keys [db] :as params}]
  (guarded #(->QueryResult [] %)
           (require-param! params :db "db")
           (require-param! params :table-a "table-a")
           (require-param! params :table-b "table-b")
           (require-param! params :join-on "join-on")
           (require-param! params :merge "merge")
           (let [table-a  (:table-a params)
                 table-b  (:table-b params)
                 join-on  (:join-on params)
                 merge-fn (:merge params)
                 idx      (existing-param params :idx nil)
                 _        (when-not (instance? Database db)
                            (throw (ex-info ":db must be a Database" {:db db})))
                 _        (doseq [t [table-a table-b]]
                            (when-not (get-in dbdef [:tables t])
                              (throw (ex-info "Table not defined" {:table t}))))
                 _        (when-not (and (:local join-on) (:foreign join-on))
                            (throw (ex-info ":join-on needs :local and :foreign"
                                            {:join-on join-on})))
                 _        (when-not (ifn? merge-fn)
                            (throw (ex-info ":merge must be ifn?" {:merge merge-fn})))
                 data     (data-of db idx)
                 rows-a   (vec (vals (get-table data table-a)))
                 rows-b   (vec (vals (get-table data table-b)))
                 local    (:local join-on)
                 foreign  (:foreign join-on)
                 indexes  (build-indexes data dbdef)
                 matched  (fn [a]
                            (or (index-lookup indexes table-b foreign (get a local))
                                (filterv #(= (get a local) (get % foreign)) rows-b)))
                 rows     (if (= kind :left)
                            (vec (for [a rows-a
                                       b (or (seq (matched a)) [nil])]
                                   (merge-fn a b)))
                            (vec (for [a rows-a
                                       b (matched a)]
                                   (merge-fn a b))))]
             (->QueryResult rows nil))))

(defn inner-join
  "内连接两表，只保留两侧都有匹配的行。

   params: :db :table-a :table-b :join-on :merge（必填），另 :idx。
   :join-on 为 {:local :左表列 :foreign :右表列}；
   :merge 为 (fn [a b] result)，a/b 分别是两表的行。
   返回 QueryResult；错误写进 :error，不外抛。"
  [^DBDef dbdef params]
  (join-rows dbdef :inner params))

(defn left-join
  "左外连接两表：左表行全部保留，右表无匹配时 :merge 第二参数为 nil。
   右表多个匹配时各产出一行（与 inner-join 一致）。

   params 与 inner-join 相同。返回 QueryResult；错误写进 :error，不外抛。"
  [^DBDef dbdef params]
  (join-rows dbdef :left params))

;; ═══════════════════════════════════════════════════════════
;; 全快照体检
;; ═══════════════════════════════════════════════════════════

(defn validate-db
  "对整个 data 快照跑「两处约束」的全部检查，返回 ValidationResult。

   params: :db（必填），另 :idx 可从任意历史节点派生。
   不改状态、不写 entry、不外抛：每行的违规收集进 :errors
   （[{:table :path :message :data} ...]），空向量表示全库自洽。
   只有 API 本身失败（如缺 :db）才占 :error。

   这是 diff-at 的 identical? 短路盲区与外部注入数据的正式体检入口，
   适合 load-db 之后 / pack 之前 / 导入外部数据时调用。"
  [^DBDef dbdef {:keys [db] :as params}]
  (guarded #(->ValidationResult [] %)
           (require-param! params :db "db")
           (let [data   (data-of db (existing-param params :idx nil))
                 dts    (:data-types db)
                 errors (vec
                          (mapcat
                            (fn [td]
                              (let [table (:table td)]
                                (mapcat
                                  (fn [[k row]]
                                    (try
                                      (validate-row! dts td data row)
                                      nil
                                      (catch clojure.lang.ExceptionInfo e
                                        [{:table   table
                                          :path    [k]
                                          :message (.getMessage e)
                                          :data    (ex-data e)}])))
                                  (get-table data table))))
                            (table-defs dbdef)))]
             (->ValidationResult errors nil))))
