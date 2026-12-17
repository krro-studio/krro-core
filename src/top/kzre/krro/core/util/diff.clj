(ns ^:deprecated top.kzre.krro.core.util.diff
  "移动到外部维护"
  (:require
    [clojure.set :as set]))

;; ═══════════════════════════════════════════════
;; Change —— 值变化描述
;; ═══════════════════════════════════════════════

(defprotocol IChange
  "值变化描述——diff 的输入。

   一次变化描述「哪些节点的值变了」——以节点 id 的形式。
   Change 假设节点存在；删除节点属于结构变化——
   由上层处理——不在本协议职责内。

   <h2>身份</h2>

   实现必须携带身份标识——两个独立操作产生的 change 必须不相等。
   典型做法：加一个全局唯一的 op-id 字段（uuid / 自增计数器）。
   结构相等是 diff 去重的依据——不同 op 的 change 不能相等。

   <h2>契约</h2>

   <b>seeds</b>
     返回种子集合——传播起点。
     空集表示无变化。

   <b>combine</b>
     合并两个变化——返回 IChange。
     必须满足结合律。
     不可合并的情况由实现自行组合（例如 CompositeChange）——
     不允许返回 nil——保证代数封闭。

   <b>empty-change?</b>
     判断是否为空变化。
     为真时——该变化被丢弃，不触发任何迁移。

   <h2>纯函数</h2>
   实现必须纯——不修改自身——combine 返回新变化。"

  (seeds [change]
    "返回种子集合——传播起点。空集表示无变化。")

  (combine [change other]
    "合并两个变化——返回 IChange。
     必须满足结合律。
     代数封闭——不允许返回 nil。")

  (empty-change? [change]
    "返回 true 表示空变化——不触发任何迁移。"))

;; ─────────────────────────────────────────────
;; 默认实现——基于集合
;; ─────────────────────────────────────────────

(defrecord SetChange [seed-set]
  IChange
  (seeds         [_] seed-set)
  (combine       [_ other]
    (cond
      ;; 同类——并集
      (instance? SetChange other)
      (->SetChange (into seed-set (:seed-set other)))

      ;; 自己是空——对方优先——保证 (combine no-change x) = x
      (empty? seed-set)
      other

      ;; 自己是具体种子、对方是异类——协议要求返回 IChange。
      ;; SetChange 不携带其他类型信息——无法安全吞掉对方。
      ;; 上层若需混用——应提供自己的复合实现。
      :else
      (throw (ex-info "SetChange cannot combine with a different IChange type"
                      {:this  seed-set
                       :other (type other)}))))
  (empty-change? [_] (empty? seed-set)))

(defn set-change
  "从 id 集合构造变化描述。"
  [ids]
  (->SetChange (set ids)))

(defn no-change
  "空变化——不触发任何迁移。"
  []
  (->SetChange #{}))

;; ═══════════════════════════════════════════════
;; Diff —— 差分规格
;; ═══════════════════════════════════════════════

(defprotocol IDiff
  "差分规格——描述如何在给定图上传播和迁移。

   一个 Diff 实例定义「对某类图，如何应用某类值变化」。
   它是 diff 的算法参数——无状态。

   <h2>契约</h2>

   <b>outgoing</b>
     给定图和节点 id——返回「受此节点影响的邻居 id 集合」。
     这是传播方向的唯一定义。
     必须满足：若 b 依赖 a——则 outgoing(graph, a) 包含 b。

   <b>order</b>
     给定图和受影响 id 集合——返回处理顺序。
     必须满足拓扑序约束：
       若 b 依赖 a 且 a、b 都在集合中——a 必须排在 b 前。

   <b>inputs</b>
     给定图和节点 id——返回「该节点的输入节点 id 序列」。
     顺序语义由实现定义——通常与 migrate 的 input-values 顺序一致。

   <b>migrate</b>
     给定图、节点 id、到达的变化、旧值、输入值序列——返回新值。
     - 旧值是一等公民——迁移可以从旧值出发
     - change 是到达本节点的 IChange——可能为空变化（新增节点）
     - old-value 为 nil 表示新增节点——迁移函数应能处理
     - 纯函数——不修改图、不修改旧值
     - 可返回普通值或 Promise
     - 抛异常表示该节点迁移失败——diff 传播异常

   <b>release</b>
     释放一个被删除节点的旧值。
     - 用于资源回收
     - 默认 no-op
     - 纯副作用——返回值被忽略

   <h2>纯函数</h2>
   order / inputs 只读图——migrate 不修改图、不修改旧值——
   release 只执行副作用、不返回有意义的"

  (outgoing [diff graph node-id]
    "从 node-id 出发的传播边——返回受影响邻居 id 集合。定义传播方向。")

  (order [diff graph affected-ids]
    "返回受影响集合的处理顺序——必须满足拓扑序约束。")

  (inputs [diff graph node-id]
    "返回节点的输入 id 序列——migrate 的 input-values 参数。")

  (migrate [diff graph node-id change old-value input-values]
    "把一个节点的旧值迁移为新值。

     参数：
       - diff:        本规格
       - graph:       图——只读
       - node-id:     节点标识——定位「在哪个节点」
       - change:     到达本节点的 IChange——「为什么变」
                      新增节点时为空变化
       - old-value:   旧值——nil 表示新增节点
       - input-values: 输入节点的当前值序列

     返回：新值或 Promise。

     契约：
       - 纯函数——不修改 graph 和 old-value
       - old-value 为 nil 表示新增节点
       - 抛异常表示迁移失败")

  (release [diff graph old-value]
    "释放一个被删除节点的旧值。
     默认 no-op。
     纯副作用——返回值被忽略。"))

;; ─────────────────────────────────────────────
;; 默认实现——四函数 + 可选 release
;; ─────────────────────────────────────────────

(defrecord FnDiff [outgoing-fn order-fn inputs-fn migrate-fn release-fn]
  IDiff
  (outgoing [_ graph node-id]                    (outgoing-fn graph node-id))
  (order    [_ graph affected-ids]               (order-fn graph affected-ids))
  (inputs   [_ graph node-id]                    (inputs-fn graph node-id))
  (migrate  [_ graph node-id change old-value ins]
    (migrate-fn graph node-id change old-value ins))
  (release  [_ graph old-value]
    (when release-fn (release-fn old-value))))

(defn fn-diff
  "用四个函数构造 Diff。
   release-fn 可选——为 nil 时 release 是 no-op。

   - outgoing-fn: (graph, node-id) → 邻居 id 集合
   - order-fn:    (graph, affected-ids) → 有序序列
   - inputs-fn:   (graph, node-id) → 输入 id 序列
   - migrate-fn:  (graph, node-id, changes, old-value, input-values) → 值 | Promise
   - release-fn:  (old-value) → 无返回值——可选"
  ([outgoing-fn order-fn inputs-fn migrate-fn]
   (->FnDiff outgoing-fn order-fn inputs-fn migrate-fn nil))
  ([outgoing-fn order-fn inputs-fn migrate-fn release-fn]
   (->FnDiff outgoing-fn order-fn inputs-fn migrate-fn release-fn)))

;; ═══════════════════════════════════════════════
;; 传播——内部
;; ═══════════════════════════════════════════════

(defn- propagate-changes
  "从初始 state 出发，沿 outgoing 传播 changes。
   state: {node-id → #{IChange}}

   每个节点持有到达它的 change 集合。
   集合靠结构相等去重——同一 change 从多条路径到达只保留一份
   （diamond 图不会重复合并）。
   不同 change（不同 idx）——都保留。
   空集合不向下游传播——这是「抵消截断」的实现点。"
  [diff-spec graph init-state]
  (loop [state    (into {} (map (fn [[k v]] [k (set v)])) init-state)
         worklist (set (keys init-state))]
    (if (empty? worklist)
      state
      (let [nid      (first worklist)
            worklist (disj worklist nid)
            cs-now   (get state nid #{})
            [state' worklist']
            (reduce
              (fn [[st wl] succ]
                (let [succ-old (get st succ #{})
                      succ-new (into succ-old cs-now)]
                  (if (= succ-old succ-new)
                    [st wl]
                    [(assoc st succ succ-new) (conj wl succ)])))
              [state worklist]
              (if (empty? cs-now)
                []
                (outgoing diff-spec graph nid)))]
        (recur state' worklist')))))

;; ═══════════════════════════════════════════════
;; 顶层——diff
;; ═══════════════════════════════════════════════

(defn diff
  "把旧值表差分为新值表。

   <h2>自动管理增删</h2>
     - graph 有、old-values 没有 → 新增——从 nil 迁移
     - old-values 有、graph 没有 → 删除——移除——调 release
     - 两边都有 → 保留——按 changes 判断是否受影响

   <h2>多 change 传播</h2>
   每个 change 独立从自己的种子出发传播。
   状态是 {node-id → #{IChange}}——集合。
   同一 change 从多路径到达——集合去重（结构相等）。
   不同 change——都保留——最后 reduce combine 合并成一个。
   combine 返回 IChange——空变化不向下游传播。

   <b>change 必须携带身份标识</b>
     两个独立操作产生的 change 即使内容相同也必须不相等——
     否则集合会误去重。典型做法：加一个全局唯一 op-id 字段。

   <h2>参数</h2>
   - diff-spec:  Diff 实例
   - graph:      图——新结构——含 :nodes :outgoing :inputs
   - changes:    IChange 集合
   - old-values: 旧值表——{node-id → value}

   <h2>返回</h2>
   新值表——{node-id → value}。

   <b>关键语义</b>：
     - 未受影响的节点——新值表中是旧值表里的同一个引用
     - 受影响的节点——值被 migrate 重新算出
     - 新增节点——值是 migrate 从 nil 迁移的结果
     - 删除节点——不出现在新值表——旧值被 release
     - 旧值表完全不动——新值表是全新对象

   <h2>零开销路径</h2>
   两道短路——都返回 old-values 原引用：
     1. 输入无 active-changes 且无增删
     2. 传播后 affected 为空（变化互相抵消）且无删除

   用法：
     (diff diff-spec new-graph changes old-values)
     ;; → 新值表"
  [diff-spec graph changes old-values]
  (let [active-changes (into [] (remove empty-change?) changes)
        graph-ids      (set (keys (:nodes graph)))
        old-ids        (set (keys old-values))
        added          (set/difference graph-ids old-ids)
        removed        (set/difference old-ids graph-ids)
        kept           (set/intersection graph-ids old-ids)]
    (if (and (empty? active-changes)
             (empty? added)
             (empty? removed))
      ;; 第一道短路——输入无变化、无增删
      old-values

      (let [;; ① 初始 state——每个 change 的种子——集合
            init-state
            (reduce
              (fn [st change]
                (reduce (fn [st nid]
                          (update st nid (fnil conj #{}) change))
                        st
                        (seeds change)))
              {}
              active-changes)

            ;; ② 传播——集合 state——去重靠结构相等
            final-state (propagate-changes diff-spec graph init-state)

            ;; ③ 每个节点的 change 集合 reduce 成单个 IChange
            merged-state (into {}
                               (map (fn [[nid cs]]
                                      [nid (reduce combine (no-change) cs)]))
                               final-state)

            ;; ④ affected = 非空变化的节点 ∪ added
            affected    (into added
                              (remove #(empty-change? (get merged-state %)))
                              (keys merged-state))]

        (if (and (empty? affected)
                 (empty? removed))
          ;; 第二道短路——净效果为空（抵消、或全部被合并掉）
          old-values

          (let [eval-seq  (order diff-spec graph affected)
                kept-vals (select-keys old-values kept)
                new-vals  (reduce
                            (fn [vals node-id]
                              (let [ins          (inputs diff-spec graph node-id)
                                    invs         (mapv #(get vals %) ins)
                                    old-val      (get old-values node-id)
                                    node-change (get merged-state node-id (no-change))
                                    v            (migrate diff-spec graph
                                                          node-id
                                                          node-change
                                                          old-val
                                                          invs)]
                                (assoc vals node-id v)))
                            kept-vals
                            eval-seq)]
            (doseq [node-id removed]
              (release diff-spec graph (get old-values node-id)))
            new-vals))))))