(ns top.kzre.krro.core.databases-test
  "krro-core 门面、RT 注入点与 IDiff 实现的测试。

   运行前需先编译同包 Java 接口并把编译产物放进 classpath：
     javac -d classes $(find java -name '*.java')
     clojure -Sdeps '{:paths [\"src\" \"test\" \"classes\"]}' -M -e \\
       \"(require 'top.kzre.krro.core.databases-test)(clojure.test/run-tests 'top.kzre.krro.core.databases-test)\""
  (:require [clojure.test :refer :all]
            [top.kzre.krro.core.data :as d])
  (:import [top.kzre.krro.core.data DataItem DataItemDiff DatabaseDiff DataTypeRegistry
            Databases Databases$DatabaseDiffSpec DBDefineResult DBSpecResult
            CheckpointId CommitId DBSnapshotPointer
            DBStateResult DBDiffResult DBStatsResult DBHeadResult
            DBHistoryResult DBJumpResult DBCommitResult DBUpdateResult
            DBCheckpointResult DBLog DBLogResult DBLog$V1 DBLog$Kind DBLogMeta
            DBCompactResult DBHeadCheckpointProtectedException DBSession
            DBManager IProxy]))

(def ^:private types (DataTypeRegistry. []))
(def ^:private old-tree {:a [1 2 3], :b {:x 1}})
(def ^:private new-tree {:a [1 9], :b {:x 5, :y 2}})

(defn- item [v] (#'d/->data-item types v))
(defn- clj  [^DataItem it] (#'d/value->data it))
(defn- items [& vs] (java.util.ArrayList. (map item vs)))
(defn- spec-var [] (clojure.lang.RT/var "top.kzre.krro.core.data" "db-diff-spec"))

;; 指针值类夹具：结果与 DBLog 测试共用的根节点
(def ^:private cp0 (CheckpointId. 0))
(def ^:private c0 (CommitId. 0))
(def ^:private root-ptr (DBSnapshotPointer/reliable cp0 c0 "root-sha"))

;; ══════════════════════════════════════════
;; RT 注入点
;; ══════════════════════════════════════════

(deftest rt-var-binds-database-diff-spec
  (testing "Databases 经 RT.var 取到的正是本 ns 绑定的 SPI 实现"
    (is (instance? Databases$DatabaseDiffSpec (deref (spec-var))))
    (is (identical? d/db-diff-spec (deref (spec-var))))))

(deftest spec-can-be-rebound-and-restored
  (let [orig   (deref (spec-var))
        custom (reify Databases$DatabaseDiffSpec
                 (createDatabaseDiff [_ _ _] nil)
                 (createDataItemDiff [_ _ _] nil)
                 (diff [_ _ _] (java.util.ArrayList.))
                 (applyOps [_ _ _ _ base] base))]
    (try
      (Databases/setDatabaseDiffSpec custom)
      (is (identical? custom (deref (spec-var))))
      (finally
        (Databases/setDatabaseDiffSpec orig)))
    (is (identical? orig (deref (spec-var))))))

;; ══════════════════════════════════════════
;; 两个 Diff 接口由 Clojure 实现
;; ══════════════════════════════════════════

(deftest create-database-diff-moves-root-to-next-state
  (let [dd (Databases/createDatabaseDiff types (items old-tree new-tree))]
    (is (instance? DatabaseDiff dd))
    (is (instance? DataItemDiff dd))
    (is (= new-tree (clj (.apply dd (item old-tree)))))
    (testing "apply 不改写入参"
      (is (= old-tree (clj (item old-tree)))))))

(deftest create-data-item-diff-moves-item-to-next-state
  (let [di (Databases/createDataItemDiff types (items old-tree new-tree))]
    (is (instance? DataItemDiff di))
    (is (false? (instance? DatabaseDiff di)))
    (is (= new-tree (clj (.apply di (item old-tree)))))))

(deftest diff-spec-takes-explicit-list
  (testing "SPI 一律收 java.util.List，不是可变参数"
    (doseq [m (.getDeclaredMethods Databases$DatabaseDiffSpec)]
      (is (every? #(not= (class (make-array top.kzre.krro.core.data.DataItem 0))
                         %) (.getParameterTypes m))))
    (let [m (first (filter #(= "createDatabaseDiff" (.getName %))
                           (.getDeclaredMethods Databases$DatabaseDiffSpec)))]
      (is (= java.util.List (aget (.getParameterTypes m) 1)))
      (is (= 2 (count (.getParameterTypes m))))))
  (testing "Session 内求 diff 的供能点存在且收 List"
    (let [m (first (filter #(= "diff" (.getName %))
                           (.getDeclaredMethods Databases$DatabaseDiffSpec)))]
      (is (= java.util.List (aget (.getParameterTypes m) 1))))))

(deftest diff-of-identical-trees-is-identity
  (let [dd (Databases/createDatabaseDiff types (items old-tree old-tree))]
    (is (= old-tree (clj (.apply dd (item old-tree)))))))

;; ══════════════════════════════════════════
;; 门面的代理约定（吸收旧 Proxies）
;; ══════════════════════════════════════════

(deftest databases-proxy-facade
  (let [p (reify IProxy (materialize [_] "x"))]
    (is (Databases/isProxy p))
    (is (false? (Databases/isProxy 42)))
    (is (= "x" (Databases/realize p)))
    (is (= 42 (Databases/realize 42)))
    (is (= "x" (.orElse (Databases/expect p String) nil)))
    (is (nil? (.orElse (Databases/expect 42 String) nil)))
    (is (= "x" (.orElse (Databases/expect "x" String) nil)))
    (is (false? (.isPresent (Databases/expect nil String))))))

;; ══════════════════════════════════════════
;; DBManager 结果类：唯一定义、无泛型、不返回裸数据
;; ══════════════════════════════════════════

(deftest dbmanager-result-classes
  (let [e (IllegalStateException. "boom")]
    (is (true? (.isSuccess (DBDefineResult/ok))))
    (is (identical? e (.getError (DBDefineResult/fail e))))
    (is (true? (.isSuccess (DBStateResult/ok nil nil))))
    (is (true? (.isSuccess (DBDiffResult/ok nil))))
    (is (true? (.isSuccess (DBStatsResult/ok nil))))
    (is (true? (.isSuccess (DBHeadResult/ok nil nil))))
    (let [r (DBCompactResult/ok 7 nil root-ptr nil)]
      (is (true? (.isSuccess r)))
      (is (= 7 (.getPrunedCount r)))
      (is (= root-ptr (.getKeptCheckpoint r))))
    (is (true? (.isSuccess (DBLogResult/ok nil))))
    (is (identical? e (.getError (DBCompactResult/fail e))))
    (is (true? (.isSuccess (DBHistoryResult/ok nil))))
    (is (true? (.isSuccess (DBUpdateResult/ok nil))))
    (is (identical? e (.getError (DBJumpResult/fail e))))
    (is (true? (.isSuccess (DBCommitResult/ok nil nil))))
    (is (identical? e (.getError (DBCheckpointResult/fail e))))
    (is (true? (.isSuccess (DBSpecResult/ok nil))))
    (is (= 0 (count (.getClasses
                     (clojure.lang.RT/classForName "top.kzre.krro.core.data.DBManager")))))
    (testing "checkpoint 会改头指针：结果必须带新 head，不只是归档字节"
      (is (some? (.getMethod DBCheckpointResult "getHead" (make-array Class 0))))
      (let [r (DBCheckpointResult/ok (CheckpointId. 9) root-ptr nil)]
        (is (= (CheckpointId. 9) (.getCheckpoint r)))
        (is (= root-ptr (.getHead r)))))
    (let [ms (.getDeclaredMethods (clojure.lang.RT/classForName
                                    "top.kzre.krro.core.data.DBManager"))
          names (set (map #(.getName %) ms))]
      (is (= 18 (count ms)))
      (is (contains? names "pathStats"))
      (is (not (contains? names "prune")) "不存在单一 spec 的 prune 方法")
      (doseq [n ["discardCheckpointSubtree" "mergeCommits" "moveCheckpoint"
                 "linearizeHistory" "foldHistory" "discardBeforeHead"
                 "discardBeforeHeadCheckpoint" "rebuildHeadCheckpoint"]]
        (is (contains? names n)))
      (let [compact-names #{"discardCheckpointSubtree" "mergeCommits" "moveCheckpoint"
                         "discardCheckpointCommits"
                         "linearizeHistory" "foldHistory" "discardBeforeHead"
                         "discardBeforeHeadCheckpoint" "rebuildHeadCheckpoint"}
            rets (map #(.getReturnType %)
                      (filter #(contains? compact-names (.getName %)) ms))]
        (is (= 9 (count rets)))
        (is (= #{DBCompactResult} (set rets)) "九个整理方法共用唯一结果类")
        (is (every? #(= DBCompactResult (.getReturnType %))
                    (filter #(contains? compact-names (.getName %)) ms)))
        (doseq [n ["pruneAllFromHead" "pruneCheckpointSubtree" "linearizeFromHead"
                   "collapseHeadChain" "collapseToHeadCheckpoint" "pruneWindow"
                   "pruneOrphans" "keepCheckpoints" "pruneSideBranches"
                   "pruneToHeadCheckpoint"]]
          (is (not (contains? names n)) "旧规范 / 策略性 API 不应在接口上"))
        (is (every? #(re-find #"\.DB\w+Result$" (.getName %)) rets))))
    (testing "13 个结果类都是顶层文件、DB 前缀、无泛型"
      (doseq [n ["DBSpecResult" "DBDefineResult" "DBStateResult"
                 "DBDiffResult" "DBStatsResult" "DBHeadResult"
                 "DBHistoryResult" "DBJumpResult" "DBCommitResult"
                 "DBUpdateResult" "DBCheckpointResult" "DBLogResult"
                 "DBCompactResult"]]
        (let [c (clojure.lang.RT/classForName (str "top.kzre.krro.core.data." n))]
          (is (= 0 (count (.getTypeParameters c))))
          (is (= 0 (count (.getClasses c)))))))))

;; 方便直接跑单个命名空间：
;; (clojure.test/run-tests 'top.kzre.krro.core.databases-test)

;; ══════════════════════════════════════════
;; byte[] metadata 的标准规格：DBLog V1
;; ══════════════════════════════════════════

(deftest dblog-v1-spec
  (testing "MAGIC / version / Kind"
    (is (= "KRDB" (String. DBLog/MAGIC "UTF-8")))
    (is (= 1 DBLog/V1_VERSION))
    (is (= 0 (.getValue DBLog$Kind/COMMIT)))
    (is (= DBLog$Kind/COMPACT (DBLog$Kind/of 3)))
    (is (nil? (DBLog$Kind/of 99))))
  (testing "可靠指针 + 身份字段往返"
    (let [p   (DBSnapshotPointer/reliable (CheckpointId. 2) (CommitId. 7) "abc")
          b   (doto (DBLog$V1/builder)
                (.pointer p) (.kind DBLog$Kind/COMMIT)
                (.message "msg") (.email "e@x") (.username "u")
                (.timestamp (java.util.Date. 12345)))
          log (.build b)
          bs  (.encode log)
          r   (DBLog/decode bs)]
      (is (= 1 (.version log)))
      (is (true? (.isSuccess r)))
      (let [q (.getLog r)]
        (is (= DBLog$Kind/COMMIT (.getKind q)))
        (is (= p (.getPointer q)))
        (is (= "abc" (.getSha (.getPointer q))))
        (is (= 12345 (.getTime (.getTimestamp q))))
        (is (= "msg" (.getMessage q)))
        (is (= "e@x" (.getEmail q)))
        (is (= "u" (.getUsername q))))))
  (testing "sha 可空：不可靠内存指针与可空身份字段"
    (let [p   (DBSnapshotPointer/memory (CheckpointId. 0) (CommitId. 0))
          log (-> (DBLog$V1/builder) (.pointer p) (.kind DBLog$Kind/CHECKPOINT) .build)
          r   (DBLog/decode (.encode log))]
      (is (true? (.isSuccess r)))
      (is (= DBLog$Kind/CHECKPOINT (.getKind (.getLog r))))
      (is (false? (.isReliable (.getPointer (.getLog r)))))
      (is (nil? (.getMessage (.getLog r))))
      (is (some? (.getTimestamp (.getLog r))))))
  (testing "commit == -1：CHECKPOINT 基线位置指针往返，不伪造空提交"
    (let [cp  (CheckpointId. 3)
          p   (DBSnapshotPointer/reliableCheckpoint cp "cp-base-sha")
          log (-> (DBLog$V1/builder) (.pointer p) (.kind DBLog$Kind/CHECKPOINT)
                  (.message "baseline") .build)
          bs  (.encode log)
          r   (DBLog/decode bs)]
      (is (true? (.isSuccess r)))
      (let [q (.getPointer (.getLog r))]
        (is (true? (.isCheckpoint q)))
        (is (nil? (.getCommit q)))
        (is (= cp (.getCheckpoint q)))
        (is (= "cp-base-sha" (.getSha q)))
        (is (= p q)))
      ;; 偏移：MAGIC 0..3 / version 4..7 / kind 8..11 / checkpoint 12..19
      ;; / commit 20..27，基线位置必须编为 -1L（0xFF..0xFF）
      (is (= -1 (aget bs 27)))))
  (testing "commit id 非法值（< -1）以 error 表达"
    (let [p   (DBSnapshotPointer/reliable (CheckpointId. 0) (CommitId. 0) "s")
          log (-> (DBLog$V1/builder) (.pointer p) (.kind DBLog$Kind/HEAD) .build)
          bad (byte-array (.encode log))]
      (doseq [i (range 20 27)] (aset bad i (byte -1)))
      (aset bad 27 (byte -2))
      (is (false? (.isSuccess (DBLog/decode bad))))))
  (testing "损坏块以 error 表达，不抛异常"
    (is (false? (.isSuccess (DBLog/decode nil))))
    (is (false? (.isSuccess (DBLog/decode (byte-array 4)))))
    (let [p   root-ptr
          log (-> (DBLog$V1/builder) (.pointer p) (.kind DBLog$Kind/HEAD) .build)
          bs  (.encode log)]
      (is (false? (.isSuccess
                    (DBLog/decode (byte-array (conj (vec bs) (byte 0)))))))
      ;; 覆写 version 字段（偏移 4..7）为不支持的版本
      (let [bad (byte-array bs)]
        (aset bad 7 (byte 9))
        (is (false? (.isSuccess (DBLog/decode bad))))))))


;; ══════════════════════════════════════════
;; 整理共同规则：HEAD 所在 CHECKPOINT 区域的保护拒绝
;; ══════════════════════════════════════════

(deftest head-checkpoint-protection-is-a-result-error
  (let [x (DBHeadCheckpointProtectedException. root-ptr root-ptr)
        r (DBCompactResult/fail x)]
    (is (false? (.isSuccess r)) "保护拒绝由结果类携带错误信息，不抛异常")
    (is (identical? x (.getError r)))
    (is (= root-ptr (.getHead ^DBHeadCheckpointProtectedException (.getError r))))
    (is (= root-ptr (.getSpecified ^DBHeadCheckpointProtectedException (.getError r))))
    (is (.contains (.getMessage x) "受保护"))))


;; ══════════════════════════════════════════
;; 审计元信息参数类 + 操作成功后返回 DBLog
;; ══════════════════════════════════════════

(deftest db-log-meta-and-success-log
  (testing "DBLogMeta 是显式的审计元信息参数类，三个字段可空"
    (let [m (DBLogMeta/of "msg" "e@x" "u")]
      (is (= "msg" (.getMessage m)))
      (is (= "e@x" (.getEmail m)))
      (is (= "u" (.getUsername m))))
    (let [e (DBLogMeta/empty)]
      (is (nil? (.getMessage e)))
      (is (nil? (.getEmail e)))
      (is (nil? (.getUsername e))))
    (is (= 0 (count (.getTypeParameters DBLogMeta)))))
  (testing "四类写记录操作成功结果都携带 DBLog"
    (doseq [c [DBCommitResult DBCheckpointResult DBHeadResult DBCompactResult]]
      (is (some? (.getMethod c "getLog" (make-array Class 0)))))
    (let [log (-> (DBLog$V1/builder) (.pointer root-ptr)
                  (.kind DBLog$Kind/COMPACT) (.meta (DBLogMeta/of "m" "e" "u")) .build)]
      (is (identical? log (.getLog (DBCompactResult/ok 1 root-ptr root-ptr log))))
      (is (identical? log (.getLog (DBHeadResult/ok root-ptr log))))
      (is (identical? log (.getLog (DBCommitResult/ok root-ptr log))))
      (is (identical? log (.getLog (DBCheckpointResult/ok cp0 root-ptr log))))
      (is (nil? (.getLog (DBCompactResult/fail (IllegalStateException. "x")))))))
  (testing "commit / checkpoint 收 DBLogMeta，不散落字段"
    (doseq [[n want] [["commit" 4] ["checkpoint" 3]]
            :let [ms (filter #(= n (.getName %))
                             (.getDeclaredMethods
                               (clojure.lang.RT/classForName
                                 "top.kzre.krro.core.data.DBManager")))]]
      (is (= 1 (count ms)))
      (is (= want (count (.getParameterTypes (first ms)))))
      (is (= DBLogMeta (last (.getParameterTypes (first ms)))))))
  (testing "DBSession 用 jump 做节点跳转，不存在 checkout / 任意基点提交"
    (let [names (set (map #(.getName %) (.getDeclaredMethods DBSession)))]
      (is (contains? names "jump"))
      (is (not (contains? names "checkout")))
      (let [j (first (filter #(= "jump" (.getName %)) (.getDeclaredMethods DBSession)))]
        (is (= DBJumpResult (.getReturnType j))))
      (let [c (filter #(= "commit" (.getName %)) (.getDeclaredMethods DBSession))]
        (is (= 2 (count c)))
        (is (every? #(= DBUpdateResult (.getReturnType %)) c))
        (is (some #(= [DBSnapshotPointer DataItem DBLogMeta]
                      (vec (.getParameterTypes %))) c))))))


;; ══════════════════════════════════════════
;; CHECKPOINT 的 message 准入 + 依赖注入 / 服务查找契约
;; ══════════════════════════════════════════

(deftest checkpoint-message-and-configuration-contracts
  (testing "DBSession 只允许带 DBLogMeta 的 checkpoint"
    (let [cps (filter #(= "checkpoint" (.getName %))
                      (.getDeclaredMethods DBSession))]
      (is (= 1 (count cps)))
      (is (= [DBLogMeta] (vec (.getParameterTypes (first cps)))))))
  (testing "DBManager.checkpoint 收参数类，且契约注明 message 必须"
    (let [m (first (filter #(= "checkpoint" (.getName %))
                           (.getDeclaredMethods
                             (clojure.lang.RT/classForName
                               "top.kzre.krro.core.data.DBManager"))))]
      (is (= 3 (count (.getParameterTypes m))))
      (is (= DBLogMeta (last (.getParameterTypes m))))))
  (testing "可配置化：四对 getter/setter 直接在 DBSession 上"
    (let [ms (.getDeclaredMethods DBSession)
          by-name (into {} (map (fn [m] [(.getName m) m]) ms))]
      (doseq [[n ret params] [["getMaxDiffCacheSize" Integer/TYPE []]
                              ["setMaxDiffCacheSize" Void/TYPE [Integer/TYPE]]
                              ["isAutoPrune" Boolean/TYPE []]
                              ["setAutoPrune" Void/TYPE [Boolean/TYPE]]
                              ["isCacheLinearDiff" Boolean/TYPE []]
                              ["setCacheLinearDiff" Void/TYPE [Boolean/TYPE]]
                              ["isClearCommitOnCheckpoint" Boolean/TYPE []]
                              ["setClearCommitOnCheckpoint" Void/TYPE [Boolean/TYPE]]]]
        (let [m (get by-name n)]
          (is (some? m))
          (is (= ret (.getReturnType m)))
          (is (= params (vec (.getParameterTypes m))))))))
  (testing "Databases 只有 DBManager 一处 install，无工厂 / 配置注入"
    (doseq [n ["installSessionFactory" "installSessionConfig"
               "getSessionFactory" "getSessionConfig" "createSession0"]]
      (is (empty? (filter #(= n (.getName %)) (.getDeclaredMethods Databases)))))
    (is (some? (.getMethod Databases "install"
                           (into-array Class [DBManager]))))))
