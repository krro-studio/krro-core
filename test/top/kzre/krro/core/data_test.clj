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
  (:import [top.kzre.krro.core.data DataDiff DataItem DataItemDiff DatabaseDiff DataKind
            DataTypeRegistry Databases Databases$DatabaseDiffSpec IDataType IProxy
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

(defn- item [v] (DataItem/wrap v))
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
  (testing "包装只在顶层：内部 DataItem INSTANCE 叶子是值形态，不能递归剥掉"
    (let [proxy (reify IProxy (materialize [_] "x"))
          ;; INSTANCE 叶子由调用方自己包装，core 不做保护性重建
          it    (item {:a [1 {:blob (DataItem/instance proxy)}]})
          back  (value->data it)]
      (is (map? back) "载荷本身就是 Clojure 持久化容器，assoc-in 可用")
      (is (= 1 (get-in back [:a 0])))
      (let [leaf (get-in back [:a 1 :blob])]
        (is (instance? DataItem leaf) "INSTANCE 叶子必须原样保留")
        (is (= DataKind/INSTANCE (.getKind ^DataItem leaf)))
        (is (identical? proxy (.getData ^DataItem leaf))))
      (is (identical? (get-in back [:a 1 :blob])
                      (get-in (value->data back) [:a 1 :blob]))
          "再走一次边界也不剥叶子")
      (is (identical? back (value->data back)) "展开态幂等，零构造"))))

(deftest only-instance-leaves-and-path-root-are-wrapped
  (testing "标量糖 + 容器糖：类型化实例叶子由调用方自己包，path 根由 core 包"
    (let [proxy (reify IProxy (materialize [_] "x"))
          leaf  (DataItem/instance proxy)
          it    (item {:a [1 nil :k "s"]
                                        :blob leaf})
          m     (.getData ^DataItem it)]
      (is (instance? DataItem it))
      (is (identical? m (.getData ^DataItem it)) "顶层包装零重建、零拷贝")
      (let [l (.get ^java.util.Map m :a)]
        (doseq [x l]
          (is (not (instance? DataItem x)) (str "裸标量子项不包装: " (pr-str x))))
        (is (= [1 nil :k "s"] (vec l))))
      (let [b (.get ^java.util.Map m :blob)]
        (is (identical? leaf b) "调用方包装的 INSTANCE 叶子原样保留")
        (is (= DataKind/INSTANCE (.getKind ^DataItem b)))
        (is (identical? proxy (.getData ^DataItem b)))))))

(deftest illegal-top-level-value-is-rejected-not-repaired
  (testing "顶层不是标量 / Clojure 容器 / DataItem 时直接抛，不替用户修补"
    (let [proxy (reify IProxy (materialize [_] "x"))]
      (is (thrown-with-msg? IllegalArgumentException
                            #"Invalid value in data type"
                            (item proxy))
          "裸 IProxy 不自动补成 INSTANCE，让用户自己包")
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

;; 方便直接跑单个命名空间：
;; (clojure.test/run-tests 'top.kzre.krro.core.data-test)
