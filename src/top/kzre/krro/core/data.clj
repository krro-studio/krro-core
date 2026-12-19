(ns top.kzre.krro.core.data
  "**krro-core 的求值内核与值树边界**，全部使用 Clojure 持久化容器。

   ## 为什么用 Clojure 写

   值树容器一律由实现方直接构造为 Clojure 持久化容器
   （`PersistentMap` / `PersistentVector`）：codec 读盘、应用器复制路径、
   测试夹具、用户定义 `DBSpec.seed` 是同一种形态。项目已深度依赖 Clojure，
   容器就是一等的值树形态，不需要「Java 集合 → Clojure 容器」的中间适配层：
   `assoc` / `dissoc` / `get-in` / `assoc-in` / `update-in` 原生可用，路径复制
   自动结构共享，`identical?` 短路天然吃得到，data-kernel-test 的 logN
   标杆不用靠 Java 手写容器来模拟。

   Java 侧保留封闭值类型（`DataItem` / `DataKind` / `Oplog` / `DataDiff` /
   `IDataType`）与门面 `Databases`；本 ns 只承担求值（`diff-at` 产出封闭
   `Oplog`）与应用（`apply-ops`）。**顶层壳包装与标量判据全是 Java 类型，
   由封闭值类 `DataItem.wrap` / `DataItem.isValidScalar` 提供**。`Databases` 按 Clojure 编译产物的惯例静态取 `db-diff-spec` /
   `wrap-data-item-diff` 两个 Var 并直接 invoke，不加载本 ns、不 deref：
   调用方自己加载，与「DBManager 绝对走显式 install」互不影响。

   ## 值树形态

   合法值 = 裸 EDN 标量糖 + Clojure 持久化容器 + **裸**类型化实例 / IProxy
   叶子。值树里子项不出现 `DataItem`：实例叶子的包装与解包归 Kotlin 编解码
   标准在写盘读盘遍历时零开销承担。顶层（Oplog 的 old/new item、
   checkpoint root、seed）签名固定为 `DataItem`，用 `DataKind` 四态标注
   形态——这是 path 根的不得不包装，唯一一份判据在 `DataItem.wrap`，
   Clojure 侧不设代理，调用点直接递 `types`。
   **放弃的是无意义的递归包装**，不是包装本身：`diff-at` 只在产出 op 时
   把命中的那层包成载荷，其余子项连碰都不碰。
   `IDataType.diff` 用 `DataDiff.empty()` 显式表达无变化时，内核产出零条
   op——无变化不占 Oplog、不进落盘，也不触发提交。

   ## 不为违反约定擦屁股；检查与子项包装归 Kotlin 实现层

   值树约定由调用方保证。`DataItem.wrap` 接 `DataTypeRegistry`，只做
   **顶层一层**的 O(1) 形态分派：容器须是 `IPersistentMap` /
   `IPersistentVector`（不接受 seq）、标量走封闭 tag 集、**类型化实例必须
   命中 `registry.typeFor`** 才包成 `DataItem/instance`，其余抛
   `IllegalArgumentException`；不递归、不重建。Clojure 内核不设代理层：
   `diff-at` 六处 op 载荷与 `apply-ops` 出口**直接调 `DataItem.wrap`**
   并递 `types`，为 Oplog 载荷与 path 根补这一层顶层标记，仅此一处、
   仅一层。既然调用方本来就能自己包装，任何保护性重建都只有 O(N)
   遍历成本、没有实际安全性。

   子项的形态判定、INSTANCE 叶子包装与**解包**、非法值校验**全部由
   Kotlin 实现层的编解码标准承担**：`DBValueCodecV1.writeValue` /
   `readValue` 写盘、读盘
   本就必须遍历整棵树，顺手分派并校验是零额外开销；`writeTaggedScalar`
   是标量合法性的单点拒绝处。Clojure 求值内核既不重复这套检查，也不为
   未变子树（`identical?` 短路）补检查。

   ## op 载荷的应用

   Oplog 的 old/new item 是 path 根那一层的封闭表示。应用时一律
   `leaf-value` 拆一层得到裸值再 `assoc-in` 回值树——包括
   `DataItem/instance` 载荷，拆完就是裸类型化实例叶子，绝不把壳带进
   值树；顶层形态由 `apply-ops` 出口的 `DataItem/wrap` 重新给出。
   `root-value` 保留 INSTANCE 壳只服务于 `diff-at` / `apply-ops` 的**输入
   归一**（让 `:else` 分支的 `leaf-value` / `Databases/realize` 有稳定判据），
   不用于写回。

   ## 顶层拆壳

   拆壳只是 `(if (instance? DataItem v) (.getData ^DataItem v) v)` 这一行：
   载荷本身就是 Clojure 值树，子项全是裸值（标量糖 / 容器 / 实例 / IProxy），
   不需要也不允许再拆；对展开态幂等、零构造。它不配作为公开
   API，调用方（reframe.impl 与 core 测试）各自内联，本 ns 不留 var。

   ## 对外 var

   - `db-diff-spec`：返回 `Databases$DatabaseDiffSpec` 实现的 0 元函数（RT Var 装配点）
   - `wrap-data-item-diff`：ops 序列恢复求值能力（RT Var 装配点）"
  (:import [top.kzre.krro.core.data DataItem DataKind DataTypeRegistry Databases
            Databases$DatabaseDiffSpec DatabaseDiff DataItemDiff DataDiff IDataType
            Oplog Oplog$Kind]))

;; ══════════════════════════════════════════
;; 类型集查询
;; ══════════════════════════════════════════

(defn- data-type-for [^DataTypeRegistry types v]
  (when (some? v) (.typeFor types v)))

;; 只归一 path 根一层，绝不递归。
(defn- root-value [v]
  (if (instance? DataItem v)
    (condp = (.getKind ^DataItem v)
      DataKind/EDN_SCALAR (.getData ^DataItem v)
      DataKind/MAP        (.getData ^DataItem v)
      DataKind/VECTOR     (.getData ^DataItem v)
      DataKind/INSTANCE   v)
    v))

(defn- leaf-value [v]
  (if (instance? DataItem v) (.getData ^DataItem v) v))

;; ══════════════════════════════════════════
;; 求值：old → next 的封闭 Oplog 序列
;; ══════════════════════════════════════════

(defn- kind-of [^Oplog op] (.getKind op))

(defn- diff-at
  "递归计算 old → next 的差异，返回封闭 Java 类型 Oplog 的向量。

   骨架：identical? 短路 → map&map 逐键 → vector&vector 逐 index →
   叶子分支（同为注册实例则问 IDataType.diff，其余合法组合 REPLACE）。
   IDataType.diff 返回 DataDiff.empty() 即显式无变化，这里直接给零条 op，
   不产 Oplog/diff、不写盘；非空才包成一条 DIFF op。
   容器逐项枚举这一层是 O(N)，logN 性质在下钻层由 identical? 短路兑现；
   path 用 Clojure vector（实现 java.util.List，直接交 Oplog 构造器）。"
  [types path old next]
  (cond
    (identical? old next) []

    (and (map? old) (map? next))
    (loop [ks (distinct (concat (keys old) (keys next))), out []]
      (if (seq ks)
        (let [k  (first ks)
              p  (conj path k)
              ho (contains? old k)
              hn (contains? next k)
              out (cond
                    (and ho hn) (into out (diff-at types p (get old k) (get next k)))
                    hn          (conj out (Oplog/insert p (DataItem/wrap types (get next k))))
                    :else       (conj out (Oplog/delete p (DataItem/wrap types (get old k)))))]
          (recur (rest ks) out))
        out))

    (and (vector? old) (vector? next))
    (loop [i 0, out []]
      (if (>= i (max (count old) (count next)))
        out
        (let [p  (conj path (long i))
              ho (< i (count old))
              hn (< i (count next))
              out (cond
                    (and ho hn) (into out (diff-at types p (nth old i) (nth next i)))
                    hn          (conj out (Oplog/insert p (DataItem/wrap types (nth next i))))
                    :else       (conj out (Oplog/delete p (DataItem/wrap types (nth old i)))))]
          (recur (inc i) out))))

    :else
    (let [ov (leaf-value old), nv (leaf-value next)
          o  (Databases/realize ov), n (Databases/realize nv)]
      (if (identical? o n)
        []
        (let [odt (data-type-for types o), ndt (data-type-for types n)]
          (if (and odt ndt (identical? (class o) (class n)))
            (let [^DataDiff dd (.diff ^IDataType odt o n)]
              (if (.isEmpty dd)
                []
                [(Oplog/diff path (.typeKey ^IDataType odt) dd)]))
            ;; 合法性交给 Kotlin 编解码标准在写盘时校验；这里只包顶层载荷。
            [(Oplog/replace path
                            (DataItem/wrap types old)
                            (DataItem/wrap types next))]))))))

;; ══════════════════════════════════════════
;; 应用：Oplog 序列 → DataItem
;; ══════════════════════════════════════════

(defn- idx
  "vector 路径键是封闭整数标量；归一到 long。"
  ([size k] (idx size k false))
  ([size k allow-append?]
   (when-not (instance? Number k)
     (throw (ex-info (str "vector 路径键不是整数: " k) {:key k})))
   (let [n (long k)]
     (when (or (neg? n) (> n Integer/MAX_VALUE)
               (and (not allow-append?) (>= n size)))
       (throw (ex-info (str "vector 路径下标非法: " n) {:index n :size size})))
     n)))

(defn- child
  "读取路径上的现有子项。默认严格下标；allow-append? 为 true 时允许落在
   vector 尾部追加位（返回 nil），供 assoc-in 的 INSERT 使用。"
  ([data k] (child data k false))
  ([data k allow-append?]
   (cond
     (map? data)    (get data k)
     (vector? data) (let [i (idx (count data) k allow-append?)]
                      (when (< i (count data)) (nth data i)))
     :else (throw (ex-info (str "get-in 路径落到非容器值: " k) {:key k})))))

(defn- get-in-tree [data p]
  (reduce (fn [cur k] (child cur k)) data p))

(defn- assoc-vec
  "把 sub 放到 vector 的第 j 位；不足处以 nil 补齐（INSERT 尾部追加）。"
  [v j sub]
  (loop [d v]
    (if (< j (count d))
      (assoc d j sub)
      (recur (conj d nil)))))

(defn- assoc-in-tree
  "沿 path 逐层 assoc 复制，其余子树引用原样共享（Clojure 持久化容器天然
   结构共享）；INSERT 允许 vector 尾部以 nil 扩展，也允许在缺失键下新建容器。
   不修改入参、不递归包装。"
  [data p i value]
  (if (= i (count p))
    value
    (let [k   (nth p i)
          cur (cond
                (nil? data) nil
                (or (map? data) (vector? data)) (child data k true)
                :else (throw (ex-info (str "assoc-in 遇到非法值形态: " data)
                                      {:path p})))
          sub (assoc-in-tree cur p (inc i) value)]
      (cond
        (map? data)    (assoc data k sub)
        (vector? data) (assoc-vec data (idx (count data) k true) sub)
        (nil? data)    (if (instance? Number k)
                         (assoc-vec [] (idx 0 k true) sub)
                         (assoc {} k sub))
        :else (throw (ex-info "assoc-in 路径落到非容器值" {:path p}))))))

(defn- vec-remove [v i]
  (into (subvec v 0 i) (subvec v (inc i))))

(defn- dissoc-in-tree [data p]
  (let [pp (subvec p 0 (dec (count p)))
        k  (nth p (dec (count p)))
        parent (if (empty? pp) data (get-in-tree data pp))
        changed (cond
                  (vector? parent) (vec-remove parent (idx (count parent) k))
                  (map? parent)    (dissoc parent k)
                  :else (throw (ex-info "dissoc-in 父节点不是容器" {:path p})))]
    (if (empty? pp)
      changed
      (assoc-in-tree data pp 0 changed))))

(defn- set-at [data p value]
  (if (empty? p) value (assoc-in-tree data p 0 value)))

;; op 载荷是「path 根那一层的封闭表示」：应用时一律 leaf-value 拆一层，
;; 得到裸值放回值树（子项不出现 DataItem，包括 INSTANCE 载荷拆成裸实例）；
;; 顶层形态由 apply-ops 出口的 DataItem/wrap 重新给出。root-value 的
;; INSTANCE 保留只用于 diff-at / apply-ops 的输入归一，不用于写回值树。
(defn- apply-op [data ^Oplog op fwd]
  (let [p     (vec (or (.getPath op) []))
        root? (empty? p)
        k     (kind-of op)]
    (condp = k
      Oplog$Kind/INSERT
      (if fwd
        (set-at data p (leaf-value (.getNewItem op)))
        (if root?
          (throw (ex-info "根路径不允许反向 INSERT" {:op op}))
          (dissoc-in-tree data p)))
      Oplog$Kind/DELETE
      (if fwd
        (if root?
          (throw (ex-info "根路径不允许 DELETE" {:op op}))
          (dissoc-in-tree data p))
        (set-at data p (leaf-value (.getOldItem op))))
      Oplog$Kind/REPLACE
      (set-at data p (leaf-value (if fwd (.getNewItem op) (.getOldItem op))))
      Oplog$Kind/DIFF
      (let [target (if root? data (get-in-tree data p))
            leaf   (if (instance? DataItem target) (.getData ^DataItem target) target)
            ^DataDiff dd (or (.getDiff op)
                             (throw (ex-info "DIFF op 缺 DataDiff 载荷" {:op op})))
            result ((if fwd #(.apply dd %) #(.undo dd %)) (Databases/realize leaf))]
        ;; DIFF 结果裸放回值树；INSTANCE 段的包装由 Kotlin 写盘时承担
        (set-at data p result)))))

(defn- category [^Oplog op]
  (condp = (kind-of op)
    Oplog$Kind/DELETE 0
    Oplog$Kind/INSERT 2
    1))

(defn- cmp-key [x y]
  (if (and (instance? Number x) (instance? Number y))
    (compare (double x) (double y))
    (compare (str x) (str y))))

(defn- cmp-path [p q]
  (loop [i 0]
    (if (or (>= i (count p)) (>= i (count q)))
      (compare (count p) (count q))
      (let [c (cmp-key (nth p i) (nth q i))]
        (if (zero? c) (recur (inc i)) c)))))

(defn- path-of [^Oplog op] (vec (or (.getPath op) [])))

;; TODO 和 Java 的重复了
(defn- op-compare [^Oplog a ^Oplog b]
  (let [pa (path-of a), pb (path-of b)
        d  (compare (count pa) (count pb))]
    (if (not (zero? d))
      d
      (let [ca (category a), cb (category b)
            c  (compare ca cb)]
        (if (not (zero? c))
          c
          (let [r (cmp-path pa pb)]
            (if (zero? ca) (- r) r)))))))

(defn- apply-ops [types ops base fwd]
  (let [sorted (sort op-compare (vec ops))]
    ;; path 根直接走封闭值类的顶层包装，与 diff-at 的 op 载荷同一份判据
    (DataItem/wrap types
      (reduce (fn [tree op] (apply-op tree op fwd))
              (root-value base)
              (if fwd sorted (reverse sorted))))))

;; ══════════════════════════════════════════
;; 接口装配：两个 RT Var 装配点（Databases 静态取 Var 并 invoke）
;; ══════════════════════════════════════════

(defn- wrap-diff [types ops fwd]
  (let [ops (vec ops)]
    (reify DatabaseDiff
      (apply [_ base] (apply-ops types ops base fwd))
      (getOps [_] ops)
      (isEmpty [_] (empty? ops))
      (inverse [_] (wrap-diff types ops (not fwd))))))

(defn wrap-data-item-diff
  "**求值的反向入口**：把读盘得到的一段 Oplog 序列包装回 DataItemDiff。
   两个 create 是「给两个状态，求变换」；本函数是「已有变换的结构描述，
   恢复求值能力」。由 Databases.wrapDataItemDiff 经 RT Var 调用。"
  [types ops]
  (wrap-diff types ops true))

(defn- compute-diff [types old next]
  (let [ops (if (identical? old next)
              []
              (diff-at types [] (root-value old) (root-value next)))]
    (wrap-diff types ops true)))

(defn db-diff-spec
  "**RT Var 装配点**：返回 `Databases.DatabaseDiffSpec` 的 Clojure 实现，
   两方法按规范分离、共用 `compute-diff` 一份差分逻辑。

   `Databases` 按 Clojure 编译产物的惯例静态取本 Var 并 `invoke`（Var 自带
   取当前绑定语义），不加载 ns、不 deref、不缓存根绑定；调用方负责先加载
   本 ns。用 0 元函数而不是直接 `def` 一个实例，正是为了让门面只 invoke
   Var、不需要对值 var 做一次 deref。"
  []
  (reify Databases$DatabaseDiffSpec
    (diffDatabase [_ types old next] (compute-diff types old next))
    (diffDataItem [_ types old next] (compute-diff types old next))))
