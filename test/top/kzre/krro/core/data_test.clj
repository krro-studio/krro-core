(ns top.kzre.krro.core.data-test
  "top.kzre.krro.core.data 的测试套件。

   运行前需先编译同包 Java 接口并把编译产物放进 classpath：
     javac -d classes $(find java -name '*.java')
     clojure -Sdeps '{:paths [\"src\" \"test\" \"classes\"]}' -M -e \\
       \"(require 'top.kzre.krro.core.data-test)(clojure.test/run-tests 'top.kzre.krro.core.data-test)\""
  (:require [clojure.test :refer :all]
            [top.kzre.krro.core.data :as d])
  (:import [top.kzre.krro.core.data DataDiff DataTypeRegistry IDiff IDataType IProxy
            Oplog Oplog$Kind]))

;; ══════════════════════════════════════════
;; fixtures
;; ══════════════════════════════════════════

(def ^:private root {:a [1 2 3], :b {:x 1}})
(def ^:private u1   {:a [1 9],    :b {:x 1, :y 2}})
(def ^:private u2   {:a [1 9 8 7], :b {:x 5}})
(def ^:private u1b  {:a [1 9 4],  :b {:x 1, :y 2, :z 0}})
(def ^:private u1c  {:a [],       :b {:x 1, :y 2, :z 0, :w 7}})

;; nil = 根虚拟节点；其余为 entry idx
(def ^:private snapshots
  {nil root, 0 u1, 1 u2, 2 u1b, 3 u1c})

;; 故意各不相同、含嵌套与任意 key：引擎不得解释 metadata 内容
(def ^:private metas
  {0 {:tag "root->u1"}
   1 {:tag "u1->u2", :actor "alice", :nested {:x 1, :v [2 3]}}
   2 {:ts 42, :branch :b}
   3 {}})

(defn- history-of  [db] (:diff-history db))
(defn- entries-of  [db] (:entries (history-of db)))
(defn- current-of  [db] (:current-idx (history-of db)))
(defn- metadata-of [db idx] (:metadata (d/entry-at db idx)))

(defn- branched-db
  "构造一条含分支的 undo-tree：

     nil ─ 0(u1) ─ 1(u2)
             └─ 2(u1b) ─ 3(u1c)

   返回 current-idx = 3、:data = u1c 的 db。
   entry 1 与 2 是兄弟分支，正好用来验证 AOF 不能顺序重放。"
  []
  (-> (d/make-db [] root)
      (d/db-update u1 (get metas 0))       ; 0，parent = nil
      (d/db-update u2 (get metas 1))       ; 1，parent = 0
      (d/db-update 0 u1b (get metas 2))    ; 2，parent = 0（任意节点开分支）
      (d/db-update 2 u1c (get metas 3))))  ; 3，parent = 2

(defn- write-old-new
  "IDataType 的差分流约定：[int old-len][old utf8][int nxt-len][nxt utf8]。
   流里只有值，不含 IDiff / DataDiff 对象；不关闭 out，生命周期归调用方。"
  [^java.io.OutputStream out ^String old ^String nxt]
  (let [dos (java.io.DataOutputStream. out)
        ob  (.getBytes old "UTF-8")
        nb  (.getBytes nxt "UTF-8")]
    (.writeInt dos (alength ob))
    (.write dos ob)
    (.writeInt dos (alength nb))
    (.write dos nb)
    (.flush dos)))

(defn- read-old-new [^java.io.InputStream in]
  (let [dis (java.io.DataInputStream. in)
        oa  (byte-array (.readInt dis))]
    (.readFully dis oa)
    (let [na (byte-array (.readInt dis))]
      (.readFully dis na)
      [(String. oa "UTF-8") (String. na "UTF-8")])))

(defn- read-all-string [^java.io.InputStream in]
  (let [baos (java.io.ByteArrayOutputStream.)
        buf  (byte-array 256)]
    (loop []
      (let [n (.read in buf)]
        (when (pos? n)
          (.write baos buf 0 n)
          (recur))))
    (String. (.toByteArray baos) "UTF-8")))

(defn- constant-diff [old nxt]
  (DataDiff.
    (reify IDiff (apply [_ _] nxt))
    (reify IDiff (apply [_ _] old))))

(defn- string-dt
  "把 String 注册成自定义叶子类型；差分用两个互逆 IDiff 表达。

   内存态 :diff op 直接持有 DataDiff 对象，应用不做序列化往返；
   writeDiff / readDiff 只在落盘与读盘边界兑现流约定。"
  []
  (reify IDataType
    (typeKey [_] :krro/string)
    (typeClass [_] String)
    (writeInstance [_ out inst]
      (.write ^java.io.OutputStream out (.getBytes ^String inst "UTF-8")))
    (readInstance [_ in] (read-all-string in))
    ;; 常量变换忽略入参，故用 apply/undo 在 nil 上取出 nxt/old 写进流
    (writeDiff [_ out diff]
      (write-old-new out (.undo ^DataDiff diff nil)
                         (.apply ^DataDiff diff nil)))
    (readDiff [_ in]
      (let [[old nxt] (read-old-new in)]
        (constant-diff old nxt)))
    (diff [_ old nxt] (constant-diff old nxt))))

(defn- string-proxy [] (reify IProxy (materialize [_] "proxied")))

;; 注册表是 Java DataTypeRegistry 实例，不再是 Clojure map。
;; 只有 diff-at 需要它（判叶子是否已注册）；op 应用链不需要。
(def ^:private empty-dts (DataTypeRegistry. []))

(defn- op-signature [^Oplog op]
  [(.getValue (.getKind op)) (vec (.getPath op))
   (some-> (.getOldItem op) .getData)
   (some-> (.getNewItem op) .getData)
   (.getTypeKey op)])

;; 私有函数通过 var 间接调用（避免依赖编译器对 private var 的直接引用规则）
(def ^:private diff-at
  (ns-resolve 'top.kzre.krro.core.data 'diff-at))
(def ^:private apply-ops-forward
  (ns-resolve 'top.kzre.krro.core.data 'apply-ops-forward))
(def ^:private apply-ops-backward
  (ns-resolve 'top.kzre.krro.core.data 'apply-ops-backward))
(def ^:private cmp-key
  (ns-resolve 'top.kzre.krro.core.data 'cmp-key))

;; ══════════════════════════════════════════
;; 构造
;; ══════════════════════════════════════════

(deftest make-db-test
  (testing "初始 db：data = 根数据，history 为空，current-idx = nil"
    (let [db (d/make-db [] root)
          h  (:diff-history db)]
      (is (= root (:data db)))
      (is (= [] (:entries h)))
      (is (= {} (:children h)))
      (is (nil? (:current-idx h)))
      (is (nil? (d/current-entry db)))
      (is (= [] (d/history-path db)))
      (is (= [] (d/history-path-at db nil)))
      (is (= root (d/data-at db nil)))))
  (testing ":data-types 直接持有 Java DataTypeRegistry 实例（不自建 map）"
    (let [dt  (string-dt)
          db  (d/make-db [dt] root)
          reg ^DataTypeRegistry (:data-types db)]
      (is (instance? DataTypeRegistry reg))
      (is (identical? dt (.typeFor reg "x")))
      (is (identical? dt (.getType reg :krro/string)))
      (is (nil? (.typeFor reg (Object.))))
      (is (nil? (.getType reg :unknown/key))))))

;; ══════════════════════════════════════════
;; 写 API
;; ══════════════════════════════════════════

(deftest db-update-test
  (testing "2-arity：在 current（nil 根）处追加一条 entry"
    (let [db0 (d/make-db [] root)
          db1 (d/db-update db0 u1)
          h   (:diff-history db1)
          e   (nth (:entries h) 0)]
      (is (= u1 (:data db1)))
      (is (= 1 (count (:entries h))))
      (is (= [0] (get (:children h) nil)))
      (is (nil? (:parent-idx e)))
      (is (= 0 (:current-idx h)))
      (is (seq (:ops e)))
      (is (= {} (:metadata e)))            ; 2-arity 默认 {}，引擎不生成时间戳
      (is (= u1 (d/data-at db1 0)))
      (is (= root (d/data-at db1 nil)))))
  (testing "3-arity：current 处显式传入 metadata，整包原样落到 DiffEntry"
    (let [m   {:who "bob", :nested {:k [1 2]}, :ts 7}
          db  (-> (d/make-db [] root) (d/db-update u1 m))
          e   (first (entries-of db))]
      (is (= m (:metadata e)))
      (is (identical? m (:metadata e)))    ; 不拷贝、不解释、不补充字段
      (is (= ["metadata" "ops" "parent-idx"]
             (vec (sort (map name (keys (into {} e)))))))))
  (testing "ops 为空时返回 db 本身（含结构相同但非 identical 的新 map）"
    (let [db (d/make-db [] root)]
      (is (identical? db (d/db-update db root)))
      (is (identical? db (d/db-update db (into {} root))))))
  (testing "3-arity：在任意节点开分支，entries append-only 不覆盖旧 entry"
    (let [db (branched-db)
          h  (:diff-history db)
          es (:entries h)]
      (is (= 4 (count es)))
      (is (= [nil 0 0 2] (mapv :parent-idx es)))
      (is (= {nil [0], 0 [1 2], 2 [3]} (:children h)))
      (is (= 3 (:current-idx h)))
      (is (= u1c (:data db)))
      (is (= (mapv #(get metas %) [0 1 2 3]) (mapv :metadata es)))
      ;; 原分支仍然在，undo 后 update 不截断
      (is (= u2 (d/data-at db 1)))
      (is (= [0 1] (d/history-path-at db 1))))))

(deftest db-undo-test
  (testing "撤销当前节点：data 与 current-idx 同步回退，entries/children 不变"
    (let [db  (branched-db)
          h0  (:diff-history db)
          db' (d/db-undo db)
          h1  (:diff-history db')]
      (is (= u1b (:data db')))
      (is (= 2 (:current-idx h1)))
      (is (= (:entries h0) (:entries h1)))
      (is (= (:children h0) (:children h1)))
      ;; 持久数据结构，原 db 不受影响
      (is (= u1c (:data db)))
      (is (= 3 (:current-idx h0)))))
  (testing "根处 undo 抛 ExceptionInfo"
    (is (thrown? clojure.lang.ExceptionInfo
                 (d/db-undo (d/make-db [] root))))))

(deftest db-redo-test
  (testing "无参数选最新 child（索引最大）"
    (let [db  (d/db-jump (branched-db) 0)
          db' (d/db-redo db)]
      (is (= 2 (current-of db')))
      (is (= u1b (:data db')))))
  (testing "带 target-idx 选指定 child"
    (let [db  (d/db-jump (branched-db) 0)
          db' (d/db-redo db 1)]
      (is (= 1 (current-of db')))
      (is (= u2 (:data db')))))
  (testing "非法 target / 无 child 时抛异常"
    (let [db (d/db-jump (branched-db) 0)]
      (is (thrown? clojure.lang.ExceptionInfo (d/db-redo db 3)))
      (is (thrown? clojure.lang.ExceptionInfo (d/db-redo db 99)))
      (is (thrown? clojure.lang.ExceptionInfo (d/db-redo (branched-db)))))))

(deftest db-jump-test
  (testing "跳到自身返回同一个 db；跳 nil 回到根"
    (let [db (branched-db)]
      (is (identical? db (d/db-jump db 3)))
      (is (= root (:data (d/db-jump db nil))))
      (is (nil? (current-of (d/db-jump db nil))))))
  (testing "祖先 / 子树 / 兄弟分支后代，data 均等于目标快照"
    (let [db (branched-db)]
      (doseq [[idx snap] snapshots]
        (let [db' (d/db-jump db idx)]
          (is (= idx (current-of db')) (str "jump current -> " idx))
          (is (= snap (:data db'))     (str "jump data -> " idx))))))
  (testing "越界 idx 抛异常且不修改原 db"
    (let [db (branched-db)]
      (is (thrown? clojure.lang.ExceptionInfo (d/db-jump db 99)))
      (is (= u1c (:data db)))
      (is (= 3 (current-of db))))))

;; ══════════════════════════════════════════
;; 任意起点读（纯函数）
;; ══════════════════════════════════════════

(deftest read-data-test
  (testing "data-at 从 current 读任意目标，纯函数不移动游标"
    (let [db (branched-db)]
      (doseq [[idx snap] snapshots]
        (is (= snap (d/data-at db idx)) (str "data-at " idx))
        (is (= 3 (current-of db)))
        (is (= u1c (:data db))))))
  (testing "data-between：任意起点 → 任意终点（全部 5×5 组合）"
    (let [db (branched-db)]
      (doseq [[from base] snapshots
              [to   snap] snapshots]
        (is (= snap (d/data-between db base from to))
            (str "data-between " from " -> " to)))))
  (testing "rebuild-data：从 root-data 沿 root → target 单步重建"
    (let [db (branched-db)]
      (doseq [[idx snap] snapshots]
        (is (= snap (d/rebuild-data db root idx))
            (str "rebuild-data " idx))))))

(deftest topology-read-test
  (let [db (branched-db)]
    (testing "entry-at / current-entry"
      (is (nil? (d/entry-at db nil)))
      (is (= 0 (:parent-idx (d/entry-at db 1))))
      (is (= (d/entry-at db 3) (d/current-entry db)))
      (is (thrown? clojure.lang.ExceptionInfo (d/entry-at db 99))))
    (testing "children-of / parent-of"
      (is (= [0] (d/children-of db nil)))
      (is (= [1 2] (d/children-of db 0)))
      (is (= [3] (d/children-of db 2)))
      (is (= [] (d/children-of db 3)))
      (is (nil? (d/parent-of db nil)))
      (is (= 0 (d/parent-of db 2)))
      (is (= 2 (d/parent-of db 3))))
    (testing "branches-at / branches"
      (is (= [0] (mapv :idx (d/branches-at db nil))))
      (is (= [1 2] (mapv :idx (d/branches-at db 0))))
      (is (= [3] (mapv :idx (d/branches-at db 2))))
      (is (= [] (mapv :idx (d/branches db))))     ; current = 3，无 child
      (is (= [1 2] (mapv :idx (d/branches (d/db-jump db 0)))))
      (let [b (first (d/branches-at db 0))]
        (is (= 1 (:idx b)))
        (is (= 0 (:parent-idx b)))
        (is (= (get metas 1) (:metadata b)))
        (is (pos? (:op-count b)))))
    (testing "history-path-at / history-path"
      (is (= [] (d/history-path-at db nil)))
      (is (= [0] (d/history-path-at db 0)))
      (is (= [0 1] (d/history-path-at db 1)))
      (is (= [0 2] (d/history-path-at db 2)))
      (is (= [0 2 3] (d/history-path-at db 3)))
      (is (= [0 2 3] (d/history-path db))))
    (testing "subtree-idxs / tips"
      (is (= [0 1 2 3] (d/subtree-idxs db nil)))
      (is (= [1 2 3] (d/subtree-idxs db 0)))
      (is (= [3] (d/subtree-idxs db 2)))
      (is (= [] (d/subtree-idxs db 3)))
      (is (= [1 3] (d/tips db))))
    (testing "ancestors-vec / lca-idx"
      (let [es (entries-of db)]
        (is (= [3 2 0] (d/ancestors-vec es 3)))
        (is (= [1 0] (d/ancestors-vec es 1)))
        (is (= 0 (d/lca-idx es 1 2)))
        (is (= 0 (d/lca-idx es 1 3)))
        (is (= 2 (d/lca-idx es 3 2)))
        (is (nil? (d/lca-idx es 0 nil)))))
    (testing "path-between：LCA 单步计划"
      (is (= {:lca 0, :up [3 2], :down [1]}
             (d/path-between db 3 1)))
      (is (= {:lca nil, :up [3 2 0], :down []}
             (d/path-between db 3 nil)))
      (is (= {:lca nil, :up [], :down [0 2 3]}
             (d/path-between db nil 3)))
      (is (= {:lca 3, :up [], :down []}
             (d/path-between db 3 3))))
    (testing "apply-steps 与 data-between 等价"
      (let [es (entries-of db)]
        (is (= u2 (d/apply-steps es u1c
                                 (d/path-between db 3 1))))
        (is (= root (d/apply-steps es u1c
                                   (d/path-between db 3 nil))))))))

;; ══════════════════════════════════════════
;; ops 单步应用顺序（互逆变换）
;; ══════════════════════════════════════════

(deftest ops-inverse-test
  (testing "forward 命中 new、backward 回到 old（全部 old→new 组合）"
    (doseq [[old nw] (for [a (vals snapshots) b (vals snapshots)] [a b])]
      (let [ops (diff-at empty-dts [] old nw)]
        (is (= nw (apply-ops-forward old ops)))
        (is (= old (apply-ops-backward nw ops))))))
  (testing "vector 尾部连续删除/插入 + 混合类型 key 不抛异常"
    (let [old {:a [1 2 3 4], :k 1, :m {:z 0}}
          nw  {:a [9], :k 1, :m {:z 0}, 2 "two", :new-key {:deep [1]}}
          ops (diff-at empty-dts [] old nw)]
      (is (= nw (apply-ops-forward old ops)))
      (is (= old (apply-ops-backward nw ops)))))
  (testing "根为 vector 时插入/删除元素"
    (let [old [1 2 3]
          nw  [1 2 3 4 5]
          ops (diff-at empty-dts [] old nw)]
      (is (= nw (apply-ops-forward old ops)))
      (is (= old (apply-ops-backward nw ops)))
      (is (= [1 2] (apply-ops-forward [1 2 3]
                                      (diff-at empty-dts [] [1 2 3] [1 2]))))))
  (testing "cmp-key 对混合类型 key 可比较"
    (is (integer? (cmp-key 1 2)))
    (is (integer? (cmp-key :a 1)))
    (is (integer? (cmp-key "a" :b)))))

;; ══════════════════════════════════════════
;; Java 对外接口：自定义类型 / 代理 / 校验
;; ══════════════════════════════════════════

(deftest custom-type-and-proxy-test
  (let [dt  (string-dt)
        dts (DataTypeRegistry. [dt])]
    (testing "同 class 且已注册 → DIFF op 直接持有 DataDiff，应用无字节往返"
      (let [ops (diff-at dts [] {:s "a"} {:s "b"})
            op  (first ops)
            dd  (.getDiff ^Oplog op)]
        (is (= 1 (count ops)))
        (is (= Oplog$Kind/DIFF (.getKind ^Oplog op)))
        (is (= :krro/string (.getTypeKey ^Oplog op)))
        (is (instance? DataDiff dd))
        (is (= "b" (.apply ^DataDiff dd "a")))
        (is (= "a" (.undo ^DataDiff dd "b")))
        (is (= {:s "b"} (apply-ops-forward {:s "a"} ops)))
        (is (= {:s "a"} (apply-ops-backward {:s "b"} ops)))))
    (testing "落盘/读盘边界由 IDataType 的流读写兑现"
      (let [baos (java.io.ByteArrayOutputStream.)]
        (.writeDiff ^IDataType dt baos (.diff ^IDataType dt "old" "new"))
        (let [rd (.readDiff ^IDataType dt
                            (java.io.ByteArrayInputStream. (.toByteArray baos)))]
          (is (= "new" (.apply ^DataDiff rd "old")))
          (is (= "old" (.undo ^DataDiff rd "new")))))
      (let [baos (java.io.ByteArrayOutputStream.)]
        (.writeInstance ^IDataType dt baos "中文")
        (is (= "中文" (.readInstance ^IDataType dt
                        (java.io.ByteArrayInputStream. (.toByteArray baos)))))))
    (testing "已注册类型 vs 标量 / 容器 → REPLACE op"
      (doseq [nw [{:s 42} {:s [1 2]} {:s {:nested 1}}]]
        (let [ops (diff-at dts [] {:s "a"} nw)]
          (is (= Oplog$Kind/REPLACE (.getKind ^Oplog (first ops))))
          (is (= nw (apply-ops-forward {:s "a"} ops)))
          (is (= {:s "a"} (apply-ops-backward nw ops))))))
    (testing "IProxy 仅在 diff / apply 阶段被 materialize"
      (let [px  (string-proxy)
            db  (d/make-db [dt] {:s px})
            db' (d/db-update db {:s "real"})]
        (is (= {:s "real"} (:data db')))
        (is (= {:s "real"} (d/data-at db' (current-of db'))))
        ;; undo 走 DIFF op 的 .undo，得到物化值而非原 proxy 对象
        (is (= {:s "proxied"} (:data (d/db-undo db'))))
        ;; 原 db 的 :data 里仍是同一个 proxy 对象，未被就地修改
        (is (identical? px (get-in db [:data :s])))))
    (testing "未注册非标量叶子抛 ExceptionInfo"
      (is (thrown? clojure.lang.ExceptionInfo
                   (diff-at dts [] {:s "a"} {:s (Object.)})))
      (is (thrown? clojure.lang.ExceptionInfo
                   (diff-at dts [] {:s (Object.)} {:s (Object.)}))))
    (testing "注册类型实例参与 db-update / db-undo"
      (let [db  (d/make-db [dt] root)
            db1 (d/db-update db {:s "a"})
            db2 (d/db-update db1 {:s "b"})]
        (is (= {:s "b"} (:data db2)))
        (is (= {:s "a"} (:data (d/db-undo db2))))
        (is (= {:s "b"} (:data (d/db-redo (d/db-undo db2)))))))))

;; ══════════════════════════════════════════
;; metadata：应用层整包传入，引擎不管内容
;; ══════════════════════════════════════════

(deftest metadata-test
  (testing "DiffEntry 只有 parent-idx / ops / metadata 三字段，无 timestamp"
    (let [e (first (entries-of (branched-db)))]
      (is (= #{:parent-idx :ops :metadata} (set (keys (into {} e)))))
      (is (not (contains? (into {} e) :timestamp)))))
  (testing "四条 entry 的 metadata 各自原样保留，互不串味"
    (let [db (branched-db)]
      (doseq [i [0 1 2 3]]
        (is (= (get metas i) (metadata-of db i)) (str "entry " i))
        (is (identical? (get metas i) (metadata-of db i))))))
  (testing "branches-at 透出 :metadata，且与 entry 一致"
    (let [db (branched-db)]
      (doseq [[i b] (map vector [1 2] (d/branches-at db 0))]
        (is (= (get metas i) (:metadata b)))
        (is (= (metadata-of db i) (:metadata b))))))
  (testing "metadata 不参与任何计算：换掉内容，data 与拓扑完全一致"
    (let [plain (-> (d/make-db [] root)
                    (d/db-update u1 {})
                    (d/db-update u2 {})
                    (d/db-update 0 u1b {})
                    (d/db-update 2 u1c {}))
          rich  (branched-db)]
      (is (= (:data plain) (:data rich)))
      (is (= (:children (history-of plain)) (:children (history-of rich))))
      (is (= (mapv :parent-idx (entries-of plain))
             (mapv :parent-idx (entries-of rich))))
      (is (= (mapv #(mapv op-signature (:ops %)) (entries-of plain))
             (mapv #(mapv op-signature (:ops %)) (entries-of rich))))
      (is (= (d/path-between plain 3 1) (d/path-between rich 3 1)))
      (is (= (d/data-at plain 1) (d/data-at rich 1)))))
  (testing "可以是任意形状，引擎不校验也不解释"
    (let [db (-> (d/make-db [] root)
                 (d/db-update u1 {:anything [1 {:deep 2}] :nil nil}))]
      (is (= {:anything [1 {:deep 2}] :nil nil} (metadata-of db 0)))
      (is (= u1 (:data db))))))

;; ══════════════════════════════════════════
;; AOF 加载
;; ══════════════════════════════════════════

(deftest load-db-test
  (testing "AOF 加载：entries/children 对齐，data 沿 root → current 单步重建"
    (let [db          (branched-db)
          disk-entries (entries-of db)
          loaded      (d/load-db [] root disk-entries)
          h           (:diff-history loaded)]
      (is (= disk-entries (entries-of loaded)))
      (is (= (mapv #(get metas %) [0 1 2 3]) (mapv :metadata (entries-of loaded))))
      (is (= (:children (history-of db)) (:children h)))
      (is (= 3 (:current-idx h)))
      (is (= u1c (:data loaded)))
      (is (= root (d/data-at loaded nil)))
      (is (= u2 (d/data-at loaded 1)))))
  (testing "含分支的 AOF 不能顺序 apply 所有 ops（反例保护）"
    (let [es    (entries-of (branched-db))
          naive (reduce (fn [acc e] (apply-ops-forward acc (:ops e)))
                        root es)]
      (is (not= u1c naive))
      (is (= u1c (:data (d/load-db [] root es))))))
  (testing "空 AOF：current-idx = nil，data = root"
    (let [loaded (d/load-db [] root [])]
      (is (nil? (current-of loaded)))
      (is (= root (:data loaded)))
      (is (= [] (entries-of loaded)))))
  (testing "AOF parent 越界抛 ExceptionInfo"
    (let [bad (d/->DiffEntry 99 [] {})]
      (is (thrown? clojure.lang.ExceptionInfo
                   (d/load-db [] root [bad]))))))

;; 方便直接跑单个命名空间：
;; (clojure.test/run-tests 'top.kzre.krro.core.data-test)
