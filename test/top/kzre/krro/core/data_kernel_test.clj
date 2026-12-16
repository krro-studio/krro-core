(ns top.kzre.krro.core.data-kernel-test
  "Clojure 求值内核的应用器与结构标杆测试。

   求值（diff-at）、应用（apply-ops）与值树边界都在
   `top.kzre.krro.core.data`（Clojure），容器一律是 Clojure 持久化容器；
   这两组用例因此也用 `clojure.test` 写，不再借 JUnit 去测 Clojure 的逻辑。
   Java 侧 JUnit 只留给 Session / Flyweight / 门面 / 载荷数据类等 Java 契约。

   运行前需先编译同包 Java 接口并把编译产物放进 classpath：
     javac -d classes $(find java -name '*.java')
     clojure -Sdeps '{:paths [\"src\" \"test\" \"classes\"]}' -M -e \\
       \"(require 'top.kzre.krro.core.data-kernel-test)(clojure.test/run-tests 'top.kzre.krro.core.data-kernel-test)\""
  (:require [clojure.test :refer :all]
            [top.kzre.krro.core.data])
  (:import [top.kzre.krro.core.data DataDiff DataItem DataItemDiff DatabaseDiff
            DataKind DataTypeRegistry Databases IDiff Oplog]))

;; ══════════════════════════════════════════
;; fixtures：顶层包装直接调 DataItem.wrap，拆壳只是内联的一行
;; ══════════════════════════════════════════

(def ^:private types (DataTypeRegistry. []))
(defn- item [v] (DataItem/wrap types v))
(defn- unwrapped [v] (if (instance? DataItem v) (.getData ^DataItem v) v))
(defn- leaf [v] (if (instance? DataItem v) (.getData ^DataItem v) v))
(defn- wrap [ops] (Databases/wrapDataItemDiff types ops))

;; ══════════════════════════════════════════
;; 应用器：wrapDataItemDiff 恢复求值能力（8 例）
;; ══════════════════════════════════════════

(deftest wrap-returns-the-clojure-applicator
  (let [ops [(Oplog/insert ["a"] (item 1))]
        dd  (wrap ops)]
    (is (instance? DataItemDiff dd))
    (is (instance? DatabaseDiff dd) "reify 同时满足两个契约")
    (is (= 1 (count (.getOps dd))))
    (is (false? (.isEmpty dd)))
    (is (true? (.isEmpty (wrap []))))
    (is (instance? DataItemDiff (.inverse dd)))))

(deftest apply-and-inverse-are-mutually-inverse-on-a-container-root
  (let [base (item {"k" 0 "list" ["x"]})
        ops  [(Oplog/replace ["k"] (item 0) (item 7))
              (Oplog/insert ["n"] (item "new"))]
        dd   (wrap ops)
        nxt  (unwrapped (.apply dd base))]
    (is (= 7 (leaf (get nxt "k"))))
    (is (= "new" (get nxt "n")))
    (testing "不修改入参"
      (is (= 0 (leaf (get (unwrapped base) "k"))))
      (is (nil? (get (unwrapped base) "n"))))
    (let [back (unwrapped (.apply (.inverse dd) (item nxt)))]
      (is (= 0 (leaf (get back "k"))))
      (is (nil? (get back "n"))))))

(deftest empty-path-replaces-the-whole-root
  (let [ops [(Oplog/replace [] (item 1) (item 2))]
        dd  (wrap ops)
        nxt (.apply dd (item 1))]
    (is (= DataKind/EDN_SCALAR (.getKind ^DataItem nxt)))
    (is (= 2 (.getData ^DataItem nxt)))
    (is (= 1 (.getData ^DataItem (.apply (.inverse dd) nxt))))))

(deftest nested-vector-index-is-applied-and-undo-restores-it
  (let [base (item [["a" "b"]])
        ops  [(Oplog/replace [0 1] (item "b") (item "c"))]
        dd   (wrap ops)
        nxt  (unwrapped (.apply dd base))]
    (is (= "c" (leaf (get-in nxt [0 1]))))
    (is (= "b" (leaf (get-in (unwrapped (.apply (.inverse dd) (item nxt)))
                             [0 1]))))))

(deftest scalar-sugar-keeps-container-children-bare
  (testing "新写入的 op 由 DataItem.wrap 顶层包装：容器子项是裸标量糖"
    (let [base (item {"a" 1 "b" nil})
          ops  [(Oplog/replace ["a"] (item 1) (item 9))
                (Oplog/insert ["c"] (item "new"))]
          dd   (wrap ops)
          nxt  (unwrapped (.apply dd base))]
      (is (= 9 (get nxt "a")) "替换后仍是裸标量，不包 DataItem")
      (is (= "new" (get nxt "c")))
      (is (not (instance? DataItem (get nxt "a"))))
      (is (not (instance? DataItem (get nxt "c"))))
      (is (nil? (get nxt "b")) "裸 nil 子项保持糖形态")
      (let [org (unwrapped (.apply (.inverse dd) (item nxt)))]
        (is (= 1 (get org "a")))
        (is (nil? (get org "c")))))))

(deftest untouched-subtrees-share-references-and-are-never-rewrapped
  (let [iv        (Object.)
        untouched [1 iv]           ; 类型化实例叶子是裸的，不套 DataItem
        root      {"untouched" untouched "changed" 0}
        base      (item root)
        ops       [(Oplog/replace ["changed"] (item 0) (item 9))]
        nxt       (unwrapped (.apply (wrap ops) base))]
    (is (not (identical? root nxt)) "路径上的容器逐层复制，不改写入参")
    (is (identical? untouched (get nxt "untouched"))
        "未参与 diff 的子树引用原样共享，不被重建")
    (is (identical? iv (get (get nxt "untouched") 1))
        "裸实例叶子原样共享，既不拆也不重新包装")
    (is (not (instance? DataItem (get nxt "changed"))) "命中那层是裸标量糖")
    (is (= 9 (get nxt "changed")))))

(deftest diff-op-leaves-bare-instance-at-the-hit-leaf
  (let [iv   (Object.)
        rv   (Object.)
        base (item {"leaf" iv "other" 1})
        dd   (DataDiff/create (reify IDiff (apply [_ _] rv))
                       (reify IDiff (apply [_ _] iv)))
        ops  [(Oplog/diff ["leaf"] :any dd)]
        nxt  (unwrapped (.apply (wrap ops) base))
        hit  (get nxt "leaf")]
    (is (identical? rv hit) "DIFF 结果裸放回值树；INSTANCE 段包装归 Kotlin 写盘")
    (is (not (instance? DataItem hit)))
    (is (= 1 (get nxt "other")) "未参与的兄弟子项原样不动")
    (let [org (unwrapped (.apply (.inverse (wrap ops)) (item nxt)))]
      (is (identical? iv (get org "leaf"))))))

(deftest instance-op-payloads-are-unwrapped-back-into-the-value-tree
  (testing "Oplog 的 INSTANCE 载荷是 path 根那层的封闭表示，应用后值树里必须是裸实例"
    (let [obj  (Object.)
          inst (DataItem/instance obj)
          base (item {"keep" 1})
          dd   (wrap [(Oplog/insert ["canvas"] inst)])
          out  (.apply dd base)
          nxt  (unwrapped out)]
      (is (instance? DataItem out) "apply-ops 出口仍返回顶层 DataItem")
      (is (identical? obj (get nxt "canvas"))
          "INSTANCE 载荷拆一层，裸实例叶子原样共享，不把壳带进值树")
      (is (not (instance? DataItem (get nxt "canvas"))))
      (is (= {"keep" 1 "canvas" obj} nxt))
      (is (= {"keep" 1} (unwrapped (.apply (.inverse dd) out)))))
  (testing "REPLACE 与 DELETE 撤销同样把 INSTANCE 载荷还原成裸叶子"
    (let [o (Object.), n (Object.)
          base (item {"leaf" o})
          dd (wrap [(Oplog/replace ["leaf"] (DataItem/instance o)
                                   (DataItem/instance n))])
          out (.apply dd base)
          nxt (unwrapped out)]
      (is (identical? n (get nxt "leaf")))
      (is (not (instance? DataItem (get nxt "leaf"))))
      (is (identical? o (get (unwrapped (.apply (.inverse dd) out)) "leaf"))))
    (let [o (Object.)
          base (item {"leaf" o "other" 2})
          dd (wrap [(Oplog/delete ["leaf"] (DataItem/instance o))])
          out (.apply dd base)
          back (unwrapped (.apply (.inverse dd) out))]
      (is (nil? (get (unwrapped out) "leaf")))
      (is (identical? o (get back "leaf")) "DELETE 反向放回 oldItem，同样裸")
      (is (not (instance? DataItem (get back "leaf"))))))))

(deftest deep-first-ordering-is-structural-not-input-order
  (testing "浅层 INSERT 先于深层 INSERT，否则浅层会覆盖已建内容"
    (let [ops [(Oplog/insert ["a" "b"] (item 2))
               (Oplog/insert ["a"] (item {}))]
          nxt (unwrapped (.apply (wrap ops) (item {})))]
      (is (= 2 (leaf (get-in nxt ["a" "b"])))))))

(deftest vector-tail-insert-uses-append-position
  (testing "path 落到 vector 尾部追加位时，child 返回 nil 而不是报下标非法；
            assoc-in-tree 用 nil 补齐后 assoc，正反向互逆"
    (let [base (item {"v" [1 9]})
          ops  [(Oplog/insert ["v" 2] (item 8))
                (Oplog/insert ["v" 3] (item 7))]
          dd   (wrap ops)
          nxt  (unwrapped (.apply dd base))]
      (is (= [1 9 8 7] (get nxt "v")))
      (is (= [1 9] (get (unwrapped (.apply (.inverse dd) (item nxt))) "v"))))))

(deftest insert-under-missing-key-creates-clojure-container
  (testing "缺失键下的深层 INSERT 直接新建 Clojure 持久化容器，不改写入参"
    (let [base (item {})
          ops  [(Oplog/insert ["a" "b"] (item 5))
                (Oplog/insert ["v" 0] (item 9))]
          dd   (wrap ops)
          nxt  (unwrapped (.apply dd base))]
      (is (= 5 (leaf (get-in nxt ["a" "b"]))))
      (is (= [9] (get nxt "v")))
      (is (= {} (unwrapped base))))))

;; ══════════════════════════════════════════
;; 结构标杆：Clojure 持久化容器天然结构共享（6 例）
;;
;; 「logN」的准确含义：数据是不可变的持久化值树，改一片叶子时只复制
;; 从根到叶路径上的节点，其余子树与旧树共享同一引用。diff 从根递归，
;; 入口用 identical? 短路引用相同的子树，因此只沿唯一的变化分支下钻；
;; 每层只检查常数 branch 个子引用，总代价 O(branch × depth) = O(log N)，
;; 与总节点数 N 无关。产出的 ops 数等于变化量（这里是 1），ops 的 path
;; 长度就是树高。
;;
;; 已知差距（不掩盖）：Clojure 求值内核 diff-at 的顶层容器分支用
;; (distinct (concat (keys old) (keys next))) 逐项枚举，这一层是 O(N)；
;; logN 性质在下钻与路径定位层成立，不是完整 diff 的复杂度。
;; ══════════════════════════════════════════

(def ^:private branch 4)
(defn- key-of [i] (str "c" i))
(defn- n-of [depth] (reduce * 1 (repeat depth branch)))

(defn- tree [depth list-shape?]
  (if (zero? depth)
    (item 0)
    (let [child (tree (dec depth) list-shape?)]
      (if list-shape?
        (vec (repeat branch child))
        (into {} (map (fn [i] [(key-of i) child]) (range branch)))))))

(defn- path-of-depth [depth list-shape?]
  (vec (repeat depth (if list-shape? (long (dec branch)) (key-of (dec branch))))))

(defn- with-path [node path i value]
  (if (= i (count path))
    value
    (let [k (nth path i)]
      (assoc node k (with-path (get node k) path (inc i) value)))))

(defn- diff-paths
  "结构共享感知的下钻 diff（标杆，自带不调内核）：入口 identical? 短路。"
  [a b]
  (let [out (atom []), materialized (atom 0)]
    (letfn [(go [a b path]
              (when-not (identical? a b)
                (if (and (instance? DataItem a) (instance? DataItem b))
                  (do (swap! materialized inc)
                      (swap! out conj (Oplog/replace path a b)))
                  (doseq [i (range branch)]
                    (let [k (if (vector? a) (long i) (key-of i))]
                      (go (get a k) (get b k) (conj path k)))))))]
      (go a b []))
    [@out @materialized]))

(deftest logn-diff-path-for-huge-nested-map
  (let [depth 9                              ; N = 4^9 = 262,144 个叶子
        old   (tree depth false)
        p     (path-of-depth depth false)
        nxt   (with-path old p 0 (item 42))
        [ops] (diff-paths old nxt)
        ^Oplog op (first ops)]
    (is (= 262144 (n-of depth)))
    (is (not (identical? old nxt)) "根被复制")
    (is (identical? (get old (key-of 0)) (get nxt (key-of 0)))
        "未变子树共享同一引用")
    (is (= 1 (count ops)) "只产出一条变换，ops 数 = 变化量")
    (is (= p (.getPath op)) "path 精确定位到那片叶子")
    (is (= depth (count (.getPath op))) "路径长度 = 树高 = log_{branch} N")
    (is (< (* 1000 (count (.getPath op))) (n-of depth))
        "路径长度必须远小于总节点数 N")))

(deftest logn-diff-path-for-huge-nested-vector
  (let [depth 8                              ; N = 4^8 = 65,536 个叶子
        old   (tree depth true)
        p     (path-of-depth depth true)
        nxt   (with-path old p 0 (item 7))
        [ops] (diff-paths old nxt)]
    (is (= 65536 (n-of depth)))
    (is (= 1 (count ops)))
    (is (= p (.getPath ^Oplog (first ops))))
    (is (= depth (count (.getPath ^Oplog (first ops)))))
    (is (identical? (get old 0) (get nxt 0)) "Vector 形态同样结构共享")))

(deftest unchanged-subtrees-are-never-materialized
  (let [depth 9
        old   (tree depth false)
        nxt   (with-path old (path-of-depth depth false) 0 (item 99))
        [ops materialized] (diff-paths old nxt)]
    (is (= 1 (count ops)))
    (is (= 1 materialized)
        "262,144 个叶子中只有变化的那片被物化/比较，其余由引用短路")))

(deftest diff-cost-does-not-grow-linearly-with-total-size
  (letfn [(measure [depth]
            (let [old (tree depth false)
                  nxt (with-path old (path-of-depth depth false) 0 (item 1))]
              (dotimes [_ 3] (diff-paths old nxt))     ; 预热 JIT
              (let [xs (mapv (fn [_]
                              (let [t0 (System/nanoTime)]
                                (diff-paths old nxt)
                                (- (System/nanoTime) t0)))
                            (range 200))]
                (nth (sort xs) 100))))]                ; 中位数避开 GC 抖动
    (dotimes [_ 3] (measure 5) (measure 9))
    (let [fast (measure 5), slow (measure 9)
          ratio (/ (n-of 9) (n-of 5))]                 ; N: 1,024 → 262,144（256 倍）
      (is (= 256 ratio))
      (is (< slow (* fast 32))
          (str "总数据量涨 " ratio " 倍，diff 耗时涨了 "
               (quot slow (max 1 fast)) " 倍，疑似线性退化"))
      (is (pos? fast))
      (is (pos? slow)))))

(deftest flat-top-level-enumeration-is-linear-known-gap
  (testing "4096 键的 Clojure 持久化大 map 只改一个键：变化量仍是 1，
            但顶层逐键枚举是 O(N)，这是完整 diff 与 logN 下钻的已知差距"
    (let [n        4096
          ;; 必须由同一棵树 assoc 出 next：重新构造会为每个 >127 的 Long 造新对象，
          ;; identical? 短路失效，4096 个键会退化成 3969 条 REPLACE。
          old-tree (into {} (map (fn [i] [(str "k" i) (long i)]) (range n)))
          nxt-tree (assoc old-tree "k7" 99)
          old      (item old-tree)
          nxt      (item nxt-tree)
          dd       (Databases/createDataItemDiff types old nxt)
          ops      (.getOps dd)]
      (is (= 1 (count ops)) "4096 个键只产出一条 REPLACE")
      (is (= ["k7"] (.getPath ^Oplog (first ops))))
      (is (= 99 (.getData ^DataItem (.getNewItem ^Oplog (first ops))))))))

(deftest single-op-apply-and-undo-are-inverse-on-huge-tree
  (let [depth 9
        old   (tree depth false)
        p     (path-of-depth depth false)
        nxt   (with-path old p 0 (item 123))
        [ops] (diff-paths old nxt)
        ^Oplog op (first ops)]
    (is (= 1 (count ops)))
    (is (= 123 (leaf (get-in (with-path old p 0 (.getNewItem op)) p)))
        "正向 apply 到达 next")
    (is (= 0 (leaf (get-in (with-path nxt p 0 (.getOldItem op)) p)))
        "反向 apply 精确回到 old")
    (is (identical? (get old (key-of 0)) (get nxt (key-of 0)))
        "超大树上仍是路径复制，未变子树引用不丢")))

;; 方便直接跑单个命名空间：
;; (clojure.test/run-tests 'top.kzre.krro.core.data-kernel-test)
