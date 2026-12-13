(ns top.kzre.krro.core.data
  "项目数据差分引擎。

   ## 数据模型

   `data` 是一棵普通 Clojure map/vector 树，叶子可以是：
     1. 标量：nil / boolean / number / string / keyword / symbol / char
              / UUID / Date / URI
     2. 已注册的 IDataType 实例：由 `DataTypeRegistry.typeFor` 按 class 判定
     3. IProxy 代理：表示磁盘延迟加载的 IDataType 实例

   不允许出现其他形态，否则 `diff-at` 在叶子校验处抛异常。

   ## 历史模型（append-only undo-tree）

   `DiffHistory` 是一棵以 entries 顺序追加、parent-idx 指向父节点的树：
     :entries     PersistentVector<DiffEntry>            ; append-only，永不截断
     :children    {parent-idx-or-nil [child-idx ...]}    ; 派生索引，升序
     :current-idx int-or-nil                             ; 当前节点；nil = 根

   DiffEntry 的 metadata 是应用层整包传入的 map，引擎不解释内容、不校验、
   不补充字段，也不生成时间戳。

   ### 移动与构造

   - `make-db`:   创建空历史的 db，:data-types 直接持有 Java DataTypeRegistry
   - `db-update`: 在指定节点（默认 current）处追加新 child，current 移到该 child
      - `[db new-data]` / `[db new-data metadata]`：在 current 处追加
      - `[db parent-idx new-data metadata]`：在任意节点处开分支
      - metadata 省略时取 {}；ops 为空时返回 db 本身
   - `db-undo`:   current 移到 parent（反向应用 current entry）
   - `db-redo`:   current 移到某个 child（正向应用该 child entry）
      - 无参数：选最新 child（索引最大）
      - 带 target-idx：选指定 child，须是 current 的直接 child
   - `db-jump`:   跳到任意 entry，内部通过 undo 到 LCA 再 redo 到 target
   - `load-db`:   从 root-data 与 AOF 条目序列重建 db

   ### 分支浏览

   - `branches-at` / `branches`: 列出任意节点的 child，供 UI 选择 db-redo 目标
   - `path-between` / `lca-idx`: 任意两节点间的单步重建计划，供 UI 预演

   ## 读写分层（核心不变量）

   `(:data db)` 恒等于 `(:current-idx (:diff-history db))` 对应节点的重建结果。

   所有 data 变换只有两个原子，且都是单步：
     - `step-undo`：沿 parent 边反向应用一条 entry
     - `step-redo`：沿 child 边正向应用一条 entry
   即「重建只能单步走」。任何跨节点的 data 获取，都是把这两个原子沿 LCA
   路径串起来（`apply-steps`），不引入跳跃式重建、不缓存快照。

   「读」一律显式指定起点，`current-idx` 只是默认参数：
     - `data-between` : 任意起点 → 任意目标，纯函数，不修改 db
     - `data-at`      : 起点取 current-idx 的语法糖
     - `branches-at` / `history-path-at` / `children-of` / `entry-at`
                      : 任意节点查询
   写 API（`db-update` / `db-undo` / `db-redo` / `db-jump`）
   只是「读 + 移动 current-idx」。

   ## 与磁盘 AOF 的对齐

   entries append-only，与磁盘 AOF 条目一一对应，每条 DiffEntry 的 metadata
   随条目原样落盘。`load-db` 按磁盘 entry 序列重建 entries/children，但 data
   只能沿 root → current 逐条 `step-redo` 重建：AOF 中可能含分支条目（undo 后
   另开分支），顺序 apply 所有 ops 会得到错误状态。
   undo 不跨会话；加载时 current-idx = (dec (count entries))，即最新一条
   entry 所在分支应用后的状态。

   ops 是封闭 Java 类型 `Oplog` 的向量，按 `Oplog.Kind` 用 case 分派；
   `Oplog` 同时是内存执行形态与盘形态，其 old/new 项是 `DataItem` 值树。
   内存态的 DIFF 直接持有 `DataDiff` 对象，应用时 `.apply` / `.undo`，不做
   序列化往返；只有落盘与读盘边界才由 `IDataType` 的流方法写实例与差分。
   于是整条 AOF 条目只由「封闭 Java 值 + IDataType 约定的字节」组成，
   重建方无需认识任何 Clojure record 类或协议。

   ## 对外接口（Java）

   IDiff<T> / DataDiff<T> / IDataType<T> / IProxy<T> 均为 Java 类型，位于同包
   `top.kzre.krro.core.data`。Clojure 侧不再定义协议与 DataDiff 记录：
     - `(:data-types db)` 是 `DataTypeRegistry` 实例，按 `typeFor(Object)`
       查 class、按 `getType(Keyword)` 查序列化标识，引擎不自建索引
     - 序列化类型标识取 `IDataType.typeKey()` 返回的 Keyword
     - 叶子差分调用 `IDataType.diff(old, next)`，返回 `DataDiff<T>`
     - 正向/反向应用调用 `DataDiff.apply(t)` / `DataDiff.undo(t)`
     - `IDataType` 的 write/read 实例与差分走 InputStream / OutputStream，
       仅在落盘与读盘边界调用；引擎的内存执行链不触碰流
     - 代理判定用 `instance? IProxy`，物化调用 `IProxy.materialize()`
     - ops 用 `Oplog` 静态工厂构造，按 `(.getValue (.getKind op))` 分派

   `IOp` 协议与 EDN op map 均已消除，不再有 `op-path` /
   `apply-forward` / `apply-backward` 协议函数；op 的执行形态只是
   `case` 上的一组普通函数。"
  (:import [top.kzre.krro.core.data DataDiff DataItem DataKind DataTypeRegistry
          IDataType IProxy Oplog]))

;; ══════════════════════════════════════════
;; 对外接口（Java，同包：IDiff / DataDiff / IDataType / IProxy）
;; ══════════════════════════════════════════

;; 用户实现 IDataType<T> 注册自定义叶子类型；diff() 返回 DataDiff<T>，
;; 内部持有两个互逆的 IDiff<T>。引擎侧不再定义任何协议或 record，
;; 统一走 Java 方法调用与 instance? 判定。

(declare realize)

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
;; 序列化标识，内存执行不读取它。op 的 old/new 是 DataItem（封闭 Java 值树），
;; 由 ->data-item / item->value 在值树边界做一次显式转换。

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
;; Entry / History / Database
;; ══════════════════════════════════════════

(defrecord DiffEntry [parent-idx ops metadata])

(defrecord DiffHistory [entries children current-idx])

(defrecord Database [data-types data diff-history])

;; ══════════════════════════════════════════
;; 内部辅助
;; ══════════════════════════════════════════

(defn- proxy?  [x] (instance? IProxy x))
(defn- realize [x] (if (proxy? x) (.materialize ^IProxy x) x))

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

(defn- assert-idx! [entries idx]
  (when (and (some? idx) (not (< -1 idx (count entries))))
    (throw (ex-info "Entry index out of range"
                    {:idx idx :count (count entries)}))))

;; DataItem 是跨桥的封闭 Java 值形态；Clojure 内存树是它的展开形态。
;; 两个方向只在「产出 op」与「应用 op」发生，diff 递归内部不走这两层。
(defn- ->data-item [data-types v]
  (cond
    (map? v)     (DataItem/map (into {} (map (fn [[k x]] [k (->data-item data-types x)]) v)))
    (vector? v)  (DataItem/vector (mapv #(->data-item data-types %) v))
    (scalar? v)  (DataItem/scalar v)
    (or (proxy? v) (some? (data-type-for data-types v)))
                 (DataItem/instance v)
    :else        (throw (ex-info "Invalid value in data tree"
                                 {:value v :value-class (some-> v class)}))))

(defn- item->value [^DataItem it]
  (when (some? it)
    (let [d (.getData it)]
      (condp = (.getKind it)
        DataKind/EDN_SCALAR d
        DataKind/INSTANCE   d
        DataKind/MAP        (into {} (map (fn [^java.util.Map$Entry e]
                                            [(.getKey e) (item->value (.getValue e))])
                                          (seq d)))
        DataKind/VECTOR     (mapv item->value d)
        (throw (ex-info "Unknown DataKind" {:kind (.getKind it)}))))))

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

   记 o* = (realize old)，n* = (realize new)。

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
    (let [o*   (realize old)
          n*   (realize new)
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
   typeKey 只为落盘序列化标识服务，内存执行不读取它。"
  [data op forward?]
  (let [p (.getPath ^Oplog op)]
    (case (.getValue (.getKind ^Oplog op))
      0 (if forward?                                    ; INSERT
          (assoc-in data p (item->value (.getNewItem ^Oplog op)))
          (dissoc-in data p))
      1 (if forward?                                    ; DELETE
          (dissoc-in data p)
          (assoc-in data p (item->value (.getOldItem ^Oplog op))))
      2 (assoc-in data p                                ; REPLACE
                  (item->value (if forward?
                                 (.getNewItem ^Oplog op)
                                 (.getOldItem ^Oplog op))))
      3 (let [^DataDiff dd (.getDiff ^Oplog op)]         ; DIFF
          (update-in data p
            #(if forward?
               (.apply dd (realize %))
               (.undo dd (realize %))))))))

(defn- apply-ops-forward [data ops]
  (reduce (fn [d op] (op-apply d op true))
          data (sort-ops-forward ops)))

(defn- apply-ops-backward [data ops]
  (reduce (fn [d op] (op-apply d op false))
          data
          (reverse (sort-ops-forward ops))))

;; ══════════════════════════════════════════
;; DiffHistory 构造与「任意节点」查询（纯读）
;; ══════════════════════════════════════════

(defn empty-history [] (->DiffHistory [] {} nil))

(defn entry-at
  "任意节点的 DiffEntry；idx 为 nil（根）时返回 nil。"
  [^Database db idx]
  (let [entries (:entries (:diff-history db))]
    (assert-idx! entries idx)
    (when (some? idx) (nth entries idx))))

(defn current-entry
  "current-idx 对应的 DiffEntry；只是 entry-at 的特例。"
  [^Database db]
  (entry-at db (:current-idx (:diff-history db))))

(defn children-of
  "任意 parent（nil = 根）的直接 child 索引，升序。"
  [^Database db parent-idx]
  (get-in db [:diff-history :children parent-idx] []))

(defn parent-of
  "任意节点的 parent-idx（根节点返回 nil）。"
  [^Database db idx]
  (:parent-idx (entry-at db idx)))

(defn branches-at
  "任意节点的所有 child（可选的 redo 目标）。
   返回 [{:idx int :parent-idx int-or-nil :metadata any :op-count int} ...]，
   按追加顺序（idx 升序）。"
  [^Database db idx]
  (let [entries (get-in db [:diff-history :entries])]
    (assert-idx! entries idx)
    (mapv (fn [i]
            (let [e (nth entries i)]
              {:idx        i
               :parent-idx idx
               :metadata   (:metadata e)
               :op-count   (count (:ops e))}))
          (children-of db idx))))

(defn branches
  "当前节点的 children；等价于 (branches-at db current-idx)。"
  [^Database db]
  (branches-at db (:current-idx (:diff-history db))))

(defn history-path-at
  "根 → idx 的 entry 索引序列（nil 根返回 []）。"
  [^Database db idx]
  (let [entries (:entries (:diff-history db))]
    (assert-idx! entries idx)
    (loop [acc [] i idx]
      (if (nil? i)
        acc
        (recur (cons i acc) (:parent-idx (nth entries i)))))))

(defn history-path
  "根 → current-idx 的路径；等价于 (history-path-at db current-idx)。"
  [^Database db]
  (history-path-at db (:current-idx (:diff-history db))))

(defn subtree-idxs
  "任意节点的子树（不含节点自身；idx = nil 表示整棵树），按 idx 升序。"
  [^Database db idx]
  (let [children (:children (:diff-history db))]
    (loop [acc [] frontier [idx]]
      (if (empty? frontier)
        (vec (sort acc))
        (let [ks (vec (mapcat #(get children % []) frontier))]
          (recur (into acc ks) ks))))))

(defn tips
  "所有无 child 的节点（各分支末端），按 idx 升序。供 UI 快速跳转。"
  [^Database db]
  (let [{:keys [entries children]} (:diff-history db)]
    (->> (range (count entries))
         (remove #(seq (get children % [])))
         vec)))

;; ══════════════════════════════════════════
;; DiffHistory 内部移动（基于 current，属「写」）
;; ══════════════════════════════════════════

(defn- append-entry
  "在 parent-idx 处追加一条 entry；current-idx 移到新节点。
   parent 显式给出，不再隐式绑定 current。"
  [{:keys [entries children]} parent-idx ops metadata]
  (let [new-idx   (count entries)
        new-entry (->DiffEntry parent-idx ops metadata)]
    (->DiffHistory
      (conj entries new-entry)
      (update children parent-idx (fnil conj []) new-idx)
      new-idx)))

(defn- move-to-parent
  [{:keys [entries current-idx] :as h}]
  (when (nil? current-idx)
    (throw (ex-info "Nothing to undo" {})))
  (assoc h :current-idx (:parent-idx (nth entries current-idx))))

(defn- move-to-child
  "target-idx 为 nil 时选最新 child；否则须是 current 的直接 child。"
  [{:keys [children current-idx] :as h} target-idx]
  (let [child-idxs (get children current-idx [])]
    (when (empty? child-idxs)
      (throw (ex-info "Nothing to redo" {:current-idx current-idx})))
    (let [next-idx
          (cond
            (nil? target-idx) (peek child-idxs)

            (some #{target-idx} child-idxs) target-idx

            :else
            (throw (ex-info "Target is not a direct child of current node"
                            {:current-idx current-idx
                             :target      target-idx
                             :available   child-idxs})))]
      (assoc h :current-idx next-idx))))

;; ══════════════════════════════════════════
;; 单步原子（唯一合法的 data 变换原语）
;; ══════════════════════════════════════════

(defn- step-undo
  "沿 parent 边退一步：反向应用 idx 这一条 entry。"
  [entries data idx]
  (when (nil? idx)
    (throw (ex-info "Nothing to undo" {})))
  (apply-ops-backward data (:ops (nth entries idx))))

(defn- step-redo
  "沿 child 边进一步：正向应用 idx 这一条 entry。
   校验 idx 确实是 from-idx 的直接 child。"
  [entries data from-idx idx]
  (let [e (nth entries idx)]
    (when-not (= from-idx (:parent-idx e))
      (throw (ex-info "Not a direct child"
                      {:from from-idx :child idx :parent (:parent-idx e)})))
    (apply-ops-forward data (:ops e))))

(defn- walk-down [entries data from-idx idxs]
  (first
    (reduce (fn [[d cur] idx]
              [(step-redo entries d cur idx) idx])
            [data from-idx]
            idxs)))

;; ══════════════════════════════════════════
;; 任意起点 → 任意终点：路径规划（纯 history，不碰 data）
;; ══════════════════════════════════════════

(defn ancestors-vec
  "从 idx 到根的祖先序列（含 idx 自身，不含根之上的 nil）。"
  [entries idx]
  (assert-idx! entries idx)
  (loop [acc [] i idx]
    (if (nil? i)
      acc
      (recur (conj acc i) (:parent-idx (nth entries i))))))

(defn lca-idx
  "a 和 b 的最近公共祖先 idx；根（nil）也视为公共祖先。"
  [entries a b]
  (assert-idx! entries a)
  (assert-idx! entries b)
  (let [anc-a (set (ancestors-vec entries a))]
    (loop [i b]
      (cond
        (contains? anc-a i) i
        (nil? i)            nil
        :else               (recur (:parent-idx (nth entries i)))))))

(defn- path-up-idxs
  "从 idx 到 ancestor（不含）的 idx 序列，按 undo 应用顺序（idx 在前）。"
  [entries idx ancestor]
  (loop [acc [] i idx]
    (cond
      (= i ancestor) acc
      (nil? i)       (throw (ex-info "Not a descendant"
                                     {:idx idx :ancestor ancestor}))
      :else          (recur (conj acc i) (:parent-idx (nth entries i))))))

(defn- path-down-idxs
  "从 ancestor 到 target（不含 ancestor）的 idx 序列，按 redo 应用顺序（顶层在前）。"
  [entries ancestor target]
  (loop [acc [] i target]
    (cond
      (= i ancestor) acc
      (nil? i)       (throw (ex-info "Not a descendant"
                                     {:ancestor ancestor :target target}))
      :else          (recur (cons i acc) (:parent-idx (nth entries i))))))

(defn path-between
  "任意 from → 任意 to 的单步计划：{:lca :up :down}。
   up 按 undo 应用顺序（近→远），down 按 redo 应用顺序（顶层在前）。
   纯 history 计算，可用于 UI 预览「跳过去要应用哪些 ops」。"
  [^Database db from-idx to-idx]
  (let [entries (:entries (:diff-history db))]
    (assert-idx! entries from-idx)
    (assert-idx! entries to-idx)
    (let [lca (lca-idx entries from-idx to-idx)]
      {:lca  lca
       :up   (if (some? from-idx) (path-up-idxs entries from-idx lca) [])
       :down (if (some? to-idx)   (path-down-idxs entries lca to-idx) [])})))

(defn apply-steps
  "把单步计划应用到 data。只调用 step-undo / step-redo，逐条单步走；
   这是「重建只能单步走」的唯一执行入口。ops 里的 :diff 自带 DataDiff
   对象，故不需要注册表，也不发生序列化。"
  [entries data {:keys [lca up down]}]
  (let [d (reduce (fn [d idx] (step-undo entries d idx)) data up)]
    (walk-down entries d lca down)))

;; ══════════════════════════════════════════
;; 任意起点读（纯函数，不修改 db）
;; ══════════════════════════════════════════

(defn data-between
  "从任意起点读任意目标节点的 data。纯函数，不修改 db、不移动 current-idx。

   `base-data` 必须是 `from-idx` 对应节点的 data（调用方保证）。
   内部沿 LCA 把单步原子串起来：重建只能单步走，但起点与终点都任意。"
  [^Database db base-data from-idx to-idx]
  (apply-steps (:entries (:diff-history db))
               base-data
               (path-between db from-idx to-idx)))

(defn data-at
  "读任意节点的 data，起点取 db 的 current-idx（只是 data-between 的特例）。"
  [^Database db target-idx]
  (data-between db (:data db) (:current-idx (:diff-history db)) target-idx))

(defn rebuild-data
  "从根数据沿 root → target 逐条 step-redo 重建。用于 AOF 加载。
   绝不把 entries 的 ops 从头到尾顺序 apply —— AOF 中可能含分支条目。"
  [^Database db root-data target-idx]
  (apply-steps (:entries (:diff-history db))
               root-data
               {:lca nil :up [] :down (history-path-at db target-idx)}))

;; ══════════════════════════════════════════
;; 主入口
;; ══════════════════════════════════════════

(defn make-db
  "创建 Database。
   data-type-instances 是 IDataType 实例的向量；直接交给 Java DataTypeRegistry
   建立双索引，Clojure 侧不再自建 map。initial-data 是初始数据树。
   diff-history 初始为 (empty-history)。"
  [data-type-instances initial-data]
  (->Database (DataTypeRegistry. data-type-instances)
              initial-data
              (empty-history)))

(defn db-update
  "追加新 entry 到 diff-history。

   ([db new-data])                     在 current 处追加，metadata 取 {}
   ([db new-data metadata])            在 current 处追加，显式传入元数据
   ([db parent-idx new-data metadata]) 在任意节点处开分支：先用 `data-at` 读出
                                        该节点的 data，再与 new-data 求差分

   metadata 是应用层整包传入的 map，引擎不解释、不校验、不补充字段，
   原样放进 DiffEntry；层内不产生时间戳等任何元数据。
   ops 为空时返回 db 本身。entries 永不截断；undo 后 update 不覆盖旧 entry，
   产生新分支。返回 db 的 :data 恒为 new-data，current-idx 移到新 entry。"
  ([^Database db new-data]
   (db-update db new-data {}))
  ([^Database db new-data metadata]
   (db-update db (:current-idx (:diff-history db)) new-data metadata))
  ([^Database db parent-idx new-data metadata]
   (let [base (data-at db parent-idx)
         ops  (diff-at (:data-types db) [] base new-data)]
     (if (empty? ops)
       db
       (-> db
           (assoc :data new-data)
           (update :diff-history append-entry parent-idx ops metadata))))))

(defn db-undo
  "撤销当前节点：current 移到 parent，反向应用 current entry。
   不修改 entries、不修改 children、不删历史。
   current-idx 为 nil 时抛异常。"
  [^Database db]
  (let [{:keys [entries current-idx]} (:diff-history db)]
    (when (nil? current-idx)
      (throw (ex-info "Nothing to undo" {})))
    (-> db
        (assoc :data (step-undo entries (:data db) current-idx))
        (update :diff-history move-to-parent))))

(defn db-redo
  "重做：current 移到某个 child，正向应用该 child 的 entry。

   - 无参数：选最新 child（索引最大）
   - target-idx：须是 current 的直接 child；用 `branches` 查询候选

   无 child 或 target 非法时抛异常。"
  ([db] (db-redo db nil))
  ([^Database db target-idx]
   (let [history     (:diff-history db)
         new-history (move-to-child history target-idx)]
     (-> db
         (assoc :data (step-redo (:entries history) (:data db)
                                 (:current-idx history)
                                 (:current-idx new-history)))
         (assoc :diff-history new-history)))))

(defn db-jump
  "把 current-idx 跳到任意 entry：读 = data-at（LCA 单步链），写 = 移动 current。

   - target-idx 为 nil：跳到初始状态（等价于连续 undo 到根）
   - target-idx 在当前节点的祖先链上：等价于连续 undo
   - target-idx 在当前节点的子树中：等价于连续 redo（可跳到更深后代）
   - target-idx 是兄弟节点的后代：先 undo 到 LCA，再 redo 到 target

   这是 undo-tree 的「切换分支」操作的一步式 API。"
  [^Database db target-idx]
  (let [h (:diff-history db)]
    (if (= (:current-idx h) target-idx)
      db
      (-> db
          (assoc :data (data-at db target-idx))
          (assoc-in [:diff-history :current-idx] target-idx)))))

;; ══════════════════════════════════════════
;; AOF 加载（append-only 重放 + 单步重建）
;; ══════════════════════════════════════════

(defn load-db
  "从磁盘 AOF 条目重建 Database。

   disk-entries 是 DiffEntry 的序列，顺序即 AOF 顺序，与 entries 一一对应。
   重建分两步：
     1. 逐条 append-entry 恢复 entries / children（append-only 天然对齐）
     2. current-idx = (dec (count entries))；data 由 root-data 沿
        root → current 逐条 step-redo 单步重建（`rebuild-data`）

   第 2 步不能退化成「顺序 apply 所有 ops」：AOF 里可能含 undo 后另开的分支
   条目，那样会把分支 ops 应用在一个包含已被撤销修改的状态上。"
  [data-type-instances root-data disk-entries]
  (let [base (make-db data-type-instances root-data)
        h    (reduce
               (fn [h e]
                 (let [{:keys [parent-idx ops metadata]} e
                       idx (count (:entries h))]
                   (when (and (some? parent-idx)
                              (not (< -1 parent-idx idx)))
                     (throw (ex-info "AOF parent out of range"
                                     {:idx idx :parent-idx parent-idx})))
                   (append-entry h parent-idx ops metadata)))
               (empty-history)
               disk-entries)
        db   (assoc base :diff-history h)]
    (assoc db :data (rebuild-data db root-data (:current-idx h)))))
