(ns top.kzre.krro.core.data-test
  "top.kzre.krro.core.data 的 diff 求值内核测试。

   Clojure 侧已退化为 IDiff 实现者：不再有 Database / DiffEntry / DBHistory
   record，也不持有内存态。本套件只测 diff 求值、值树转换与 RT 注入 SPI；
   ops 的结构应用由 core 的 Java 应用器 DataItemDiffImpl 唯一承担，这里经
   Databases/wrapDataItemDiff 间接验证其正反向互逆。Session / DBManager 的测试见
   dbsession-test。

   运行前需先编译同包 Java 接口并把编译产物放进 classpath：
     javac -d classes $(find java -name '*.java')
     clojure -Sdeps '{:paths [\"src\" \"test\" \"classes\"]}' -M -e \\
       \"(require 'top.kzre.krro.core.data-test)(clojure.test/run-tests 'top.kzre.krro.core.data-test)\""
  (:require [clojure.test :refer :all]
            [top.kzre.krro.core.data :as d])
  (:import [top.kzre.krro.core.data DataDiff DataItem DataItemDiff DatabaseDiff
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

;; 私有求值内核通过 var 间接调用；ops 应用不再有 Clojure 版本，
;; 统一经 Databases/wrapDataItemDiff 取得 Java 结构应用器验证正反向互逆。
(def ^:private diff-at     (ns-resolve 'top.kzre.krro.core.data 'diff-at))
(def ^:private ->data-item (ns-resolve 'top.kzre.krro.core.data '->data-item))
(def ^:private value->data (ns-resolve 'top.kzre.krro.core.data 'value->data))

(defn- item [v] (->data-item empty-dts v))
(defn- ops-for [old new] (diff-at empty-dts [] old new))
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
    (let [it  (->data-item empty-dts v)
          back (value->data it)]
      (is (instance? DataItem it))
      (is (= v back) (str "roundtrip " (pr-str v))))))

(deftest value->data-is-idempotent-on-expanded-trees
  (testing "DataItem 对用户不可见：展开态直接进边界，不要求先包装"
    (doseq [v [nil 1 2.5 "s" :nothing 'sym \c
               {:a [1 :nothing {:b nil}]} [1 [:k]] root u1]]
      (is (= v (value->data v)) (str "expanded " (pr-str v)))
      (is (= v (value->data (->data-item empty-dts v)))
          (str "closed " (pr-str v)))))
  (testing "混合态：封闭容器里嵌展开态叶子，仍展开成同一棵树"
    (let [it (->data-item empty-dts {:a [1 {:b :nothing}]})
          back (value->data it)]
      (is (= {:a [1 {:b :nothing}]} back))
      (is (= back (value->data back))))))

(deftest container-children-stay-bare
  (let [it (->data-item empty-dts {:a [1 {:b 2}]})
        m  (.getData ^DataItem it)]
    (is (instance? DataItem it) "path 根不得不包成 DataItem")
    (is (instance? java.util.Map m))
    (let [v (.get ^java.util.Map m :a)]
      (is (instance? java.util.List v))
      (is (= 1 (.get ^java.util.List v 0)) "裸标量是糖，不包 DataItem")
      (is (not (instance? DataItem (.get ^java.util.List v 0))))
      (is (= {:b 2} (.get ^java.util.List v 1))))))

(deftest only-instance-leaves-and-path-root-are-wrapped
  (testing "标量糖 + 容器糖：只有类型化实例叶子与 path 根不得不包"
    (let [proxy (reify IProxy (materialize [_] "x"))
          it    (->data-item empty-dts {:a [1 nil :k "s"]
                                        :blob proxy})
          m     (.getData ^DataItem it)]
      (is (instance? DataItem it))
      (let [l (.get ^java.util.Map m :a)]
        (doseq [x l]
          (is (not (instance? DataItem x)) (str "裸标量子项不包装: " (pr-str x))))
        (is (= [1 nil :k "s"] (vec l))))
      (let [b (.get ^java.util.Map m :blob)]
        (is (instance? DataItem b) "IProxy 叶子必须包成 INSTANCE")
        (is (identical? proxy (.getData ^DataItem b)))))))

;; ══════════════════════════════════════════
;; RT 注入的 SPI：门面类型区分 + Java 结构应用器
;; ══════════════════════════════════════════

(deftest rt-var-binds-spec
  (is (instance? Databases$DatabaseDiffSpec
                 (deref (clojure.lang.RT/var "top.kzre.krro.core.data" "db-diff-spec"))))
  (is (identical? d/db-diff-spec
                  (deref (clojure.lang.RT/var "top.kzre.krro.core.data" "db-diff-spec")))))

(deftest database-diff-moves-root
  (let [dd (Databases/createDatabaseDiff empty-dts (item root) (item u1))]
    (is (instance? DatabaseDiff dd))
    (is (instance? DataItemDiff dd))
    (is (= u1 (value->data (.apply dd (item root)))))))

(deftest data-item-diff-moves-item
  (let [di (Databases/createDataItemDiff empty-dts (item root) (item u1))]
    (is (instance? DataItemDiff di))
    (is (= u1 (value->data (.apply di (item root)))))))


(deftest datadiff-inverse-does-not-modify-base
  (let [dd   (.diffDatabase ^Databases$DatabaseDiffSpec d/db-diff-spec
                            empty-dts (item root) (item u1))
        base (item u1)
        back (.inverse dd)]
    (is (instance? DataItemDiff back))
    (is (= root (value->data (.apply back base))))
    (is (= u1 (value->data base)))
    (is (= u1 (value->data (.apply (.inverse back) (item root)))))))

;; 方便直接跑单个命名空间：
;; (clojure.test/run-tests 'top.kzre.krro.core.data-test)
