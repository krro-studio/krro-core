(ns top.kzre.krro.core.data
  "项目数据差分求值内核。

   ## 定位

   Clojure 侧退化为 `IDiff` 框架的实现者：只保留 diff 求值与 ops
   应用的纯函数，不再定义协议、record，也不持有任何内存态。

   原三个 record 的全部语义已上提到 krro-core 的 Java 契约：
     DiffEntry    → top.kzre.krro.core.data.DBTransform
     DiffHistory → top.kzre.krro.core.data.DBHistoryTree（DBManager 历史树林）
     Database     → top.kzre.krro.core.data.DBSession
                    （getCurrent / getCheckpoint / getHistory / getTip）

   DBSession 是内存态的唯一持有者，统一入口（节点跳转 jump）；它经 Databases.createSession(id)
   取得，只传 id，每次创建一个实例。多个实例经 DBFlyweight 共享同一份当前
   状态（DBMemoryState），用 version 做乐观锁 CAS；没有实例存在就释放
   Flyweight，不永久占据内存。内存态与权威盘不必同步：对外同步接口、内部
   异步串行刷盘。DBManager 只认 idx / parentIdx / ops / metadata 的权威链。

   ## 数据模型

   Clojure 内存树是 DataItem 值树的展开形态：一棵普通 map/vector 树，叶子：
     1. 标量：nil / boolean / number / string / keyword / symbol / char
              / UUID / Date / URI
     2. 已注册的 IDataType 实例：由 DataTypeRegistry.typeFor 按 class 判定
     3. IProxy 代理：磁盘延迟加载的 IDataType 实例

   合法值 = DataItem 叶子 + 裸 java.util.Map / java.util.List 容器（糖，
   减少对象构造）；顶层签名固定为 DataItem，四态 DataKind 缺一即不充分。
   ->value / value->data 只在值树边界做一次显式转换。

   ## diff 与 ops

   diff-at 递归求 old → new，产出封闭 Java 类型 Oplog 的向量；Oplog 同时
   是内存执行形态与盘形态：op-apply 按 .getKind 分派，path = [] 表示整棵
   树的根替换（REPLACE / DIFF），必须显式整体替换，不能委托 assoc-in /
   update-in（空 path 会以 nil 为 key 写一层 map）；DIFF 直接取 .getDiff()
   拿 DataDiff 走 .apply / .undo，不做字节往返；typeKey 只作落盘序列化标识。
   forward 全序由 sort-ops-forward 保证，backward 严格逆序。

   ## 对外接口（Java，同包）

   Databases 是唯一门面，用 RT.var 保留出本 ns 的 db-diff-spec；本 ns 绑定
   Databases$DatabaseDiffSpec，供能 createDatabaseDiff / createDataItemDiff
   （两个 Diff 接口的 Clojure 实现）、Session 内求 diff、以及 ops 的单步
   应用 applyOps。高频判定与物化走 Databases/isProxy / Databases/realize，
   不经过 Clojure 函数或宏。

   IDiff / DataDiff / IDataType / IProxy / Oplog / DataItem 均为封闭 Java
   类型集；krro-platform 只做实现，Clojure 对插件化架构无感。"
  (:import [top.kzre.krro.core.data DataDiff DataItem DataItemDiff DatabaseDiff DataKind DataTypeRegistry
          Databases Databases$DatabaseDiffSpec IDataType IProxy Oplog]))

;; ══════════════════════════════════════════
;; 对外接口（Java，同包：IDiff / DataDiff / IDataType / IProxy）
;; ══════════════════════════════════════════

;; 用户实现 IDataType<T> 注册自定义叶子类型；diff() 返回 DataDiff<T>，
;; 内部持有两个互逆的 IDiff<T>。Clojure 侧不再定义任何协议或 record，
;; 高频判定走 Databases/isProxy，不经过 Clojure 函数或宏。

;; ══════════════════════════════════════════
;; Op 值形态（Java Oplog，封闭类型集）
;; ══════════════════════════════════════════

;; ops 是 Java Oplog 实例的向量，不再有 Clojure 协议、record 或 EDN op map：
;;   (Oplog/insert  path (->data-item v))
;;   (Oplog/delete  path (->data-item v))
;;   (Oplog/replace path (->data-item old) (->data-item new))
;;   (Oplog/diff    path typeKey <DataDiff 实例>)
;; Oplog 同时是内存执行形态与盘形态：op-apply 按 .getKind 分派，:diff 直接取
;; .getDiff() 拿 DataDiff 走 .apply / .undo，不做字节往返；typeKey 只作落盘
;; 序列化标识，内存执行不读取它。op 的 old/new 顶层是 DataItem，容器项用
;; MAP / VECTOR 标注「非叶子」，其内部子项是合法值（DataItem 叶子或裸
;; java.util.Map / java.util.List 容器），由 ->data-item / value->data
;; 在值树边界做一次显式转换。

(defn- dissoc-in
  "删掉 path 处的值，兼容 map 与 vector 父容器。
   `dissoc` 对 vector 会抛 ClassCastException；`update-in` 在空 path 上
   会写入一个 nil key，两者都要避开。vector 分支只用于尾部连续删除，
   由 op 排序保证按 index 降序应用。"
  [data path]
  (let [pp     (butlast path)
        k      (last path)
        parent (if (seq pp) (get-in data pp) data)]
    (if (vector? parent)
      (let [v (into (subvec parent 0 k) (subvec parent (inc k)))]
        (if (seq pp) (assoc-in data pp v) v))
      (if (seq pp)
        (update-in data pp dissoc k)
        (dissoc data k)))))

;; ══════════════════════════════════════════
;; 内部辅助
;; ══════════════════════════════════════════

;; 代理判定与物化入口下沉到 krro-core 的 Java 静态方法 Databases/isProxy /
;; Databases/realize：高频路径不走 Clojure 函数或宏，判定与接口调用由 JVM 内联。

(defn- data-type-for [^DataTypeRegistry data-types inst]
  (when (some? inst) (.typeFor data-types inst)))

(defn- scalar? [x]
  (or (nil? x) (boolean? x) (number? x) (string? x) (keyword? x)
      (symbol? x) (char? x)
      (instance? java.util.UUID x)
      (instance? java.util.Date x)
      (instance? java.net.URI x)))

(defn- valid-value? [data-types v]
  (or (scalar? v)
      (some? (data-type-for data-types v))
      (map? v)
      (vector? v)))

(defn- assert-valid-value! [data-types path realized orig]
  (when-not (valid-value? data-types realized)
    (throw (ex-info (str "Invalid value in data tree: "
                         "must be scalar, registered IDataType, map, or vector")
                    {:path path :value orig
                     :value-class (some-> realized class)}))))

;; DataItem 是跨桥的封闭 Java 值形态；Clojure 内存树是它的展开形态。
;; 两个方向只在「产出 op」与「应用 op」发生，diff 递归内部不走这两层。
;; 合法值 = DataItem 叶子 + 裸 java.util.Map / java.util.List 容器（非叶子项）。
;; 容器子项仍是合法值，递归；绝不把每个子项强行包成 DataItem。
(declare value->data)

(defn- java-map->clj [^java.util.Map m]
  (into {} (map (fn [^java.util.Map$Entry e]
                  [(.getKey e) (value->data (.getValue e))])
                (seq (.entrySet m)))))

(defn- ->value [data-types v]
  (cond
    (map? v)
    (let [m (java.util.LinkedHashMap.)]
      (doseq [[k x] v]
        (.put ^java.util.Map m k (->value data-types x)))
      m)
    (vector? v)
    (let [l (java.util.ArrayList.)]
      (doseq [x v]
        (.add ^java.util.List l (->value data-types x)))
      l)
    (scalar? v) (DataItem/scalar v)
    (or (Databases/isProxy v) (some? (data-type-for data-types v)))
                 (DataItem/instance v)
    :else        (throw (ex-info "Invalid value in data tree"
                                 {:value v :value-class (some-> v class)}))))

;; 顶层（Oplog 的 oldItem / newItem、checkpoint root、seed）签名固定为 DataItem：
;; 容器用 DataKind.MAP / VECTOR 标注「非叶子项」，内部子项由 ->value 递归。
(defn- ->data-item [data-types v]
  (let [x (->value data-types v)]
    (cond
      (instance? java.util.Map x)  (DataItem/map x)
      (instance? java.util.List x) (DataItem/vector x)
      :else                        x)))

(defn- value->data [v]
  (cond
    (nil? v) nil
    (instance? DataItem v)
    (let [^DataItem it v
          d (.getData it)]
      (condp = (.getKind it)
        DataKind/EDN_SCALAR d
        DataKind/INSTANCE   d
        DataKind/MAP        (java-map->clj d)
        DataKind/VECTOR     (mapv value->data d)
        (throw (ex-info "Unknown DataKind" {:kind (.getKind it)}))))
    (instance? java.util.Map v)  (java-map->clj v)
    (instance? java.util.List v) (mapv value->data v)
    :else (throw (ex-info "Invalid value"
                          {:value v :value-class (some-> v class)}))))

;; ══════════════════════════════════════════
;; 递归 diff
;; ══════════════════════════════════════════

(defn- diff-at
  "递归计算 old → new 的差异，返回封闭 Java 类型 Oplog 的向量。

   ## 骨架分派

   1. `(identical? old new)` → 返回 []
   2. map & map       → 逐 key 递归
   3. vector & vector → 逐 index 递归
   4. 其他（叶子 / 混合容器）→ 叶子分支

   ## 叶子分支的完整枚举

   记 o* = (Databases/realize old)，n* = (Databases/realize new)。

   情况 | o* 与 n* 的形态                                   | 结果
   -----|--------------------------------------------------|----------------
    1   | 两边 class 相同且都已注册                        | :diff
    2   | 两边已注册但 class 不同                          | :replace
    3   | 一边已注册、另一边是标量                         | :replace
    4   | 一边已注册、另一边未注册非标量                   | 抛异常
    5   | 一边容器、另一边非容器                           | :replace
    6   | 两边都是标量                                     | :replace
    7   | 一边标量、另一边未注册非标量                     | 抛异常
    8   | 两边都是未注册非标量                             | 抛异常"
  [data-types path old new]
  (cond
    (identical? old new) []

    (and (map? old) (map? new))
    (vec (mapcat
           (fn [k]
             (let [p   (vec (conj path k))
                   ho? (contains? old k)
                   hn? (contains? new k)]
               (cond
                 (and ho? hn?) (diff-at data-types p (get old k) (get new k))
                 hn?           [(Oplog/insert p (->data-item data-types (get new k)))]
                 ho?           [(Oplog/delete p (->data-item data-types (get old k)))])))
           ;; distinct 保留顺序：ops 序列确定，便于 AOF 校验与回放
           (distinct (concat (keys old) (keys new)))))

    (and (vector? old) (vector? new))
    (vec (mapcat
           (fn [i]
             (let [p   (vec (conj path i))
                   ho? (< i (count old))
                   hn? (< i (count new))]
               (cond
                 (and ho? hn?) (diff-at data-types p (nth old i) (nth new i))
                 hn?           [(Oplog/insert p (->data-item data-types (nth new i)))]
                 ho?           [(Oplog/delete p (->data-item data-types (nth old i)))])))
           (range (max (count old) (count new)))))

    :else
    (let [o*   (Databases/realize old)
          n*   (Databases/realize new)
          o-dt (data-type-for data-types o*)
          n-dt (data-type-for data-types n*)]
      (cond
        (identical? o* n*) []

        (and o-dt n-dt (= (class o*) (class n*)))
        [(Oplog/diff (vec path)
                     (.typeKey ^IDataType o-dt)
                     (.diff ^IDataType o-dt o* n*))]

        :else
        (do
          (assert-valid-value! data-types path o* old)
          (assert-valid-value! data-types path n* new)
          [(Oplog/replace (vec path)
                          (->data-item data-types old)
                          (->data-item data-types new))])))))

;; ══════════════════════════════════════════
;; Ops 应用顺序
;; ══════════════════════════════════════════

;; forward 的全序：浅层先（否则浅层 Insert 会覆盖深层已建内容）→
;; :remove 先于 :replace/:diff 先于 :insert → :remove 按 index 降序、
;; :insert 按 index 升序（diff-at 对同层按生成顺序产出 index 升序）。
;; backward 必须是 forward 的严格逆序，才能保证互逆变换。
(defn- cmp-key [x y]
  (if (and (number? x) (number? y))
    (compare x y)
    (compare (pr-str x) (pr-str y))))   ; 混合类型 key 不抛 ClassCastException

(defn- cmp-path [p q]
  (loop [a (seq p) b (seq q)]
    (cond
      (and (nil? a) (nil? b)) 0
      (nil? a)               -1
      (nil? b)                1
      :else (let [c (cmp-key (first a) (first b))]
              (if (zero? c) (recur (next a) (next b)) c)))))

(defn- op-category [^Oplog op]
  (case (.getValue (.getKind op))
    1 0                                          ; DELETE = :remove
    0 2                                          ; INSERT = :insert
    1))                                          ; REPLACE / DIFF

(defn- op-compare [a b]
  (let [pa (.getPath ^Oplog a) pb (.getPath ^Oplog b)
        ca (op-category a) cb (op-category b)
        d  (compare (count pa) (count pb))]       ; 深度升序
    (if (not (zero? d))
      d
      (let [c (compare ca cb)]
        (if (not (zero? c))
          c
          (let [p (cmp-path pa pb)]
            (if (= ca 0) (- p) p)))))))           ; :remove 组反转 index 序

(defn- sort-ops-forward [ops] (sort op-compare ops))

;; 落盘/读盘时按 typeKey 找回处理器由 Java 侧 DataTypeRegistry.getType(Keyword)
;; 负责；引擎的内存执行链不需要注册表。

(defn- op-apply
  "单条 op 的正向/反向应用，按 Oplog.Kind 分派。op 是 Java Oplog 实例；
   DIFF 直接持有 DataDiff 对象，应用时 .apply / .undo，不做字节往返。
   typeKey 只为落盘序列化标识服务，内存执行不读取它。

   path 为空表示整棵树的根替换：diff-at 的叶子分支在顶层命中时会产出
   REPLACE / DIFF 且 path = []。Clojure 的 assoc-in / update-in 对空 path
   会以 nil 为 key 写一层 map（在标量根上直接 ClassCastException），
   dissoc-in 亦无定义，故根路径必须显式分派，不能委托给 *-in 家族。"
  [data op forward?]
  (let [p       (.getPath ^Oplog op)
        root?   (empty? p)
        set-at  (fn [v] (if root? v (assoc-in data p v)))
        del-at  (fn []
                  (if root?
                    (throw (ex-info "根路径不允许 DELETE / 反向 INSERT"
                                    {:op op}))
                    (dissoc-in data p)))
        upd-at  (fn [f] (if root? (f data) (update-in data p f)))]
    (case (.getValue (.getKind ^Oplog op))
      0 (if forward?                                    ; INSERT
          (set-at (value->data (.getNewItem ^Oplog op)))
          (del-at))
      1 (if forward?                                    ; DELETE
          (del-at)
          (set-at (value->data (.getOldItem ^Oplog op))))
      2 (set-at                                         ; REPLACE
          (value->data (if forward?
                         (.getNewItem ^Oplog op)
                         (.getOldItem ^Oplog op))))
      3 (let [^DataDiff dd (.getDiff ^Oplog op)]         ; DIFF
          (upd-at #(if forward?
                     (.apply dd (Databases/realize %))
                     (.undo dd (Databases/realize %))))))))

(defn- apply-ops-forward [data ops]
  (reduce (fn [d op] (op-apply d op true))
          data (sort-ops-forward ops)))

(defn- apply-ops-backward [data ops]
  (reduce (fn [d op] (op-apply d op false))
          data
          (reverse (sort-ops-forward ops))))

;; ══════════════════════════════════════════
;; krro-core 门面注入：Clojure 逻辑退化为 IDiff 实现
;; ══════════════════════════════════════════

;; Databases 是 krro-core 的唯一门面，用 RT.var 保留出本 ns 的 db-diff-spec。
;; Clojure 侧在此绑定 Databases$DatabaseDiffSpec；Java / Kotlin 侧只经
;; Databases/createDatabaseDiff / createDataItemDiff 取得 IDiff<DataItem> 实现，
;; 不认识 Clojure record、协议或具体类。三个 defrecord 因此不再是跨桥入口：
;; 数据库根只是 DataItem，状态迁移统一走 DatabaseDiff / DataItemDiff 的 apply。
;; 权威链（idx / parentIdx）、当前 tip、checkpoint 与 transforms 归 DBManager，
;; Clojure 侧只负责「如何计算 diff」与「如何单步应用 ops」。

(defn- wrap-value
  "把 apply 后的 Clojure 树包装回合法值树。来源树与 ops 都出自引擎，
   故非标量一律是合法叶子（IProxy 或已注册实例），无需类型集再判定。
   容器仍是裸 java.util.Map / List 的糖，不额外构造 DataItem。"
  [v]
  (cond
    (map? v)
    (let [m (java.util.LinkedHashMap.)]
      (doseq [[k x] v] (.put ^java.util.Map m k (wrap-value x)))
      m)
    (vector? v)
    (let [l (java.util.ArrayList.)]
      (doseq [x v] (.add ^java.util.List l (wrap-value x)))
      l)
    (scalar? v) (DataItem/scalar v)
    :else       (DataItem/instance v)))

(defn- wrap-item
  "顶层签名固定为 DataItem：容器项由 MAP / VECTOR 标注「非叶子项」。"
  [v]
  (let [x (wrap-value v)]
    (cond
      (instance? java.util.Map x)  (DataItem/map x)
      (instance? java.util.List x) (DataItem/vector x)
      :else                        x)))

(defn- apply-ops-to-item
  [ops forward? item]
  (wrap-item
    ((if forward? apply-ops-forward apply-ops-backward)
      (value->data item) ops)))

(defn- database-diff [ops]
  (reify DatabaseDiff
    (apply [_ item] (apply-ops-to-item ops true item))))

(defn- data-item-diff [ops]
  (reify DataItemDiff
    (apply [_ item] (apply-ops-to-item ops true item))))

(defn- diff-items [types items]
  (let [[old new] (seq items)]
    (diff-at types []
             (value->data old)
             (value->data new))))

(def db-diff-spec
  "Databases 门面经 RT.var(\"top.kzre.krro.core.data\", \"db-diff-spec\") 取用。
   由本命名空间加载时绑定；装配层也可用 Databases/setDatabaseDiffSpec 换实现。"
  (reify Databases$DatabaseDiffSpec
    (createDatabaseDiff [_ types items]
      (database-diff (diff-items types items)))
    (createDataItemDiff [_ types items]
      (data-item-diff (diff-items types items)))
    ;; Session 内求 diff 的供能点：old → next 的封闭 ops 列表。
    (diff [_ types items] (diff-items types items))
    ;; DBSession 单步重建 / 提交推进的供能点：ops 排序由 apply-ops-* 负责，
    ;; base 不被修改，结果重新包装成顶层 DataItem。
    (applyOps [_ types ops forward? base]
      (apply-ops-to-item ops forward? base))))
