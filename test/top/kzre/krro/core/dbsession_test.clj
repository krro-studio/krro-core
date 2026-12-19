(ns top.kzre.krro.core.dbsession-test
  "DBSession 测试：指针模型、节点跳转（jump）、Flyweight 共享与释放、
   Session 内部承担的一致性（不暴露异步状态）。

   运行前需先编译同包 Java 接口并把编译产物放进 classpath：
     javac -d classes $(find java -name '*.java')
     clojure -Sdeps '{:paths [\"src\" \"test\" \"classes\"]}' -M -e \\
       \"(require 'top.kzre.krro.core.dbsession-test)(clojure.test/run-tests 'top.kzre.krro.core.dbsession-test)\""
  (:require [clojure.test :refer :all]
            [top.kzre.krro.core.data])
  (:import [top.kzre.krro.core.util Result]
            [top.kzre.krro.core.data DataItem DBSpec DBSession DBManager Databases
            CheckpointId CommitId DBSnapshotPointer DBMemoryState DBFlyweight
            DBStats DBDiffSequence DBCommitNode DBHistoryForest DataDiff
            DBOptimisticLockException DBDefineResult DBSpecResult DBStateResult
            DBDiffResult DBStatsResult DBCommitResult DBCheckpointResult
            DBHeadResult DBHistoryResult DBUpdateResult
            DBLog DBLog$Kind DBLogMeta
            DBCompactResult
            DBJumpResult DataTypeRegistry Oplog DataItemDiff
            DBPathStatus DBPathVerdictCache DBCorruptReason
            DBStorageCorruptException DBVerifyReport DBRecoverResult
            DBPurgeResult DBNodeStatus DBMergeResult
            DBAbsorbResult DBBundle DBLandResult]
           [java.util.concurrent CountDownLatch]))

;; ══════════════════════════════════════════
;; 假 DBManager：实现 8 条能力 + define/spec + 恢复层
;; ══════════════════════════════════════════

(defn- payload [r] (.get ^java.util.Optional (.getValue r)))

(def ^:private types (DataTypeRegistry. []))
(def ^:private dbid (clojure.lang.Keyword/intern "session-test-db"))
(def ^:private seed (DataItem/map {}))
(def ^:private spec (DBSpec. dbid types seed))
(def ^:private cp0 (CheckpointId. 0))
(def ^:private c0 (CommitId. 0))
(def ^:private root-ptr (DBSnapshotPointer/reliable cp0 c0 "root-sha"))

(defonce ^:private fake-state (atom nil))

(defn- reset-fake! []
  (reset! fake-state {:current seed :head root-ptr :state-calls 0
                      :commits [] :last-meta nil :last-log nil :fail-commit? false
                      :diff-calls 0 :stats-calls 0 :compact-calls 0
                      :merge-calls 0 :discard-calls 0 :discard-commits-calls 0 :detach-calls 0
                      :prefer-cp? false
                      :touched-paths nil :step-count 0}))

(defn- identity-diff []
  (let [f (reify top.kzre.krro.core.data.IDiff (apply [_ t] t))]
    (DataDiff/create f f)))

(defn- mk-log [kind ptr meta]
  (-> (DBLog/builder) (.pointer ptr) (.kind kind) (.meta meta) .build))

(defn- fake-manager []
  (reify DBManager
    (define [_ _] (Result/success (DBDefineResult. )))
    (spec [_ id]
      (if (= dbid id)
        (Result/success (DBSpecResult. spec))
        (Result/failure (IllegalStateException. "unknown db"))))
    ;; 1. 查询当前权威状态
    (state [_ _]
      (swap! fake-state update :state-calls inc)
      (let [{:keys [current head]} @fake-state]
        (Result/success (DBStateResult. current head))))
    ;; 2. 查询 from → to 的 diff 序列（可带轻量路径元数据）
    (diff [_ _ from to]
      (swap! fake-state update :diff-calls inc)
      (let [{:keys [touched-paths step-count fail-diff?]} @fake-state]
        (if fail-diff?
          (Result/failure (IllegalStateException. "injected"))
        (Result/success (DBDiffResult. (DBDiffSequence. from to
                           (vec (repeat step-count (identity-diff)))
                           touched-paths))))))
    ;; 3. 查询统计数据
    (pathStats [_ _ _ _]
      (swap! fake-state update :stats-calls inc)
      (Result/success (DBStatsResult. (DBStats. 1 0 (if (:prefer-cp? @fake-state) 0 9) 0 1))))
    ;; 4. Commit：收 DBLogMeta，成功返回 COMMIT 审计日志
    (commit [_ _ parent diff meta]
      (let [{:keys [fail-commit?]} @fake-state]
        (swap! fake-state assoc :last-meta meta)
        (if fail-commit?
          (Result/failure (IllegalStateException. "injected"))
          (let [n   (inc (count (:commits @fake-state)))
                p   (DBSnapshotPointer/reliable
                      cp0 (CommitId. n) (str "sha-" n))
                log (mk-log DBLog$Kind/COMMIT parent meta)]
            (swap! fake-state #(-> %
                                  (update :commits conj p)
                                  (assoc :head p :last-log log)))
            (Result/success (DBCommitResult. p log))))))
    ;; 5. Checkpoint：新 CHECKPOINT 带 origin，HEAD 是基线位置（无 COMMIT）
    (checkpoint [_ _ base meta]
      (let [new-cp (CheckpointId. (inc (.getIdNumber (.getCheckpoint base))) base)
            head   (DBSnapshotPointer/reliableCheckpoint new-cp "cp-sha")]
        (swap! fake-state assoc :head head)
        (Result/success (DBCheckpointResult. new-cp head
                               (mk-log DBLog$Kind/CHECKPOINT head meta)))))
    ;; 恢复层：干净全图摘要 / 指针重写的知情同意兜底
    (verify [_ _]
      (Result/success (DBVerifyReport. dbid [] [] root-ptr)))
    (recover [_ _ target _]
      (Result/success (DBRecoverResult. root-ptr target #{} 0 ""
                        (mk-log DBLog$Kind/HEAD target nil))))
    ;; 协作段第一批：图补全 / 落地两个原子原语
    (absorb [_ _ bundle]
      (Result/success (DBAbsorbResult. 0 (.size (.getNodes bundle)) {}
                        (mk-log DBLog$Kind/COMPACT root-ptr nil))))
    (land [_ _ parent _ meta]
      (Result/success (DBLandResult. root-ptr parent root-ptr {}
                        (mk-log DBLog$Kind/COMPACT root-ptr meta))))
    ;; C 段合并：独立整理动作，给出一次新 COMMIT 位置
    (merge [_ _ other meta]
      (let [p (:head @fake-state)]
        (Result/success (DBMergeResult. p p other #{}
                         (mk-log DBLog$Kind/COMPACT p meta)))))
    ;; 6. HEAD 指针移动：成功返回 HEAD 审计日志
    (head [_ _ target]
      (swap! fake-state assoc :head target)
      (Result/success (DBHeadResult. target (mk-log DBLog$Kind/HEAD target (DBLogMeta/empty)))))
    ;; 7. 历史压缩：按序号 1..9，四基元与 HEAD 遍历便利共用唯一 Result 容器
    ;; 1 基元：丢弃 CHECKPOINT 子树
    (discardCheckpointSubtree [_ _ _]
      (do (swap! fake-state update :compact-calls inc)
          (swap! fake-state update :discard-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty))))))
    ;; 2..6 HEAD 遍历便利
    (linearizeHistory [_ _]
      (do (swap! fake-state update :compact-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty))))))
    (foldHistory [_ _]
      (do (swap! fake-state update :compact-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty))))))
    (discardBeforeHead [_ _]
      (do (swap! fake-state update :compact-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty))))))
    (discardBeforeHeadCheckpoint [_ _]
      (do (swap! fake-state update :compact-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty))))))
    (rebuildHeadCheckpoint [_ _]
      (do (swap! fake-state update :compact-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty))))))
    ;; 7 / 8 基元
    (mergeCommits [_ _ _ _]
      (do (swap! fake-state update :compact-calls inc)
          (swap! fake-state update :merge-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty))))))
    (moveCheckpoint [_ _ _ _]
      (do (swap! fake-state update :compact-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty))))))
    ;; 9 基元：只清 COMMIT 与旁支，保留 CHECKPOINT
    (discardCheckpointCommits [_ _ _]
      (do (swap! fake-state update :compact-calls inc)
          (swap! fake-state update :discard-commits-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty)))))
    ;; 溯源边管理：独立于九个压缩形态
    (detachCheckpointOrigin [_ _ _]
      (do (swap! fake-state update :compact-calls inc)
          (swap! fake-state update :detach-calls inc)
          (Result/success (DBCompactResult. 0 (:head @fake-state) root-ptr
                             (mk-log DBLog$Kind/COMPACT
                                     (:head @fake-state) (DBLogMeta/empty)))))))
    ;; 8. 整个历史树林查询：按已提交的 COMMIT 构造真实 parent 链
    (history [_ _]
      (let [nodes (map-indexed
                    (fn [i p]
                      (DBCommitNode. cp0 (.getCommit p) (CommitId. i)
                                     (.getSha p)))
                    (:commits @fake-state))]
        (Result/success (DBHistoryResult. (DBHistoryForest. [cp0] nodes (:head @fake-state))))))))

(defonce ^:private installed
  (try (Databases/install (fake-manager)) true
       (catch IllegalStateException _ false)))

(defn- value->data [v] (if (instance? DataItem v) (.getData ^DataItem v) v))
(defn- item [v] (DataItem/wrap types v))

;; createSession 返回 Result<DBSession>；测试一律经容器取载荷。
(defn- new-session [] (.get (.getValue (Databases/createSession dbid))))

(defmacro ^:private with-session [[sym] & body]
  `(with-open [~sym (new-session)]
     ~@body))

;; ══════════════════════════════════════════
;; 指针模型
;; ══════════════════════════════════════════

(deftest pointer-classes-are-value-classes
  (is (= cp0 (CheckpointId. 0)))
  (is (= c0 (CommitId. 0)))
  (is (neg? (.compareTo (CheckpointId. 1) (CheckpointId. 2))))
  (is (pos? (.compareTo (CommitId. 3) (CommitId. 2))))
  (let [mem (DBSnapshotPointer/memory cp0 c0)
        rel (DBSnapshotPointer/reliable cp0 c0 "abc")]
    (is (false? (.isReliable mem)))
    (is (true? (.isReliable rel)))
    (is (not= mem rel) "sha 参与 equals：可靠与不可靠指针不可混同")
    (is (= rel (.withSha mem "abc")))
    (is (false? (.contains (.toString mem) "@Object")))
    (is (.contains (.toString rel) "abc"))
    (is (= cp0 (.getCheckpoint rel)))
    (is (= c0 (.getCommit rel)))
    (is (= "abc" (.getSha rel)))))

(deftest dbstats-decides-route
  (testing "决策矛盾：当前状态 diff 长但省全量读；Checkpoint 必全量读但 diff 短"
    (is (false? (.preferCheckpoint (DBStats. 3 1024 9 0 1)))
        "diff 3 步 / 1024B vs Checkpoint 后 9 步：走当前状态")
    (is (true? (.preferCheckpoint (DBStats. 9 1024 1 0 1)))
        "当前 9 步 vs Checkpoint 后 1 步：走 Checkpoint")
    (is (true? (.preferCheckpoint (DBStats. 1 (bit-shift-left 1 25) 9 0 1)))
        "diff 涉及 blob 过大：走 Checkpoint")
    (is (false? (.preferCheckpoint (DBStats. 9 1024 1 100000 1)))
        "Checkpoint 本身要整块取 100000B，即便之后 diff 只有 1 步也不划算"))
  (testing "代价字段完整"
    (let [st (DBStats. 3 1024 9 50000 2)]
      (is (= 3 (.getSteps st)))
      (is (= 1024 (.getBlobBytes st)))
      (is (= 9 (.getCheckpointSteps st)))
      (is (= 50000 (.getCheckpointBytes st)))
      (is (= 2 (.getCheckpointCount st)))
      (is (= (+ (* 3 DBStats/STEP_WEIGHT) 1024) (.diffCost st)))
      (is (= (+ 50000 (* 9 DBStats/STEP_WEIGHT)) (.checkpointCost st))))))

;; ══════════════════════════════════════════
;; install / createSession 即加载
;; ══════════════════════════════════════════

(deftest install-is-once-only
  (is (true? installed))
  (is (thrown? IllegalStateException (Databases/install (fake-manager)))))

(deftest create-session-loads-authoritative-state
  (reset-fake!)
  (with-session [s]
    (is (= 1 (:state-calls @fake-state)))   ; 创建即加载，且只查一次
    (is (true? (.isReliable (.head s))))    ; HEAD 是可靠存储指针
    (is (= root-ptr (.head s)))
    (is (= {} (value->data (.getCurrent ^DBMemoryState (.state s)))))
    (is (instance? DBMemoryState (.state s)))
    (is (= root-ptr (.getPointer ^DBMemoryState (.state s))))))

(deftest create-session-every-call-makes-new-instance-but-shares-state
  (reset-fake!)
  (with-session [a]
    (let [b (new-session)]
      (try
        (is (instance? DBSession a))
        (is (false? (identical? a b)))      ; 不是每 DB 单实例
        (is (instance? DBSession b))
        (is (= 1 (Databases/activeFlyweightCount))) ; 同 id 共享一份 Flyweight
        (is (= 1 (:state-calls @fake-state))) ; 同 id 共享 Flyweight
        (is (= (.head a) (.head b)))
        (let [r (.commit a (item {:n 1}))]
          (is (true? (.isSuccess r)))
          (is (= (.head a) (.head b))))    ; 一个实例推进，另一个立刻看到
        (finally (.close b))))))

(deftest unknown-id-is-rejected
  ;; createSession 失败一律装进 Result，归类成固定可判定的磁盘损坏异常
  (let [r (Databases/createSession (clojure.lang.Keyword/intern "no-such-db"))]
    (is (false? (.isSuccess r)))
    (is (instance? DBStorageCorruptException (.getException r)))))

;; ══════════════════════════════════════════
;; API 形状：不暴露异步状态、不暴露裸 version / 提交记录 形态
;; ══════════════════════════════════════════

(deftest session-exposes-no-async-state
  (doseq [m (.getDeclaredMethods DBSession)
          :let [n (.getName m)]]
    (is (not (#{"getPendingSyncCount" "getSyncError" "awaitSync"
                "load" "getTip" "getCurrent" "getVersion" "getCheckpoint" "getHistory"
                "update" "commitInternal" "checkout"} n))
        (str "DBSession 不应暴露: " n))))

(deftest session-methods-never-take-commit-record-shapes
  (doseq [m (.getDeclaredMethods DBSession)
          c (.getParameterTypes m)
          :let [n (.getName m)
                ;; 收回的必要方法里有两个合法例外：
                ;; moveCheckpoint 的 offset 是裸 long，pathChanged 的 path 是 List
                allowed? (or (and (= n "moveCheckpoint") (= Long/TYPE c))
                             (and (= n "pathChanged") (= java.util.List c)))]]
    (is (or allowed?
            (not (or (= Oplog c) (= java.util.List c)
                     (= (class (byte-array 0)) c) (= Long/TYPE c))))
        (str n " 不应收 提交记录/裸 long 形态 " (.getName c)))))

(deftest dbmanager-commit-takes-datadiff-not-oplog-list
  (testing "履约面收 DatabaseDiff 接口表达，不再暴露裸 List<Oplog>"
    (let [m (first (filter #(= "commit" (.getName %))
                           (.getDeclaredMethods DBManager)))]
      (is (= 4 (count (.getParameterTypes m))))
      (is (= DatabaseDiff (aget (.getParameterTypes m) 2)))
      (doseq [c (.getParameterTypes m)]
        (is (not (= java.util.List c)))
        (is (not (= Oplog c)))))))

(deftest commit-has-no-arbitrary-base
  (testing "git 的 git commit 只以当前 HEAD 为父；这里 base 只是乐观锁读点"
    (let [ms (.getDeclaredMethods DBSession)
          c  (filter #(= "commit" (.getName %)) ms)]
      (is (= 2 (count c)))
      (doseq [m c] (is (= Result (.getReturnType m))))
      (let [simple (first (filter #(= 1 (count (.getParameterTypes %))) c))
            full   (first (filter #(= 3 (count (.getParameterTypes %))) c))]
        (is (= DataItem (aget (.getParameterTypes simple) 0)))
        (is (= [DBSnapshotPointer DataItem DBLogMeta]
               (vec (.getParameterTypes full)))
            "base 是读点、next 是目标、meta 是审计元信息参数类")))))

;; ══════════════════════════════════════════
;; Flyweight：没有 Session 实例就释放
;; ══════════════════════════════════════════

(deftest flyweight-released-when-last-instance-closes
  (reset-fake!)
  (is (= 0 (Databases/activeFlyweightCount)))
  (let [a (new-session)
        b (new-session)]
    (is (= 1 (Databases/activeFlyweightCount)))
    (.close a)
    (is (= 1 (Databases/activeFlyweightCount)))
    (.close b)
    (is (= 0 (Databases/activeFlyweightCount))))
  (testing "再次 createSession 得到新的 Flyweight 并重新查权威态"
    (with-session [c]
      (is (= 1 (Databases/activeFlyweightCount)))
      (is (= 2 (:state-calls @fake-state))))))

(deftest close-is-idempotent
  (reset-fake!)
  (let [s (new-session)]
    (.close s) (.close s)
    (is (= 0 (Databases/activeFlyweightCount)))))

;; ══════════════════════════════════════════
;; commit：内存态领先、Session 内部升级可靠指针并写审计
;; ══════════════════════════════════════════

(deftest commit-returns-memory-pointer-then-session-upgrades-it
  (reset-fake!)
  (with-session [s]
    (let [r (.commit s (item {:a 1, :b [2 3]}))]
      (is (true? (.isSuccess r)))
      (is (= {:a 1, :b [2 3]}
             (value->data (.getCurrent ^DBMemoryState (.state s)))))
      (is (false? (.isReliable (.getPointer (payload r))))
          "无 sha：只是内存态指针，不是可靠存储分发指针")
      ;; 刷盘可能已在另一线程把 HEAD 升级为可靠指针，sha 参与 equals；
      ;; 这里只要求「节点位置」一致，不依赖异步时序。
      (is (= [(.getCheckpoint (.head s)) (.getCommit (.head s))]
             [(.getCheckpoint (.getPointer (payload r))) (.getCommit (.getPointer (payload r)))]))
      ;; 用户不感知异步：做一次普通操作（log），Session 内部排空刷盘后
      ;; HEAD 自己升级为带 sha 的可靠指针
      (.log s)
      (let [p (.head s)]
        (is (true? (.isReliable p)))
        (is (= "sha-1" (.getSha p)))))))

(deftest commit-forwards-db-log-meta-and-manager-returns-log
  (reset-fake!)
  (with-session [s]
    (let [base (.head s)
          meta (DBLogMeta/of "msg" "e@x" "u")
          _    (.commit s base (item {:n 1}) meta)]
      (.log s)                             ; 内部同步点
      (let [got-meta (:last-meta @fake-state)
            log      (:last-log @fake-state)]
        (is (instance? DBLogMeta got-meta))
        (is (= "msg" (.getMessage ^DBLogMeta got-meta)))
        (is (= "e@x" (.getEmail ^DBLogMeta got-meta)))
        (is (= "u" (.getUsername ^DBLogMeta got-meta)))
        (is (some? log) "COMMIT 成功后 DBManager 返回审计 DBLog")
        (is (= DBLog$Kind/COMMIT (.getKind ^DBLog log)))
        (is (= base (.getPointer ^DBLog log)))
        (is (= "msg" (.getMessage ^DBLog log)))
        (is (= "e@x" (.getEmail ^DBLog log)))
        (is (= "u" (.getUsername ^DBLog log)))
        (is (some? (.getTimestamp ^DBLog log)))
        (is (= 1 (count (:commits @fake-state))))))))

(deftest async-failure-is-delivered-in-band-not-exposed
  (reset-fake!)
  (with-session [s]
    (swap! fake-state assoc :fail-commit? true)
    (let [r (.commit s (item {:n 9}))]
      (is (true? (.isSuccess r))           ; 内存态已推进，返回照旧成功
          "内存态可以领先权威盘")
      (is (= {:n 9} (value->data (.getCurrent ^DBMemoryState (.state s)))))
      ;; 一致性由 Session 内部承担：下一次操作的结果带内返回该失败
      (let [next-r (.commit s (item {:n 10}))]
        (is (false? (.isSuccess next-r)))
        (is (some? (.getException next-r))))
      (is (= {:n 9} (value->data (.getCurrent ^DBMemoryState (.state s))))
          "刷盘失败不回滚内存态"))))

;; ══════════════════════════════════════════
;; 乐观锁：指针即期望值
;; ══════════════════════════════════════════

(deftest stale-pointer-is-rejected-with-optimistic-lock-error
  (reset-fake!)
  (with-session [s]
    (let [base (.head s)
          _    (.commit s base (item {:n 1}) (DBLogMeta/empty))
          r    (.commit s base (item {:n 2}) (DBLogMeta/empty))]
      (is (false? (.isSuccess r)))
      (let [e (.getException r)]
        (is (instance? DBOptimisticLockException e))
        (is (= base (.getExpected ^DBOptimisticLockException e)))
        (is (= (.head s) (.getActual ^DBOptimisticLockException e)))))))

(deftest optimistic-lock-prevents-lost-updates
  (reset-fake!)
  (with-session [s]
    (let [n       8
          base    (.head s)
          latch   (CountDownLatch. 1)
          results (object-array n)
          threads (mapv (fn [i]
                          (Thread.
                            (fn []
                              (.await latch)
                              (aset results i
                                    (.commit s base (item {:step i}) (DBLogMeta/empty))))))
                        (range n))]
      (doseq [t threads] (.start t))
      (.countDown latch)
      (doseq [t threads] (.join t))
      (let [oks   (count (filter #(.isSuccess ^DBUpdateResult %) (seq results)))
            fails (remove #(.isSuccess ^DBUpdateResult %) (seq results))]
        (is (= 1 oks) "全部基于同一指针，只有一个能成功")
        (doseq [f fails]
          (is (instance? DBOptimisticLockException
                         (.getException ^DBUpdateResult f))))))))

;; ══════════════════════════════════════════
;; jump：节点跳转，持有 diff / 查 DBManager / 显式查权威态
;; ══════════════════════════════════════════

(deftest jump-uses-held-bidirectional-diff
  (reset-fake!)
  (with-session [s]
    (let [base (.head s)]
      (.commit s (item {:n 1}))
      (.log s)
      (let [r (.jump s base)]
        (is (true? (.isSuccess r)))
        (is (= base (.head s)))
        (is (= {} (value->data (.getCurrent ^DBMemoryState (.state s)))))
        (is (= base (.getHead (payload r))))
        (is (zero? (:diff-calls @fake-state)) "手里有 diff，不必查 DBManager")))))

(deftest jump-queries-manager-when-diff-not-held
  (reset-fake!)
  (with-session [s]
    (let [target (DBSnapshotPointer/reliable cp0 (CommitId. 7) "sha-7")]
      (let [r (.jump s target)]
        (is (true? (.isSuccess r)))
        (is (= 1 (:diff-calls @fake-state)))
        (is (= 1 (:stats-calls @fake-state)))
        (is (= target (.head s)))))))

(deftest jump-falls-back-to-authoritative-state
  (reset-fake!)
  (with-session [s]
    (swap! fake-state assoc :prefer-cp? true)
    (let [target (DBSnapshotPointer/reliable cp0 (CommitId. 3) "sha-3")
          r      (.jump s target)]
      (is (true? (.isSuccess r)))
      (is (>= (:state-calls @fake-state) 2) "显式从 DBManager 同步查权威态")
      (is (= target (.getHead (payload r)))))))

;; ══════════════════════════════════════════
;; checkpoint / log
;; ══════════════════════════════════════════

(deftest checkpoint-requires-message-meta
  (let [cps (filter #(= "checkpoint" (.getName %))
                    (.getDeclaredMethods DBSession))]
    (is (= 1 (count cps)) "不允许无 meta 的 checkpoint 重载")
    (is (= [DBLogMeta] (vec (.getParameterTypes (first cps))))
        "审计元信息走参数类，不散落字段"))
  (testing "Checkpoint 是可定位版本，message 必填"
    (is (thrown? IllegalArgumentException (DBLogMeta/checkpoint nil nil nil)))
    (is (thrown? IllegalArgumentException (DBLogMeta/checkpoint "  " nil nil)))
    (let [m (DBLogMeta/checkpoint "baseline v1" "e@x" "u")]
      (is (true? (.hasMessage m)))
      (is (= "baseline v1" (.getMessage m)))))
  (reset-fake!)
  (with-session [s]
    (let [r1 (.checkpoint s nil)
          r2 (.checkpoint s (DBLogMeta/empty))
          r3 (.checkpoint s (DBLogMeta/of nil nil nil))]
      (doseq [r [r1 r2 r3]]
        (is (false? (.isSuccess r)) "无 message 的归档以 Result 容器异常拒绝"))
      (is (every? #(instance? IllegalArgumentException (.getException ^Result %))
                  [r1 r2 r3]))
      (is (= 0 (:compact-calls @fake-state)))))
  (reset-fake!)
  (with-session [s]
    (let [r (.checkpoint s (DBLogMeta/checkpoint "baseline v1" nil nil))]
      (is (true? (.isSuccess r)))
      (is (= 1 (.getIdNumber (.getCheckpoint (payload r)))) "新 CHECKPOINT 的 id")
      (is (true? (.isCheckpoint (.getHead (payload r)))) "归档后 HEAD 是基线指针，无 COMMIT")
      (is (= (.head s) (.getHead (payload r))))
      (is (= root-ptr (.getOrigin (.getCheckpoint (payload r)))) "新 CHECKPOINT 从 base 固化，Checkpoint 连通")
      (is (some? (.getLog (payload r)))))))

(deftest log-returns-history-forest
  (reset-fake!)
  (with-session [s]
    (let [r (.log s)]
      (is (true? (.isSuccess r)))
      (is (instance? DBHistoryForest (.getForest (payload r))))
      (is (= [cp0] (vec (.getCheckpoints ^DBHistoryForest (.getForest (payload r))))))
      (is (= root-ptr (.getHead ^DBHistoryForest (.getForest (payload r))))))))

;; ══════════════════════════════════════════
;; 可配置化：四对 getter/setter 作用于共享 Flyweight
;; ══════════════════════════════════════════

(deftest session-config-defaults-and-shapes
  (testing "接口上恰好三对配置方法，无工厂 / 配置值类 / DI 注入点"
    (let [names (set (map #(.getName %) (.getDeclaredMethods DBSession)))]
      (doseq [n ["setMaxDiffCacheSize" "getMaxDiffCacheSize"
                 "setAutoPrune" "isAutoPrune"
                 "setCacheLinearDiff" "isCacheLinearDiff"]]
        (is (contains? names n)))
      (is (= 31 (count (.getDeclaredMethods DBSession)))
          "18 个原有方法 - 2 个切面配置 + 12 个收回的必要方法 + close()")))
  (testing "默认值 100 / true / true"
    (reset-fake!)
    (with-session [s]
      (is (= 100 (.getMaxDiffCacheSize s)))
      (is (true? (.isAutoPrune s)))
      (is (true? (.isCacheLinearDiff s)))))
  (testing "Databases 只有 DBManager 一处 install"
    (let [names (set (map #(.getName %) (.getDeclaredMethods Databases)))]
      (is (contains? names "install"))
      (doseq [n ["installSessionFactory" "installSessionConfig"
                 "getSessionFactory" "getSessionConfig" "createSession0"]]
        (is (not (contains? names n)))))))

(deftest config-is-shared-by-the-flyweight
  (reset-fake!)
  (with-session [a]
    (let [b (new-session)]
      (try
        (.setMaxDiffCacheSize a 3)
        (.setAutoPrune a false)
        (.setCacheLinearDiff a false)
        (is (= 3 (.getMaxDiffCacheSize b)))
        (is (false? (.isAutoPrune b)))
        (is (false? (.isCacheLinearDiff b)))
        (finally (.close b)))))
  (testing "Flyweight 释放后配置随它生灭，新实例回到默认值"
    (with-session [c]
      (is (= 100 (.getMaxDiffCacheSize c)))
      (is (true? (.isAutoPrune c))))))

(deftest max-diff-cache-size-bounds-memory-state
  (reset-fake!)
  (with-session [s]
    (.setMaxDiffCacheSize s 3)
    (.setAutoPrune s false)
    (dotimes [i 7] (.commit s (item {:n i})))
    (let [tr (.getTransitions ^DBMemoryState (.state s))]
      (is (<= (count tr) 3))
      (is (every? #(instance? DataDiff (val %)) tr))))
  (testing "0 = 不缓存"
    (reset-fake!)
    (with-session [s]
      (.setMaxDiffCacheSize s 0)
      (.setAutoPrune s false)
      (.commit s (item {:n 1}))
      (is (zero? (count (.getTransitions ^DBMemoryState (.state s))))))))

(deftest cache-linear-diff-avoids-extra-io
  (testing "开启时：从 DBManager 查回的 diff 序列不进缓存"
    (reset-fake!)
    (with-session [s]
      (.setAutoPrune s false)
      (.setCacheLinearDiff s true)
      (let [target (DBSnapshotPointer/reliable cp0 (CommitId. 7) "sha-7")]
        (.jump s target)
        (is (= 1 (:diff-calls @fake-state)))
        (is (zero? (count (.getTransitions ^DBMemoryState (.state s))))))))
  (testing "关闭时：查回的序列进入缓存（不做拓扑查询）"
    (reset-fake!)
    (with-session [s]
      (.setAutoPrune s false)
      (.setCacheLinearDiff s false)
      (let [target (DBSnapshotPointer/reliable cp0 (CommitId. 7) "sha-7")]
        (.jump s target)
        (is (= 1 (:diff-calls @fake-state)))
        (is (= 1 (count (.getTransitions ^DBMemoryState (.state s)))))))))

(deftest auto-prune-uses-merge-commits-only
  (testing "默认开启，按 maxDiffCacheSize 附近做近似融并"
    (reset-fake!)
    (with-session [s]
      (.setMaxDiffCacheSize s 2)
      (dotimes [i 3] (.commit s (item {:n i})))
      (.log s)                             ; 内部同步点：排空刷盘队列
      (is (pos? (:merge-calls @fake-state)))
      (is (zero? (:discard-calls @fake-state)) "不碰其他 CHECKPOINT 子树")
      (is (= 1 (:compact-calls @fake-state)))
      (is (= (:merge-calls @fake-state) (:compact-calls @fake-state))
          "只用基元 7，不动遍历 2/3/5 等砍旁支的形态")))
  (testing "关闭后不再触发"
    (reset-fake!)
    (with-session [s]
      (.setAutoPrune s false)
      (.setMaxDiffCacheSize s 1)
      (.commit s (item {:n 1}))
      (.log s)
      (is (zero? (:merge-calls @fake-state))))))

(deftest checkpoint-does-not-auto-prune-old-subtree-manual-primitive-9
  (testing "切面逻辑不进契约：checkpoint 后不自动清理旧子树"
    (reset-fake!)
    (with-session [s]
      (.checkpoint s (DBLogMeta/checkpoint "baseline v1" nil nil))
      (.log s)
      (is (zero? (:discard-commits-calls @fake-state)))))
  (testing "用户经 Session 代理手动调基元 9：清旧 CHECKPOINT 派生 COMMIT，内存保留"
    (reset-fake!)
    (with-session [s]
      (.setAutoPrune s false)
      (.commit s (item {:n 1}))
      (let [before (count (.getTransitions ^DBMemoryState (.state s)))]
        (.checkpoint s (DBLogMeta/checkpoint "baseline v2" nil nil))
        (.discardCheckpointCommits s (DBSnapshotPointer/memoryCheckpoint cp0))
        (.log s)
        (is (= 1 (:discard-commits-calls @fake-state)))
        (is (zero? (:discard-calls @fake-state)) "基元 9 保留旧 CHECKPOINT 节点")
        (is (pos? before))
        (is (= before (count (.getTransitions ^DBMemoryState (.state s))))
            "内存还是保留")))))

;; ══════════════════════════════════════════
;; 方便 API：undo / redo；公开 DBManager 契约；基元 9
;; ══════════════════════════════════════════

(deftest undo-redo-are-one-step-node-jumps
  (testing "undo 后退 1 步，redo 沿最近产生的 diff 链路前进 1 步"
    (reset-fake!)
    (with-session [s]
      (.setAutoPrune s false)
      (.commit s (item {:n 1}))
      (.log s)                            ; 排空刷盘，指针升级为可靠指针
      (.commit s (item {:n 2}))
      (.log s)
      (let [before (.head s)
            u (.undo s)
            after-undo (.head s)
            r (.redo s)]
        (is (= 2 (.getIdNumber (.getCommit before))))
        (is (true? (.isSuccess u)))
        (is (= 1 (.getIdNumber (.getCommit after-undo))))
        (is (true? (.isSuccess r)))
        (is (= 2 (.getIdNumber (.getCommit (.head s))))))))
  (testing "根处无法 undo，末端无法 redo：以 Result 容器异常表达"
    (reset-fake!)
    (with-session [s]
      (.setAutoPrune s false)
      (is (false? (.isSuccess (.undo s))))
      (is (false? (.isSuccess (.redo s)))))
    (reset-fake!)
    (with-session [s]
      (.setAutoPrune s false)
      (.commit s (item {:n 1}))
      (.log s)
      (let [r (.redo s)]
        (is (false? (.isSuccess r)))
        (is (instance? IllegalStateException (.getException r))))))
  (testing "接口上只有一份 jump（不是重复定义）"
    (is (= 1 (count (filter #(= "jump" (.getName %))
                            (.getDeclaredMethods DBSession)))))
    (doseq [n ["undo" "redo"]]
      (let [m (first (filter #(= n (.getName %))
                             (.getDeclaredMethods DBSession)))]
        (is (some? m))
        (is (= Result (.getReturnType m)))
        (is (zero? (count (.getParameterTypes m))))))))

(deftest dbmanager-get-is-not-a-public-api
  (let [m (.getDeclaredMethod Databases "get" (make-array Class 0))]
    (is (= DBManager (.getReturnType m)))
    (is (not (java.lang.reflect.Modifier/isPublic (.getModifiers m)))
        "get() 是包内装配入口，绝不对外暴露存储层句柄")
    (is (java.lang.reflect.Modifier/isStatic (.getModifiers m))))
  (testing "用户必须总是通过 Session 操作：历史整理走代理方法"
    (reset-fake!)
    (with-session [s]
      (.checkpoint s (DBLogMeta/checkpoint "baseline" nil nil))
      (.discardCheckpointCommits s (DBSnapshotPointer/memoryCheckpoint cp0))
      (is (= 1 (:discard-commits-calls @fake-state)))))
  (testing "Session 自己给定义元数据，不打门面的存储层入口"
    (with-session [s]
      (is (identical? types (.getTypes (.getSpec s)))))))

(deftest discard-checkpoint-commits-is-distinct-from-subtree
  (testing "契约上存在独立的基元 9，与基元 1 互补"
    (let [ms (into {} (map (fn [m] [(.getName m) m])
                           (.getDeclaredMethods DBManager)))]
      (doseq [n ["discardCheckpointSubtree" "discardCheckpointCommits"]]
        (let [m (get ms n)]
          (is (some? m))
          (is (= Result (.getReturnType m)))
          (is (= [clojure.lang.Keyword DBSnapshotPointer]
                 (vec (.getParameterTypes m))))))))
  (testing "基元 9 只清 COMMIT 与旁支，CHECKPOINT 节点本身保留"
    (reset-fake!)
    (with-session [s]
      (.discardCheckpointCommits s (DBSnapshotPointer/memoryCheckpoint cp0))
      (is (= 1 (:discard-commits-calls @fake-state)))
      (is (zero? (:discard-calls @fake-state)))))
  (testing "手动走基元 9 而非基元 1"
    (reset-fake!)
    (with-session [s]
      (.discardCheckpointCommits s (DBSnapshotPointer/memoryCheckpoint cp0))
      (.log s)
      (is (= 1 (:discard-commits-calls @fake-state)))
      (is (zero? (:discard-calls @fake-state))))))

(deftest detach-checkpoint-origin-is-a-session-proxied-manual-action
  (testing "溯源边切断是用户手动动作，不是配置项；经 Session 代理不带 dbid"
    (let [ms (into {} (map (fn [m] [(.getName m) m])
                           (.getDeclaredMethods DBSession)))
          m  (get ms "detachCheckpointOrigin")]
      (is (some? m))
      (is (= Result (.getReturnType m)))
      (is (= [DBSnapshotPointer] (vec (.getParameterTypes m))))
      (is (not (contains? ms "setClearCommitOnCheckpoint"))
          "切面逻辑不作为契约")))
  (testing "转发到底层，成功返回 Result 容器，不改 HEAD 不删节点"
    (reset-fake!)
    (with-session [s]
      (let [before (:head @fake-state)
            r      (.detachCheckpointOrigin s (DBSnapshotPointer/memoryCheckpoint cp0))]
        (is (.isSuccess r))
        (is (= 1 (:detach-calls @fake-state)))
        (is (= before (:head @fake-state)) "不改 HEAD")
        (is (zero? (:discard-calls @fake-state)) "不删 CHECKPOINT")
        (is (zero? (:discard-commits-calls @fake-state)) "不删 COMMIT")))))

;; ══════════════════════════════════════════
;; 历史树林：边怎么定位、为什么不是 Tree
;; ══════════════════════════════════════════

(deftest history-forest-locates-edges-by-triple
  (let [cp1 (CheckpointId. 1)
        c1 (CommitId. 1)
        c2 (CommitId. 2)
        ;; 两个 Checkpoint 下都有 CommitId 1 的节点：CommitId 不是全局键
        n-a  (DBCommitNode. cp0 c1 c0 "sha-a")
        n-a2 (DBCommitNode. cp0 c2 c1 "sha-b")
        n-b  (DBCommitNode. cp1 c1 c0 nil)
        f    (DBHistoryForest. [cp0 cp1] [n-a n-a2 n-b] root-ptr)]
    (testing "边由 (checkpoint, parent, commit) 三元组定位"
      (is (identical? n-a (.node f cp0 c1)))
      (is (identical? n-b (.node f cp1 c1)))
      (is (not= (.node f cp0 c1) (.node f cp1 c1))))
    (testing "节点即边：parent 起点、commit 终点、sha 决定指针可靠性；无业务载荷"
      (is (= c0 (.getParent n-a)))
      (is (= c1 (.getCommit n-a)))
      (is (= cp0 (.getCheckpoint n-a)))
      (is (= (DBSnapshotPointer/reliable cp0 c1 "sha-a") (.pointer n-a)))
      (is (false? (.isReliable (.pointer n-b))) "sha 可空 = 不可靠内存指针"))
    (testing "childrenOf 按 (checkpoint, parent) 两级索引，跨基线不串味"
      (is (= [c1] (vec (.childrenOf f cp0 c0))))
      (is (= [c2] (vec (.childrenOf f cp0 c1))))
      (is (= [c1] (vec (.childrenOf f cp1 c0))))
      (is (empty? (.childrenOf f cp1 c1)))
      (is (= #{cp0 cp1} (set (keys (.getChildren f))))))
    (testing "审计节点不携带业务对象：无 getDiff"
      (is (empty? (filter #(= "getDiff" (.getName %))
                          (.getDeclaredMethods DBCommitNode))))
      (is (= 4 (count (.getParameterTypes
                        (first (.getConstructors DBCommitNode)))))
          "构造器只有 checkpoint/commit/parent/sha"))
    (testing "多根、互不连通：这不是 Tree，HEAD 只标明权威分支"
      (is (= 2 (count (.getCheckpoints f))))
      (is (= 3 (count (.getNodes f))))
      (is (= root-ptr (.getHead f))))))

;; ══════════════════════════════════════════
;; CHECKPOINT 基线位置与 Checkpoint 溯源链
;; ══════════════════════════════════════════

(deftest checkpoint-position-is-a-pointer-not-an-empty-commit
  (let [cp0' (CheckpointId. 0)
        base (DBSnapshotPointer/memoryCheckpoint cp0')
        rel  (DBSnapshotPointer/reliableCheckpoint cp0' "base-sha")
        c1   (CommitId. 1)
        at1  (DBSnapshotPointer/reliable cp0' c1 "sha-1")]
    (testing "commit == null 指到 CHECKPOINT 本身，不伪造空提交"
      (is (true? (.isCheckpoint base)))
      (is (nil? (.getCommit base)))
      (is (false? (.isReliable base)))
      (is (true? (.isCheckpoint rel)))
      (is (true? (.isReliable rel)))
      (is (= cp0' (.getCheckpoint rel)))
      (is (.contains (.toString rel) "base"))
      (is (= rel (.withSha base "base-sha")))
      (is (not= base rel) "sha 参与 equals，基线位置同样如此"))
    (testing "基线排在任何 Commit 之前；compareTo 不炸 null"
      (is (neg? (.compareTo base at1)))
      (is (pos? (.compareTo at1 base)))
      (is (= 0 (.compareTo base (DBSnapshotPointer/memoryCheckpoint cp0'))))
      (is (neg? (.compareTo (DBSnapshotPointer/memoryCheckpoint (CheckpointId. 0))
                            (DBSnapshotPointer/memoryCheckpoint (CheckpointId. 1))))))
    (testing "CheckpointId.origin 是 Checkpoint 之间的边，保留历史先后"
      (let [cp1 (CheckpointId. 1 at1)
            cp2 (CheckpointId. 2 (DBSnapshotPointer/reliable cp1 (CommitId. 3) "sha-3"))]
        (is (true? (.isRoot cp0')))
        (is (false? (.isRoot cp1)))
        (is (identical? at1 (.getOrigin cp1)))
        (is (= cp0' (.parentCheckpoint cp1)))
        (is (= cp1 (.parentCheckpoint cp2)))
        (is (not= cp0' cp1) "身份只认 idNumber，origin 不参与 equals")
        (is (= (CheckpointId. 1) cp1) "同 idNumber 即便 origin 不同仍相等")))))

(deftest forest-checkpoint-position-and-origins
  (let [cp0' (CheckpointId. 0)
        cp1  (CheckpointId. 1 (DBSnapshotPointer/reliable cp0' (CommitId. 2) "sha-2"))
        c1   (CommitId. 1)
        c2   (CommitId. 2)
        ;; parent == null 的两条边：从各自 CHECKPOINT 基线位置出发的首批 Commit
        e1   (DBCommitNode. cp0' c1 nil "s1")
        e2   (DBCommitNode. cp1  c1 nil "s2")
        e3   (DBCommitNode. cp0' c2 c1 nil)
        f    (DBHistoryForest. [cp0' cp1] [e1 e2 e3]
                               (DBSnapshotPointer/reliableCheckpoint cp1 "cp-base"))]
    (testing "parent == null 定位到 Checkpoint 基线，childrenOf(cp, null) 给首批"
      (is (= [c1] (vec (.childrenOf f cp0' nil))))
      (is (= [c1] (vec (.childrenOf f cp1 nil))))
      (is (= [c2] (vec (.childrenOf f cp0' c1))))
      (is (nil? (.getParent e1)))
      (is (nil? (.node f cp0' nil)) "基线位置本身不是节点"))
    (testing "HEAD 可落在基线位置（新 CHECKPOINT + 无 COMMIT）"
      (is (true? (.isCheckpoint (.getHead f))))
      (is (= cp1 (.getCheckpoint (.getHead f)))))
    (testing "getCheckpointOrigins 给出 Checkpoint 之间的边，先后不丢"
      (is (= #{cp1} (set (keys (.getCheckpointOrigins f)))))
      (is (= cp0' (.getCheckpoint (.checkpointOrigin f cp1))))
      (is (nil? (.checkpointOrigin f cp0')) "根 Checkpoint 无来源")
      (is (nil? (.checkpointOrigin f (CheckpointId. 99)))))))

(deftest commit-result-pointer-stays-usable-after-async-sha-upgrade
  (reset-fake!)
  (with-session [s]
    (let [r1 (.commit s (item {:n 1}))]
      (.log s)                                   ; 排空刷盘，HEAD 升级为可靠指针
      (is (true? (.isReliable (.head s))))
      (is (false? (.isReliable (.getPointer (payload r1)))))
      ;; sha 只是安全保证、不参与乐观锁位置判定：
      ;; 用上一步返回的不可靠指针作 base 仍应成功提交
      (let [r2 (.commit s (.getPointer (payload r1)) (item {:n 2}) (DBLogMeta/empty))]
        (is (true? (.isSuccess r2)))
        (is (= 2 (count (:commits @fake-state))))))))

;; ══════════════════════════════════════════
;; 无变化不提交
;; ══════════════════════════════════════════

(deftest no-change-result-is-failure-without-exception
  (let [r (Result/failure nil)]
    (is (false? (.isSuccess r)))
    (is (nil? (.getException r)) "失败但不携带异常")
    (is (false? (.isPresent (.getValue r))) "失败态载荷不可观测")))

(deftest no-change-commit-does-not-write-anything
  (reset-fake!)
  (with-session [s]
    (.setAutoPrune s false)
    (let [d (item {:a 1})]
      (is (true? (.isSuccess (.commit s d))))
      (.log s)                                 ; 排空刷盘
      (let [before @fake-state
            st     (.state s)
            r      (.commit s d)
            r3     (.commit s (.getPointer (.state s)) d (DBLogMeta/empty))]
        (is (false? (.isSuccess r)) "ops 为空 = 无变化，不提交")
        (is (nil? (.getException r)) "失败但不是异常：error 为 null")
        (is (false? (.isPresent (.getValue r))) "失败态载荷不可观测")
        (is (false? (.isSuccess r3)) "三参提交同样拒绝")
        (is (nil? (.getException r3)))
        (is (false? (.isPresent (.getValue r3))) "失败态载荷不可观测")
        (is (= (.getPointer st) (.getPointer (.state s))) "HEAD 不动")
        (is (= (.getCurrent st) (.getCurrent (.state s))) "内存态不动")
        (is (= (:commits before) (:commits @fake-state)) "不产生 Commit")
        (is (= (:last-meta before) (:last-meta @fake-state)) "不写审计元信息")
        (is (= (:last-log before) (:last-log @fake-state)) "不写审计日志")
        (is (= (:compact-calls before) (:compact-calls @fake-state))
            "不触发自动清理")))
    ;; 拒绝之后，一次真实变化仍正常提交
    (let [r (.commit s (item {:a 2}))]
      (is (true? (.isSuccess r)))
      (is (some? (.getPointer (payload r)))))))

;; ══════════════════════════════════════════
;; 物化缓存的失效判据：内存窗口记账（零 IO）
;; ══════════════════════════════════════════

(deftest path-status-is-three-state-no-result-wrapper
  (is (= [DBPathStatus/UNCHANGED DBPathStatus/CHANGED DBPathStatus/UNKNOWN]
         (vec (DBPathStatus/values))))
  (is (= 3 (count (.getEnumConstants DBPathStatus)))))

(deftest diff-sequence-carries-lightweight-path-metadata
  (let [unknown (DBDiffSequence. root-ptr root-ptr [])]
    (is (false? (.pathsKnown unknown)))
    (is (nil? (.getTouchedPaths unknown)))
    (is (false? (.touchesPrefix unknown ["users" 0]))))
  (let [seq (DBDiffSequence. root-ptr root-ptr [(identity-diff)]
                             [["users" 0 "name"] ["meta" "title"]])]
    (is (true? (.pathsKnown seq)))
    ;; 相交规则与窗口共用：双向前缀、Int/Long 归一
    (is (true? (.touchesPrefix seq ["users" 0 "name"])))
    (is (true? (.touchesPrefix seq ["users" 0])))
    (is (true? (.touchesPrefix seq ["users"])))
    (is (true? (.touchesPrefix seq ["users" 0 "name" "first"])))
    (is (true? (.touchesPrefix seq ["users" (int 0) "name"])))
    (is (false? (.touchesPrefix seq ["meta" 0])) "不同键不相交")
    (is (true? (.touchesPrefix seq ["meta" "title"])))))

(deftest path-change-verdict-from-window-prefix-intersection
  (reset-fake!)
  (with-session [s]
    (.setMaxDiffCacheSize s 0)
    (.setAutoPrune s false)
    (.commit s (item {:a {:x 1} :b {:x 1}}))
    (let [p0 (.head s)]
      (.commit s (item {:a {:x 2} :b {:x 1}}))
      (.log s)                                 ; 排空刷盘，HEAD 升级可靠指针
      (let [calls (:diff-calls @fake-state)
            r1 (.pathChanged s [:a :x] p0)
            r2 (.pathChanged s [:a] p0)
            r3 (.pathChanged s [:a :x :deep] p0)
            r4 (.pathChanged s [:b] p0)
            r5 (.pathChanged s [:b :x] p0)
            r6 (.pathChanged s [:a (long 0)] p0)]
        (is (= DBPathStatus/CHANGED r1))
        (is (= DBPathStatus/CHANGED r2) "读了祖先：子树内变换算触及")
        (is (= DBPathStatus/CHANGED r3) "读更深路径：祖先被变换算触及")
        (is (= DBPathStatus/UNCHANGED r4) "兄弟分支不相交")
        (is (= DBPathStatus/UNCHANGED r5))
        (is (= DBPathStatus/UNCHANGED r6) "不同类型键不相交")
        (is (= calls (:diff-calls @fake-state)) "窗口判据零 IO：不查 DBManager"))
      ;; 同一节点位置，直接 UNCHANGED
      (is (= DBPathStatus/UNCHANGED (.pathChanged s [:a :x] (.head s))))
      ;; 结论缓存命中：再问不再扫窗口
      (dotimes [_ 3]
        (is (= DBPathStatus/CHANGED (.pathChanged s [:a :x] p0)))))))

(deftest window-verdict-cache-is-independent-and-large
  (reset-fake!)
  (with-session [s]
    (.setMaxDiffCacheSize s 0)                 ; 不限制判据窗口/缓存
    (.setAutoPrune s false)
    (.commit s (item {:a 1}))
    (.log s)
    (let [calls (:diff-calls @fake-state)]
      (is (= DBPathStatus/CHANGED (.pathChanged s [:a] root-ptr)))
      (dotimes [_ 5]
        (is (= DBPathStatus/CHANGED (.pathChanged s [:a] root-ptr))))
      (is (= calls (:diff-calls @fake-state)) "全程零 IO")))
  (let [c (DBPathVerdictCache.)]
    (is (> DBPathVerdictCache/DEFAULT_CAPACITY 100))
    (.reset c root-ptr)
    (.record c root-ptr (DBSnapshotPointer/memory cp0 (CommitId. 1)) [[:a]])
    (is (= 1 (.windowSize c)) "O(1) 一次 put")
    (is (= DBPathStatus/CHANGED
           (.status c root-ptr (DBSnapshotPointer/memory cp0 (CommitId. 1)) [:a])))
    (is (= DBPathStatus/UNCHANGED
           (.status c root-ptr (DBSnapshotPointer/memory cp0 (CommitId. 1)) [:b])))
    (let [before (.size c)]
      (.put c root-ptr root-ptr [:x] DBPathStatus/UNKNOWN)
      (is (= before (.size c)) "UNKNOWN 是能力边界，不固化成结论"))
    (let [before (.size c)]
      (.put c root-ptr root-ptr [:x] DBPathStatus/CHANGED)
      (is (= (inc before) (.size c))))
    (.clear c)
    (is (= 0 (.windowSize c)))
    (is (= 0 (.size c)))))

(deftest unknown-verdicts-are-zero-io-and-never-cached
  (reset-fake!)
  (with-session [s]
    (.commit s (item {:a 1}))
    (.log s)
    (let [calls (:diff-calls @fake-state)
          cross (DBSnapshotPointer/reliableCheckpoint (CheckpointId. 7) "x")
          old   (DBSnapshotPointer/reliable cp0 (CommitId. 999) "old")]
      (is (= DBPathStatus/UNKNOWN (.pathChanged s [:a] cross)) "跨 CHECKPOINT")
      (is (= DBPathStatus/UNKNOWN (.pathChanged s [:a] old)) "观测点不在窗口内")
      (is (= calls (:diff-calls @fake-state)) "零 IO、不查盘")
      ;; UNKNOWN 未缓存：窗口记账补上后同参数能重新判定
      (is (= DBPathStatus/UNKNOWN (.pathChanged s [:a] old))))
    ;; 非法参数也是 UNKNOWN，不抛异常
    (is (= DBPathStatus/UNKNOWN (.pathChanged s nil root-ptr)))
    (is (= DBPathStatus/UNKNOWN (.pathChanged s [:a] nil)))))

(deftest dbmanager-failure-cannot-affect-window-verdict
  (reset-fake!)
  (with-session [s]
    (.setAutoPrune s false)
    (.commit s (item {:a 1}))
    (.commit s (item {:a 2}))
    (.log s)
    ;; 即便 DBManager.diff 彻底不可用，判据仍由内存窗口给出
    (swap! fake-state assoc :fail-diff? true)
    (is (= DBPathStatus/CHANGED (.pathChanged s [:a] root-ptr)))
    (is (= DBPathStatus/UNCHANGED (.pathChanged s [:zzz] root-ptr)))
    (swap! fake-state assoc :fail-diff? false)))

(deftest compaction-keeps-window-and-checkpoint-resets-it
  (reset-fake!)
  (with-session [s]
    (.setAutoPrune s false)
    (.commit s (item {:a 1}))
    (.log s)
    (is (= DBPathStatus/CHANGED (.pathChanged s [:a] root-ptr)))
    (let [calls (:diff-calls @fake-state)]
      ;; 基元 7 融并 / 遍历 3 折叠由 Session 的配置驱动（autoPrune），
      ;; 窗口是关于演化的历史事实，不清
      (.setAutoPrune s true)
      (.setMaxDiffCacheSize s 1)
      (.commit s (item {:a 2}))
      (is (= DBPathStatus/CHANGED (.pathChanged s [:a] root-ptr)))
      (is (= calls (:diff-calls @fake-state))))
    ;; checkpoint 移到新 CHECKPOINT：窗口记账作废、锚点前移
    (.checkpoint s (DBLogMeta/checkpoint "release" nil nil))
    (is (= DBPathStatus/UNKNOWN (.pathChanged s [:a] root-ptr))
        "旧 CHECKPOINT 内的观测点已不在新窗口")
    (is (= DBPathStatus/UNCHANGED (.pathChanged s [:a] (.head s)))
        "新基线与 HEAD 同位置")))
