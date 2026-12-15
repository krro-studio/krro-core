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

   合法值 = 裸 EDN 标量糖 + Clojure 持久化容器 + `DataItem` 的 INSTANCE
   叶子（类型化实例 / IProxy，**由实现方自己包装**）。顶层（Oplog 的
   old/new item、checkpoint root、seed）签名固定为 `DataItem`，用
   `DataKind` 四态标注形态——这是 path 根的不得不包装，
   唯一一份在 `DataItem.wrap`（封闭值类）。**放弃的是无意义的递归包装**，
   不是包装本身：
   `diff-at` 只在产出 op 时把命中的那层包成载荷，其余子项连碰都不碰。

   ## 不为违反约定擦屁股；检查与子项包装归 Kotlin 实现层

   值树约定由调用方保证。`DataItem.wrap` 只做**顶层一层**的 O(1)
   形态分派（判据全是 Java 类型，故实现在封闭值类），不递归、不重建、
   不把裸注册实例 / IProxy 自动补成 INSTANCE；顶层不是标量 / Clojure 容器
   / DataItem 时抛 `IllegalArgumentException`，调用方自己改成
   `DataItem/instance`。既然调用方本来就能自己包装，任何保护性重建都只有
   O(N) 遍历成本、没有实际安全性。

   子项的形态判定、INSTANCE 叶子包装、非法值校验**全部由 Kotlin 实现层
   的编解码标准承担**：`DBValueCodecV1.writeValue` / `readValue` 写盘、读盘
   本就必须遍历整棵树，顺手分派并校验是零额外开销；`writeTaggedScalar`
   是标量合法性的单点拒绝处。Clojure 求值内核既不重复这套检查，也不为
   未变子树（`identical?` 短路）补检查。

   ## 顶层拆壳

   拆壳只是 `(if (instance? DataItem v) (.getData ^DataItem v) v)` 这一行：
   载荷本身就是 Clojure 值树，内部的 DataItem 只可能是 INSTANCE 叶子，
   是值本身的形态标记、原样保留；对展开态幂等、零构造。它不配作为公开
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
   叶子分支（同为注册实例则 DIFF，其余合法组合 REPLACE）。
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
                    hn          (conj out (Oplog/insert p (DataItem/wrap (get next k))))
                    :else       (conj out (Oplog/delete p (DataItem/wrap (get old k)))))]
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
                    hn          (conj out (Oplog/insert p (DataItem/wrap (nth next i))))
                    :else       (conj out (Oplog/delete p (DataItem/wrap (nth old i)))))]
          (recur (inc i) out))))

    :else
    (let [ov (leaf-value old), nv (leaf-value next)
          o  (Databases/realize ov), n (Databases/realize nv)]
      (if (identical? o n)
        []
        (let [odt (data-type-for types o), ndt (data-type-for types n)]
          (if (and odt ndt (identical? (class o) (class n)))
            [(Oplog/diff path (.typeKey ^IDataType odt) (.diff ^IDataType odt o n))]
            ;; 合法性交给 Kotlin 编解码标准在写盘时校验；这里只包顶层载荷。
            [(Oplog/replace path
                            (DataItem/wrap old)
                            (DataItem/wrap next))]))))))

;; ══════════════════════════════════════════
;; 应用：Oplog 序列 → DataItem
;; ══════════════════════════════════════════

(defn- wrap-leaf
  "DIFF 结果是内核自己产出的类型化实例载荷，必须补 INSTANCE 标记才能放回
   值树；这不是替用户修补数据，用户数据一律走 DataItem/wrap 的顶层分派。"
  [v]
  (if (or (instance? DataItem v) (DataItem/isValidScalar v))
    v
    (DataItem/instance v)))

(defn- top-item
  "顶层结果（path 根）必须是带形态标记的 DataItem；直接委托
   `DataItem/wrap`，与产出 Oplog 载荷共用唯一一份 Java 形态分派，
   不在 Clojure 侧再写一遍判据。"
  [x]
  (DataItem/wrap x))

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

(defn- apply-op [data ^Oplog op fwd]
  (let [p     (vec (or (.getPath op) []))
        root? (empty? p)
        k     (kind-of op)]
    (condp = k
      Oplog$Kind/INSERT
      (if fwd
        (set-at data p (root-value (.getNewItem op)))
        (if root?
          (throw (ex-info "根路径不允许反向 INSERT" {:op op}))
          (dissoc-in-tree data p)))
      Oplog$Kind/DELETE
      (if fwd
        (if root?
          (throw (ex-info "根路径不允许 DELETE" {:op op}))
          (dissoc-in-tree data p))
        (set-at data p (root-value (.getOldItem op))))
      Oplog$Kind/REPLACE
      (set-at data p (root-value (if fwd (.getNewItem op) (.getOldItem op))))
      Oplog$Kind/DIFF
      (let [target (if root? data (get-in-tree data p))
            leaf   (if (instance? DataItem target) (.getData ^DataItem target) target)
            ^DataDiff dd (or (.getDiff op)
                             (throw (ex-info "DIFF op 缺 DataDiff 载荷" {:op op})))
            result ((if fwd #(.apply dd %) #(.undo dd %)) (Databases/realize leaf))]
        (set-at data p (wrap-leaf result))))))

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

(defn- apply-ops [ops base fwd]
  (let [sorted (sort op-compare (vec ops))]
    (top-item
      (reduce (fn [tree op] (apply-op tree op fwd))
              (root-value base)
              (if fwd sorted (reverse sorted))))))

;; ══════════════════════════════════════════
;; 接口装配：两个 RT Var 装配点（Databases 静态取 Var 并 invoke）
;; ══════════════════════════════════════════

(defn- wrap-diff [types ops fwd]
  (let [ops (vec ops)]
    (reify DatabaseDiff
      (apply [_ base] (apply-ops ops base fwd))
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
