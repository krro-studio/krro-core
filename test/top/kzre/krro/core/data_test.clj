(ns top.kzre.krro.core.data-test
  "top.kzre.krro.core.data 的 diff 求值内核测试。

   Clojure 侧已退化为 IDiff 实现者：不再有 Database / DiffEntry / DBHistory
   record，也不持有内存态。本套件只测 diff 求值、ops 应用与值树转换。
   Session / DBManager 的测试见 dbsession-test。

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

(def ^:private empty-dts (DataTypeRegistry. []))

;; 私有求值内核通过 var 间接调用
(def ^:private diff-at            (ns-resolve 'top.kzre.krro.core.data 'diff-at))
(def ^:private apply-ops-forward  (ns-resolve 'top.kzre.krro.core.data 'apply-ops-forward))
(def ^:private apply-ops-backward (ns-resolve 'top.kzre.krro.core.data 'apply-ops-backward))
(def ^:private ->data-item        (ns-resolve 'top.kzre.krro.core.data '->data-item))
(def ^:private value->data (ns-resolve 'top.kzre.krro.core.data 'value->data))

(defn- ops-for [old new] (diff-at empty-dts [] old new))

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

(deftest container-children-stay-bare
  (let [it (->data-item empty-dts {:a [1 {:b 2}]})
        m  (.getData ^DataItem it)]
    (is (instance? java.util.Map m))
    (let [v (.get ^java.util.Map m :a)]
      (is (instance? java.util.List v))
      (is (instance? DataItem (.get ^java.util.List v 0))))))

;; ══════════════════════════════════════════
;; RT 注入的 SPI：两个 Diff 接口 + Session 供能点
;; ══════════════════════════════════════════

(defn- item [v] (->data-item empty-dts v))
(defn- items [& vs] (java.util.ArrayList. (map item vs)))

(deftest rt-var-binds-spec
  (is (instance? Databases$DatabaseDiffSpec
                 (deref (clojure.lang.RT/var "top.kzre.krro.core.data" "db-diff-spec"))))
  (is (identical? d/db-diff-spec
                  (deref (clojure.lang.RT/var "top.kzre.krro.core.data" "db-diff-spec")))))

(deftest database-diff-moves-root
  (let [dd (Databases/createDatabaseDiff empty-dts (items root u1))]
    (is (instance? DatabaseDiff dd))
    (is (instance? DataItemDiff dd))
    (is (= u1 (value->data (.apply dd (item root)))))))

(deftest data-item-diff-moves-item
  (let [di (Databases/createDataItemDiff empty-dts (items root u1))]
    (is (instance? DataItemDiff di))
    (is (= u1 (value->data (.apply di (item root)))))))

(deftest spi-diff-returns-closed-ops
  (let [ops (.diff ^Databases$DatabaseDiffSpec d/db-diff-spec
                   empty-dts (items root u1))]
    (is (every? #(instance? Oplog %) ops))
    (is (= u1 (apply-ops-forward root ops)))))

(deftest spi-applyops-does-not-modify-base
  (let [ops  (ops-for root u1)
        base (item root)
        out  (.applyOps ^Databases$DatabaseDiffSpec d/db-diff-spec
                        empty-dts ops true base)]
    (is (= u1 (value->data out)))
    (is (= root (value->data base)))))

;; 方便直接跑单个命名空间：
;; (clojure.test/run-tests 'top.kzre.krro.core.data-test)
