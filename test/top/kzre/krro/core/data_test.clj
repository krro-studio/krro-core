(ns top.kzre.krro.core.data-test
  "top.kzre.krro.core.data 的 Clojure 求值内核测试。

   求值（diff-at 产出封闭 Oplog）、应用（apply-ops）与值树边界都在
   top.kzre.krro.core.data 这个 ns，容器一律是 Clojure 持久化容器；
   Databases 门面静态取 RT Var 并 invoke，ns 由调用方加载。本套件经门面测 diff 求值、
   值树边界与正反向互逆。Session / DBManager 的测试见 dbsession-test。

   运行前需先编译同包 Java 接口并把编译产物放进 classpath：
     javac -d classes $(find java -name '*.java')
     clojure -Sdeps '{:paths [\"src\" \"test\" \"classes\"]}' -M -e \\
       \"(require 'top.kzre.krro.core.data-test)(clojure.test/run-tests 'top.kzre.krro.core.data-test)\""
  (:require [clojure.test :refer :all]
            [top.kzre.krro.core.data])
  (:import [top.kzre.krro.core.data DataDiff DataItem DataItemDiff DatabaseDiff
            DataTypeRegistry Databases Databases$DatabaseDiffSpec IDiff IDataType IProxy
            Oplog Oplog$Kind]))

;; ══════════════════════════════════════════
;; fixtures
;; ══════════════════════════════════════════

(def ^:private root {:a [1 2 3], :b {:x 1}})
(def ^:private u1   {:a [1 9],    :b {:x 1, :y 2}})
(def ^:private u2   {:a [1 9 8 7], :b {:x 5}})
(def ^:private u1b  {:a [1 9 4],  :b {:x 1, :y 2, :z 0}})
(def ^:private u1c  {:a [],       :b {:x 1, :y 2, :z 0, :w 7}})

(def ^:private pairs
  [[root u1] [u1 u2] [u2 u1b] [u1b u1c] [root u1c]
   [u1 root] [u1c root] [root root] [u1 u1]
   [{} {:a 1}] [{:a 1} {}] [[] [1 2 3]] [[1 2 3] []]
   [{:a {:b {:c 1}}} {:a {:b {:c 2}}}]
   [{:a [1 2 3]} {:a [1 9 3]}]
   [{:a 1 :b 2} {:b 2 :c 3}]
   [nil 1] [1 nil] [1 "x"] ["x" :k] [:k 'sym]
   [{:x nil} {:x 1}] [{:x 1} {:x nil}]
   [{:a [1 2]} {:a [2 1]}]
   [{:a 1} {:a 1 :b [1 {:c 2}]}]])

(def ^:private ^DataTypeRegistry empty-dts (DataTypeRegistry. []))

;; 顶层包装由封闭值类 DataItem.wrap 承担；拆壳只是内联的一行，
;; core ns 不再为它留公开 var，测试自带本地等价辅助。
(defn- value->data [v] (if (instance? DataItem v) (.getData ^DataItem v) v))

(defn- item [v] (DataItem/wrap empty-dts v))
;; 经门面让 Clojure 内核产出 ops，不反射内核私有 diff-at。
(defn- ops-for [old new]
  (.getOps (Databases/createDataItemDiff empty-dts (item old) (item new))))
(defn- apply-ops-forward [old ^java.util.List ops]
  (value->data (.apply (Databases/wrapDataItemDiff empty-dts ops) (item old))))
(defn- apply-ops-backward [new ^java.util.List ops]
  (value->data (.apply (.inverse (Databases/wrapDataItemDiff empty-dts ops)) (item new))))

;; ══════════════════════════════════════════
;; diff 与 ops 的互逆
;; ══════════════════════════════════════════

(deftest diff-forward-and-backward
  (doseq [[old new] pairs]
    (let [ops (ops-for old new)]
      (is (= new (apply-ops-forward old ops))
          (str "forward " (pr-str old) " -> " (pr-str new)))
      (is (= old (apply-ops-backward new ops))
          (str "backward " (pr-str old) " <- " (pr-str new))))))

(deftest root-level-replace-does-not-wrap-in-map
  (testing "path = [] 的 REPLACE 必须整体替换根，不能写成 {nil v} 或 assoc 标量"
    (doseq [[old new] [[nil 1] [1 nil] [1 "x"] ["x" :k] [:k 'sym]
                       [{:a 1} 7] [7 {:a 1}]]]
      (let [ops (ops-for old new)]
        (is (= new (apply-ops-forward old ops))
            (str "root forward " (pr-str old) " -> " (pr-str new)))
        (is (= old (apply-ops-backward new ops))
            (str "root backward " (pr-str old) " <- " (pr-str new)))))))

(deftest identical-trees-produce-no-ops
  (is (empty? (ops-for root root)))
  (is (empty? (ops-for {:a [1 {:b 2}]} {:a [1 {:b 2}]}))))

(deftest ops-are-closed-java-oplog
  (let [ops (ops-for root u1)]
    (is (every? #(instance? Oplog %) ops))
    (is (every? #(instance? java.util.List (.getPath ^Oplog %)) ops))
    (is (= [] (mapv (fn [op] (.getValue (.getKind ^Oplog op)))
                    (ops-for root root))))))

;; ══════════════════════════════════════════
;; 值树转换：DataItem 叶子 + 裸容器糖
;; ══════════════════════════════════════════

(deftest value-tree-roundtrip
  (doseq [v [nil 1 2.5 "s" :k 'sym \c root u1 {:a [1 {:b nil}]}]]
    (let [it  (item v)
          back (value->data it)]
      (is (instance? DataItem it))
      (is (= v back) (str "roundtrip " (pr-str v))))))

(deftest value->data-is-idempotent-on-expanded-trees
  (testing "DataItem 对用户不可见：展开态直接进边界，不要求先包装"
    (doseq [v [nil 1 2.5 "s" :nothing 'sym \c
               {:a [1 :nothing {:b nil}]} [1 [:k]] root u1]]
      (is (= v (value->data v)) (str "expanded " (pr-str v)))
      (is (= v (value->data (item v)))
          (str "closed " (pr-str v)))))
  (testing "混合态：封闭容器里嵌展开态叶子，仍展开成同一棵树"
    (let [it (item {:a [1 {:b :nothing}]})
          back (value->data it)]
      (is (= {:a [1 {:b :nothing}]} back))
      (is (= back (value->data back))))))

(deftest container-children-stay-bare
  (let [it (item {:a [1 {:b 2}]})
        m  (.getData ^DataItem it)]
    (is (instance? DataItem it) "path 根不得不包成 DataItem")
    (is (instance? java.util.Map m))
    (let [v (.get ^java.util.Map m :a)]
      (is (instance? java.util.List v))
      (is (= 1 (.get ^java.util.List v 0)) "裸标量是糖，不包 DataItem")
      (is (not (instance? DataItem (.get ^java.util.List v 0))))
      (is (= {:b 2} (.get ^java.util.List v 1))))))

(deftest value->data-only-unwraps-the-top-level-shell
  (testing "包装只在顶层：载荷子项全是裸值，拆壳不递归、不重建、不剥叶子"
    (let [proxy (reify IProxy (materialize [_] "x"))
          ;; 实例叶子裸放；INSTANCE 段由 Kotlin 写盘包装、读盘解包
          tree  {:a [1 {:blob proxy}]}
          it    (item tree)
          back  (value->data it)]
      (is (map? back) "载荷本身就是 Clojure 持久化容器，assoc-in 可用")
      (is (= 1 (get-in back [:a 0])))
      (is (identical? proxy (get-in back [:a 1 :blob]))
          "裸 IProxy 叶子原样保留，拆壳不碰子项")
      (is (not (instance? DataItem (get-in back [:a 1 :blob]))))
      (is (identical? back (value->data back)) "展开态幂等，零构造"))))

(deftest only-path-root-is-wrapped
  (testing "标量糖 + 容器糖 + 裸实例叶子：唯一包装是 path 根"
    (let [proxy (reify IProxy (materialize [_] "x"))
          it    (item {:a [1 nil :k "s"] :blob proxy})
          m     (.getData ^DataItem it)]
      (is (instance? DataItem it))
      (is (identical? m (.getData ^DataItem it)) "顶层包装零重建、零拷贝")
      (let [l (.get ^java.util.Map m :a)]
        (doseq [x l]
          (is (not (instance? DataItem x)) (str "裸标量子项不包装: " (pr-str x))))
        (is (= [1 nil :k "s"] (vec l))))
      (is (identical? proxy (.get ^java.util.Map m :blob))
          "实例叶子裸放，Kotlin 写盘时包装成 INSTANCE 段、读盘解包"))))

(deftest illegal-top-level-value-is-rejected-not-repaired
  (testing "顶层不是标量 / Clojure 容器 / DataItem 时直接抛，不替用户修补"
    (let [proxy (reify IProxy (materialize [_] "x"))]
      (is (thrown-with-msg? IllegalArgumentException
                            #"Invalid data item type"
                            (item proxy))
          "裸 IProxy 未命中注册集，直接抛，让用户自己包")
      (let [wrapped (item {:a [1 proxy]})]
        (is (instance? DataItem wrapped)
            "顶层是合法 Clojure 容器就直接包装，不递归检查子项")
        (is (identical? proxy (.get ^java.util.List
                                    (.get ^java.util.Map (.getData ^DataItem wrapped) :a)
                                    1))
            "子项原样共享、不修补；形态合法性由 Kotlin 编解码标准写盘时
             遍历同一步零开销校验")))))

;; ══════════════════════════════════════════
;; Clojure 求值内核：RT Var 跨桥 + 门面类型区分
;; ══════════════════════════════════════════

(deftest evaluation-kernel-is-clojure-with-rt-vars
  (testing "门面产出的 diff 来自 Clojure 内核 reify 的 DatabaseDiff"
    (let [dd (Databases/createDatabaseDiff empty-dts (item root) (item u1))]
      (is (instance? DatabaseDiff dd))
      (is (instance? DataItemDiff dd))
      (is (false? (.isEmpty dd)))))
  (testing "内核两个 RT Var 由 Databases 静态取用；顶层包装落在 Java 门面"
    (is (instance? Databases$DatabaseDiffSpec
                   ((deref (ns-resolve 'top.kzre.krro.core.data 'db-diff-spec)))))
    (is (some? (ns-resolve 'top.kzre.krro.core.data 'diff-at)))
    (is (some? (ns-resolve 'top.kzre.krro.core.data 'wrap-data-item-diff)))
    (is (nil? (ns-resolve 'top.kzre.krro.core.data 'value->data))
        "拆壳只是内联的一行，core ns 不留公开 var")
    (let [names (set (map #(.getName ^java.lang.reflect.Method %)
                          (.getDeclaredMethods DataItem)))]
      (is (contains? names "wrap"))
      (is (contains? names "isValidScalar")))))


(deftest database-diff-moves-root
  (let [dd (Databases/createDatabaseDiff empty-dts (item root) (item u1))]
    (is (instance? DatabaseDiff dd))
    (is (instance? DataItemDiff dd))
    (is (= u1 (value->data (.apply dd (item root)))))))

(deftest data-item-diff-moves-item
  (let [di (Databases/createDataItemDiff empty-dts (item root) (item u1))]
    (is (instance? DataItemDiff di))
    (is (= u1 (value->data (.apply di (item root)))))))

(deftest spi-methods-are-separated-and-root-returns-database-diff
  (let [ms (.getDeclaredMethods Databases$DatabaseDiffSpec)
        by-name (into {} (map (fn [m] [(.getName m) m]) ms))
        db (get by-name "diffDatabase")
        di (get by-name "diffDataItem")]
    (is (= 2 (count ms)) "SPI 按规范分离两个二元方法")
    (is (some? db))
    (is (some? di))
    (is (= DatabaseDiff (.getReturnType db))
        "根级方法直接声明 DatabaseDiff，不靠门面 instanceof 校验")
    (is (= DataItemDiff (.getReturnType di)))
    (is (true? (.isDefault di)) "通用方法由接口默认委托，实现方只写一份逻辑")
    (is (= [DataTypeRegistry DataItem DataItem]
           (vec (.getParameterTypes db))))
    (is (= [DataTypeRegistry DataItem DataItem]
           (vec (.getParameterTypes di)))))
  (let [dd (Databases/createDatabaseDiff empty-dts (item root) (item u1))]
    (is (instance? DatabaseDiff dd))
    (is (instance? DataItemDiff dd))
    (is (false? (.isEmpty dd)))
    (is (= u1 (value->data (.apply dd (item root)))))
    (testing "ops 只作履约面编码出口，仍为封闭 Oplog"
      (is (every? #(instance? Oplog %) (.getOps dd)))
      (is (= u1 (apply-ops-forward root (.getOps dd)))))))

(deftest datadiff-inverse-does-not-modify-base
  (let [dd   (Databases/createDataItemDiff empty-dts (item root) (item u1))
        base (item u1)
        back (.inverse dd)]
    (is (instance? DataItemDiff back))
    (is (= root (value->data (.apply back base))))
    (is (= u1 (value->data base)))
    (is (= u1 (value->data (.apply (.inverse back) (item root)))))))

;; ══════════════════════════════════════════
;; IDataType.diff 的显式无变化
;; ══════════════════════════════════════════

(deftype Box [v])

(defn- box-type
  "测试用 IDataType：diff 结果由参数给定，用来观察求值内核对 empty 的处理。"
  [result]
  (reify IDataType
    (typeKey [_] :test/box)
    (typeClass [_] Box)
    (writeInstance [_ _ _] nil)
    (readInstance [_ _] nil)
    (writeDiff [_ _ _] nil)
    (readDiff [_ _] result)
    (diff [_ _ _] result)))

(defn- box-ops [result]
  (let [ts (DataTypeRegistry. [(box-type result)])]
    (.getOps (Databases/createDataItemDiff
               ts
               (item {"leaf" (Box. 1)})
               (item {"leaf" (Box. 2)})))))

(deftest empty-datatype-diff-produces-no-oplog
  (testing "IDataType.diff 返回 DataDiff.empty() 时零条 op，不占 Oplog、不写盘"
    (is (empty? (box-ops (DataDiff/empty))))
    (let [e (DataDiff/empty)]
      (is (.isEmpty e))
      (is (nil? (.applyDiff e))) (is (nil? (.undoDiff e)))))
  (testing "empty 是无变化的显式值：不进 Oplog、不进序列，故不调用 apply/undo"
    ;; 两个载荷都缺席是约定，不是待执行的变换；调用方凭 isEmpty 走零条 op，
    ;; 不需要也不该对 empty 调 apply/undo 去"验证恒等"。
    (let [ops (box-ops (DataDiff/empty))]
      (is (empty? ops))
      (is (not-any? #(= Oplog$Kind/DIFF (.getKind ^Oplog %)) ops)))))

(deftest non-empty-datatype-diff-produces-one-diff-op
  (testing "非空 DataDiff 才包成一条 DIFF op，无变化只以零条 op 表达"
    (let [dd  (DataDiff/create (reify IDiff (apply [_ _] (Box. 2)))
                               (reify IDiff (apply [_ _] (Box. 1))))
          ops (box-ops dd)]
      (is (not (.isEmpty dd)))
      (is (= 1 (count ops)))
      (is (= Oplog$Kind/DIFF (.getKind ^Oplog (first ops))))
      (is (identical? dd (.getDiff ^Oplog (first ops))))
      (is (empty? (box-ops (DataDiff/empty)))
          "同一份内核对空 diff 给零条 op，而不是一条空 DIFF op"))))

;; ══════════════════════════════════════════
;; 顶层包装：实例须命中注册集，容器须 Clojure 持久化形态
;; ══════════════════════════════════════════

(deftest wrap-requires-registered-instance-and-clojure-containers
  (testing "裸类型化实例命中 registry.typeFor 才包成 INSTANCE"
    (let [b      (Box. 7)
          reg    (DataTypeRegistry. [(box-type (DataDiff/empty))])
          wr     (DataItem/wrap reg b)]
      (is (instance? DataItem wr))
      (is (identical? b (.getData ^DataItem wr)))
      (is (thrown-with-msg? IllegalArgumentException
                            #"Invalid data item type"
                            (DataItem/wrap empty-dts b))
          "未注册的类型化实例不得悄悄包成 INSTANCE")))
  (testing "容器判据要求 IPersistentMap / IPersistentVector，不接受 seq / Java 集合"
    (is (instance? DataItem (DataItem/wrap empty-dts {:a 1})))
    (is (instance? DataItem (DataItem/wrap empty-dts [1 2])))
    (doseq [bad [(seq [1 2]) (java.util.HashMap.) (java.util.ArrayList.)]]
      (is (thrown-with-msg? IllegalArgumentException
                            #"Invalid data item type"
                            (DataItem/wrap empty-dts bad))
          (str "非 Clojure 持久化容器必须拒绝: " (pr-str bad)))))
  (testing "DataItem / 裸标量仍按顶层形态原样分派"
    (let [it (item 9)]
      (is (identical? it (DataItem/wrap empty-dts it)))
      (is (= 9 (.getData ^DataItem (DataItem/wrap empty-dts 9))))
      (is (nil? (.getData ^DataItem (DataItem/wrap empty-dts nil)))))))

;; 方便直接跑单个命名空间：
;; (clojure.test/run-tests 'top.kzre.krro.core.data-test)
