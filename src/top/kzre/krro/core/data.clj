(ns top.kzre.krro.core.data
  "项目数据差分求值内核。

   ## 定位

   Clojure 侧退化为 `IDiff` 框架的实现者：只保留 diff 求值纯函数与值树
   边界转换；ops 的结构应用下沉到 krro-core 的 Java 结构应用器
   `DataItemDiffImpl`，不再定义协议、record，也不持有任何内存态。

   原三个 record 的全部语义已上提到 krro-core 的 Java 契约：
     DiffEntry    → top.kzre.krro.core.data.DBTransform
     DiffHistory → top.kzre.krro.core.data.DBHistoryForest（DBManager 历史树林）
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
   value->data 把容器展开成 Clojure 持久化容器供 diff-at 递归（唯一一次
   显式转换）；->value 只在返回方向把裸叶子包回 DataItem，容器保持
   PersistentMap / PersistentVector 原实现，不做 List→List / Map→Map
   的同形态拷贝。

   ## diff 与 ops

   diff-at 递归求 old → new，产出封闭 Java 类型 Oplog 的向量；Oplog 同时
   是内存执行形态与盘形态。求出的 ops 直接交给 Databases/wrapDataItemDiff 包装成
   DataItemDiff（Java 侧 DataItemDiffImpl 唯一实现）：排序、正/反向、根
   路径分派、DIFF 的 DataDiff.apply/undo、值树包装全在 Java 一份里完成；
   typeKey 只作落盘序列化标识。Clojure 的 PersistentMap / PersistentVector
   本就实现 java.util.Map / java.util.List，无需任何容器类型转换。

   ## 对外接口（Java，同包）

   Databases 是唯一门面，用 RT.var 保留出本 ns 的 db-diff-spec；本 ns 绑定的
   Databases$DatabaseDiffSpec 只有 diff(old, next) 一个方法：求二元变换，返回
   DataItemDiff 接口表达的对象。DatabaseDiff 是数据库级契约标记，只在
   Databases/createDatabaseDiff 这一门面暴露点返回；ops 被包装在 DataItemDiff
   后面，不再
   作为裸列表跨桥暴露；求值走 apply、反向走 inverse、无变化走 isEmpty，
   getOps 只供履约面写盘编码。高频判定与物化走 Databases/isProxy /
   Databases/realize，不经过 Clojure 函数或宏。

   IDiff / DataDiff / IDataType / IProxy / Oplog / DataItem 均为封闭 Java
   类型集；krro-platform 只做实现，Clojure 对插件化架构无感。"
  (:import (java.util List)
           [top.kzre.krro.core.data DataDiff DataItem DataItemDiff DatabaseDiff DataKind DataTypeRegistry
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
;; op 的 old/new 顶层是 DataItem，容器项用 MAP / VECTOR 标注「非叶子」，其
;; 内部子项是合法值（DataItem 叶子或裸 java.util.Map / java.util.List 容器），
;; 由 ->data-item / value->data 在值树边界做一次显式转换。应用语义（按
;; .getKind 分派、根路径整体替换、DIFF 不做字节往返、typeKey 只作落盘标识）
;; 归 Java 结构应用器，本 ns 不再重复实现。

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
;; 容器子项仍是合法值，递归；绝不把每个子项强行包成 DataItem。Clojure 容器
;; 已实现这两个接口，因此 ->value 的回来方向只换叶子、不换容器实现。
(declare value->data)

(defn- java-map->clj [^java.util.Map m]
  (into {} (map (fn [^java.util.Map$Entry e]
                  [(.getKey e) (value->data (.getValue e))])
                (seq (.entrySet m)))))

(defn- ->value
  "Clojure 内存树 → 合法值树。容器分支不做实现转换：PersistentMap /
   PersistentVector 本就实现 java.util.Map / java.util.List，直接用持久化
   assoc / mapv 原地重建，只把裸叶子包成 DataItem；容器自身仍是裸容器糖，
   不再拷成 LinkedHashMap / ArrayList 多做一层对象构造。"
  [data-types v]
  (cond
    (map? v)    (reduce-kv (fn [m k x] (assoc m k (->value data-types x))) v v)
    (vector? v) (mapv #(->value data-types %) v)
    (scalar? v) (DataItem/scalar v)
    (or (Databases/isProxy v) (some? (data-type-for data-types v)))
                 (DataItem/instance v)
    :else        (throw (ex-info "Invalid value in data tree"
                                 {:value v :value-class (some-> v class)}))))

;; 顶层（Oplog 的 oldItem / newItem、checkpoint root、seed）签名固定为 DataItem：
;; 容器用 DataKind.MAP / VECTOR 标注「非叶子项」，内部子项由 ->value 递归。
;; ->value 交回的是 Clojure 持久化容器，instance? java.util.Map / List 判据
;; 因接口实现自然成立，无需再转成 Java 容器。
(defn- ->data-item [data-types v]
  (let [x (->value data-types v)]
    (cond
      (instance? java.util.Map x) (DataItem/map x)
      (instance? List x) (DataItem/vector x)
      :else x)))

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
    (instance? java.util.Map v) (java-map->clj v)
    (instance? List v) (mapv value->data v)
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
;; krro-core 门面注入：Clojure 只计算 diff，应用器归 Java
;; ══════════════════════════════════════════

;; Databases 是 krro-core 的唯一门面，用 RT.var 保留出本 ns 的 db-diff-spec。
;; Clojure 侧在此绑定 Databases$DatabaseDiffSpec 的唯一方法 diff(old, next)：
;; 用 diff-at 求出封闭 ops 后，直接交给 Databases/wrapDataItemDiff 包装成 DataItemDiff。
;; 结构应用（排序、正/反向、根路径分派、值树包装）只有一份实现，在
;; top.kzre.krro.core.data.DataItemDiffImpl，本 ns 不再 reify 两个 diff 对象、
;; 不再做容器类型转换——PersistentMap / PersistentVector 本身已实现
;; java.util.Map / java.util.List，Oplog 的 path 向量亦可直接作为
;; List<Oplog> 的参数，无需任何中间转换。
;;
;; 三个 defrecord 早已不是跨桥入口：数据库根只是 DataItem，状态迁移统一走
;; apply / inverse；Checkpoint / Commit / origin 的权威链与 HEAD 归 DBManager。

(def db-diff-spec
  "Databases 门面经 RT.var(\"top.kzre.krro.core.data\", \"db-diff-spec\") 取用。
   由本命名空间加载时绑定；装配层也可用 Databases/setDatabaseDiffSpec 换实现。
   SPI 只有 diff(old, next) 一个方法：Clojure 负责计算结构差分，返回 core 的
   Java 结构应用器（同时满足 DataItemDiff 与 DatabaseDiff 契约标记），不再
   作为裸 List<Oplog> 跨桥暴露。"
  (reify Databases$DatabaseDiffSpec
    (diff [_ types old next]
      (let [^List ops
            (diff-at types [] (value->data old) (value->data next))]
        (Databases/wrapDataItemDiff types ops)))))
