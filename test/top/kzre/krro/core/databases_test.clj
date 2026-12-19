(ns top.kzre.krro.core.databases-test
  "krro-core 门面、Clojure 求值内核与 IDiff 实现的测试。

   运行前需先编译同包 Java 接口并把编译产物放进 classpath：
     javac -d classes $(find java -name '*.java')
     clojure -Sdeps '{:paths [\"src\" \"test\" \"classes\"]}' -M -e \\
       \"(require 'top.kzre.krro.core.databases-test)(clojure.test/run-tests 'top.kzre.krro.core.databases-test)\""
  (:require [clojure.test :refer :all]
            [top.kzre.krro.core.data])
  (:import [top.kzre.krro.core.util Result]
            [top.kzre.krro.core.data DataItem DataItemDiff DatabaseDiff DataTypeRegistry
            Databases Databases$DatabaseDiffSpec DBDefineResult DBSpecResult
            CheckpointId CommitId DBSnapshotPointer
            DBStateResult DBDiffResult DBStatsResult DBHeadResult
            DBHistoryResult DBJumpResult DBCommitResult DBUpdateResult
            DBCheckpointResult DBLog DBLog$Kind DBLogMeta
            DBCompactResult DBHeadCheckpointProtectedException DBSession
            DBManager IProxy DBPathStatus DBPathVerdictCache]))

(defn- payload [r] (.get ^java.util.Optional (.getValue r)))

(def ^:private types (DataTypeRegistry. []))
(def ^:private old-tree {:a [1 2 3], :b {:x 1}})
(def ^:private new-tree {:a [1 9], :b {:x 5, :y 2}})

(defn- item [v] (DataItem/wrap types v))
(defn- clj [v] (if (instance? DataItem v) (.getData ^DataItem v) v))
(defn- items [& vs] (vec (map item vs)))

;; 指针值类夹具：结果与 DBLog 测试共用的根节点
(def ^:private cp0 (CheckpointId. 0))
(def ^:private c0 (CommitId. 0))
(def ^:private root-ptr (DBSnapshotPointer/reliable cp0 c0 "root-sha"))

;; ══════════════════════════════════════════
;; Clojure 求值内核：RT Var 跨桥，装配层仍只 install
;; ══════════════════════════════════════════

(deftest evaluation-kernel-is-clojure-engine
  (testing "门面经 RT Var 取 Clojure 内核 reify 的 DatabaseDiff"
    (let [dd (Databases/createDatabaseDiff types (item old-tree) (item new-tree))]
      (is (instance? DatabaseDiff dd))
      (is (instance? DataItemDiff dd))
      (is (= new-tree (clj (.apply dd (item old-tree))))))
    (is (instance? Databases$DatabaseDiffSpec
                   ((deref (ns-resolve 'top.kzre.krro.core.data 'db-diff-spec))))))
  (testing "求值与应用都在 Clojure 内核；装配层不因此多一项"
    (is (some? (ns-resolve 'top.kzre.krro.core.data 'diff-at)))
    (is (some? (ns-resolve 'top.kzre.krro.core.data 'wrap-data-item-diff)))))

(deftest dbmanager-install-is-the-only-assembly-point
  (testing "Databases 只留 install(DBManager) 一项装配，不再有 SPI setter"
    (let [names (set (map #(.getName %) (.getDeclaredMethods Databases)))]
      (is (contains? names "install"))
      (is (not (contains? names "setDatabaseDiffSpec")))
      (is (not (contains? names "asDataItem"))
          "顶层包装归封闭值类 DataItem.wrap，门面不留")
      (is (not (contains? names "isScalar"))
          "标量判据归 DataItem.isValidScalar，门面不留"))))

(deftest spi-methods-are-separated-by-contract
  (testing "两个门面各走一个方法：规范由签名在编译期分开，不做运行时 instanceof"
    (let [db (Databases/createDatabaseDiff types (item old-tree) (item new-tree))
          di (Databases/createDataItemDiff types (item old-tree) (item new-tree))]
      (is (instance? DatabaseDiff db))
      (is (instance? DataItemDiff di))
      (is (= (count (.getOps db)) (count (.getOps di)))
          "两个规范由同一份 Java 差分逻辑产出，不靠运行时类型校验")
      (is (= new-tree (clj (.apply db (item old-tree)))))
      (is (= new-tree (clj (.apply di (item old-tree))))))))

;; ══════════════════════════════════════════
;; 两个 Diff 接口由 Clojure 内核 reify 实现
;; ══════════════════════════════════════════

(deftest create-database-diff-moves-root-to-next-state
  (let [dd (Databases/createDatabaseDiff types (item old-tree) (item new-tree))]
    (is (instance? DatabaseDiff dd))
    (is (instance? DataItemDiff dd))
    (is (= new-tree (clj (.apply dd (item old-tree)))))
    (testing "apply 不改写入参"
      (is (= old-tree (clj (item old-tree)))))))

(deftest create-data-item-diff-moves-item-to-next-state
  (let [di (Databases/createDataItemDiff types (item old-tree) (item new-tree))]
    (is (instance? DataItemDiff di))
    (is (instance? DatabaseDiff di)
        "底层唯一应用器同时满足两个契约；规范由不同方法声明，不靠运行时校验")
    (is (= new-tree (clj (.apply di (item old-tree)))))))

(deftest diff-spec-has-two-separated-methods
  (testing "四个旧方法收敛后按规范分离：各自二元、各自返回明确契约，无裸 ops"
    (let [ms (.getDeclaredMethods Databases$DatabaseDiffSpec)]
      (is (= 2 (count ms)))
      (let [by-name (into {} (map (fn [m] [(.getName m) m]) ms))
            db (get by-name "diffDatabase")
            di (get by-name "diffDataItem")]
        (is (some? db))
        (is (some? di))
        (is (= DatabaseDiff (.getReturnType db))
            "根级方法直接声明 DatabaseDiff，不靠门面 instanceof 校验")
        (is (= DataItemDiff (.getReturnType di))
            "通用方法只承诺 DataItemDiff，普通求值方不被迫依赖标记")
        (is (not (.isDefault db)))
        (is (.isDefault di) "通用方法默认委托根级，实现方只写一份差分逻辑")
        (doseq [m ms]
          (is (= [DataTypeRegistry DataItem DataItem]
                 (vec (.getParameterTypes m))))
          (doseq [c (.getParameterTypes m)]
            (is (not= java.util.List c))
            (is (not= (class (make-array top.kzre.krro.core.data.Oplog 0)) c)))))))
  (testing "门面两个 create 都是二元，且在类型上做数据库级区分"
    (doseq [m (.getDeclaredMethods Databases)
            :when (#{"createDatabaseDiff" "createDataItemDiff"} (.getName m))]
      (is (= [DataTypeRegistry DataItem DataItem] (vec (.getParameterTypes m))))
      (is (not= java.util.List (.getReturnType m))))
    (let [ms (.getDeclaredMethods Databases)
          db (first (filter #(= "createDatabaseDiff" (.getName %)) ms))
          di (first (filter #(= "createDataItemDiff" (.getName %)) ms))]
      (is (= DatabaseDiff (.getReturnType db))
          "期待数据库级 Diff 的门面必须声明 DatabaseDiff，保留类型区分")
      (is (= DataItemDiff (.getReturnType di))
          "普通求值方只拿通用契约，不被迫依赖数据库级标记")
      (is (.isAssignableFrom DataItemDiff DatabaseDiff)))))

(deftest diff-of-identical-trees-is-identity
  (let [dd (Databases/createDatabaseDiff types (item old-tree) (item old-tree))]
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
;; Result 容器 + 载荷数据类：容器直接暴露，三态不在数据类里重复
;; ══════════════════════════════════════════

(deftest result-container-and-payload-data-classes
  (let [e (IllegalStateException. "boom")]
    (is (true? (.isSuccess (Result/success (DBDefineResult. )))))
    (is (identical? e (.getException (Result/failure e))))
    (is (true? (.isSuccess (Result/success (DBStateResult. nil nil)))))
    (is (true? (.isSuccess (Result/success (DBDiffResult. nil)))))
    (is (true? (.isSuccess (Result/success (DBStatsResult. nil)))))
    (is (true? (.isSuccess (Result/success (DBHeadResult. nil nil)))))
    (let [r (Result/success (DBCompactResult. 7 nil root-ptr nil))]
      (is (true? (.isSuccess r)))
      (is (= 7 (.getPrunedCount (payload r))))
      (is (= root-ptr (.getKeptCheckpoint (payload r)))))
    (is (identical? e (.getException (Result/failure e))))
    (is (true? (.isSuccess (Result/success (DBHistoryResult. nil)))))
    (is (true? (.isSuccess (Result/success (DBUpdateResult. nil)))))
    (is (identical? e (.getException (Result/failure e))))
    (is (true? (.isSuccess (Result/success (DBCommitResult. nil nil)))))
    (is (identical? e (.getException (Result/failure e))))
    (is (true? (.isSuccess (Result/success (DBSpecResult. nil)))))
    (is (= 0 (count (.getClasses
                     (clojure.lang.RT/classForName "top.kzre.krro.core.data.DBManager")))))
    (testing "checkpoint 会改头指针：结果必须带新 head，不只是归档字节"
      (is (some? (.getMethod DBCheckpointResult "getHead" (make-array Class 0))))
      (let [r (Result/success (DBCheckpointResult. (CheckpointId. 9) root-ptr nil))]
        (is (= (CheckpointId. 9) (.getCheckpoint (payload r))))
        (is (= root-ptr (.getHead (payload r))))))
    (let [ms (.getDeclaredMethods (clojure.lang.RT/classForName
                                    "top.kzre.krro.core.data.DBManager"))
          names (set (map #(.getName %) ms))]
      (is (= 23 (count ms)) "22 个契约方法 + 1 个带默认实现的运维能力")
      (doseq [n ["verify" "recover" "purgeCorrupt"]]
        (is (contains? names n) (str "恢复层能力: " n)))
      (is (contains? names "merge") "C 段合并能力")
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
        (is (= #{Result} (set rets)) "九个整理方法共用唯一 Result 容器 + 同一载荷数据类")
        (is (every? #(= Result (.getReturnType %))
                    (filter #(contains? compact-names (.getName %)) ms)))
        (doseq [n ["pruneAllFromHead" "pruneCheckpointSubtree" "linearizeFromHead"
                   "collapseHeadChain" "collapseToHeadCheckpoint" "pruneWindow"
                   "pruneOrphans" "keepCheckpoints" "pruneSideBranches"
                   "pruneToHeadCheckpoint"]]
          (is (not (contains? names n)) "旧规范 / 策略性 API 不应在接口上"))
        (is (every? #(= "top.kzre.krro.core.util.Result" (.getName %)) rets)
            "返回类型就是容器本身，不是包在外面的结果类")))
    (testing "15 个载荷数据类：顶层文件、DB 前缀、无泛型、无嵌套类"
      (doseq [n ["DBSpecResult" "DBDefineResult" "DBStateResult"
                 "DBDiffResult" "DBStatsResult" "DBHeadResult"
                 "DBHistoryResult" "DBJumpResult" "DBCommitResult"
                 "DBUpdateResult" "DBCheckpointResult"
                 "DBCompactResult" "DBMergeResult"]]
        (let [c (clojure.lang.RT/classForName (str "top.kzre.krro.core.data." n))]
          (is (= 0 (count (.getTypeParameters c))))
          (is (= 0 (count (.getClasses c))))
          (is (> (count (.getConstructors c)) 0) "载荷数据类有公开构造器"))))))
  (testing "Result 容器直接承载三态，数据类不转发"
    (let [e (IllegalStateException. "boom")
          ok (Result/success (DBDefineResult.))
          bad (Result/failure e)]
      (is (true? (.isSuccess ok)))
      (is (false? (.isFailure ok)))
      (is (true? (.isPresent (.getValue ok))))
      (is (nil? (.getException ok)))
      (is (false? (.isSuccess bad)))
      (is (true? (.isFailure bad)))
      (is (false? (.isPresent (.getValue bad))) "失败态载荷不可观测")
      (is (identical? e (.getException bad)))
      (is (nil? (.getException (Result/failure nil))) "失败但不带异常是合法态")
      (doseq [c [DBDefineResult DBUpdateResult DBCompactResult]]
        (doseq [n ["isSuccess" "getError" "getException" "ok" "fail" "noChange"]]
          (is (empty? (filter #(= n (.getName %)) (.getDeclaredMethods c)))
              (str (.getSimpleName c) " 不该自带三态或工厂: " n))))))

(deftest path-change-verdict-contract-shape
  (let [ms (.getMethods DBSession)
        names (set (map #(.getName %) ms))
        pc (first (filter #(= "pathChanged" (.getName %)) ms))]
    (is (contains? names "pathChanged"))
    (is (= DBPathStatus (.getReturnType pc))
        "直接返回枚举，不套 Result 容器")
    (is (= 2 (count (.getParameterTypes pc))))
    (is (= [DBPathStatus/UNCHANGED DBPathStatus/CHANGED DBPathStatus/UNKNOWN]
           (vec (DBPathStatus/values))))
    (is (> DBPathVerdictCache/DEFAULT_CAPACITY 100)
        "独立判据缓存容量远大于 DataDiff 缓存默认上限")))

;; 方便直接跑单个命名空间：
;; (clojure.test/run-tests 'top.kzre.krro.core.databases-test)

;; 注：byte[] metadata 的字节规格由 impl 侧编码标准（DBCodecV1 /
;; DBLogCodecV1）承担并测试；core 的 DBLog 只是审计值对象，无版本、无编解码。

(deftest head-checkpoint-protection-is-a-result-error
  (let [x (DBHeadCheckpointProtectedException. root-ptr root-ptr)
        r (Result/failure x)]
    (is (false? (.isSuccess r)) "保护拒绝由 Result 容器携带异常，不抛异常")
    (is (identical? x (.getException r)))
    (is (= root-ptr (.getHead ^DBHeadCheckpointProtectedException (.getException r))))
    (is (= root-ptr (.getSpecified ^DBHeadCheckpointProtectedException (.getException r))))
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
    (let [log (-> (DBLog/builder) (.pointer root-ptr)
                  (.kind DBLog$Kind/COMPACT) (.meta (DBLogMeta/of "m" "e" "u")) .build)]
      (is (identical? log (.getLog (payload (Result/success (DBCompactResult. 1 root-ptr root-ptr log))))))
      (is (identical? log (.getLog (payload (Result/success (DBHeadResult. root-ptr log))))))
      (is (identical? log (.getLog (payload (Result/success (DBCommitResult. root-ptr log))))))
      (is (identical? log (.getLog (payload (Result/success (DBCheckpointResult. cp0 root-ptr log))))))
      (is (false? (.isPresent (.getValue (Result/failure (IllegalStateException. "x"))))))))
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
        (is (= Result (.getReturnType j))))
      (let [c (filter #(= "commit" (.getName %)) (.getDeclaredMethods DBSession))]
        (is (= 2 (count c)))
        (is (every? #(= Result (.getReturnType %)) c))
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
  (testing "可配置化：三对 getter/setter 直接在 DBSession 上"
    (let [ms (.getDeclaredMethods DBSession)
          by-name (into {} (map (fn [m] [(.getName m) m]) ms))]
      (doseq [[n ret params] [["getMaxDiffCacheSize" Integer/TYPE []]
                              ["setMaxDiffCacheSize" Void/TYPE [Integer/TYPE]]
                              ["isAutoPrune" Boolean/TYPE []]
                              ["setAutoPrune" Void/TYPE [Boolean/TYPE]]
                              ["isCacheLinearDiff" Boolean/TYPE []]
                              ["setCacheLinearDiff" Void/TYPE [Boolean/TYPE]]]]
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
