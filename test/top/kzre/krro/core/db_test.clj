(ns top.kzre.krro.core.db-test
  "top.kzre.krro.core.db 的测试套件（db.clj 从 rdb 迁移后的 API）。

   调用约定：所有操作都是 [dbdef params] 单一 arity；
   多态由 params 的 key 区分（:pred / :primary-key），无 by-id 变体。
   `db` 是 Database 的固定缩写（params 的 :db / SaveResult 的 :db）；
   表标识一律 :table 且必填，:spec 仅做行校验。
   EMPTY-STENCIL 区分「未提供」与「显式 nil」；stencil? 公开供自定义
   :id-gen-fn 判首条 id，默认 id-gen-fn 首个 id 为 0。"
  (:require [clojure.spec.alpha :as s]
            [clojure.test :refer :all]
            [top.kzre.krro.core.data :as d]
            [top.kzre.krro.core.db :as db])
  (:import [top.kzre.krro.core.data DataDiff IDiff IDataType IProxy Oplog]))

;; ═══════════════════════════════════════════════════════════
;; fixtures
;; ═══════════════════════════════════════════════════════════

;; spec 不把 :id 列为 :req —— 主键由 :primary-key 单独约束
(s/def ::name string?)
(s/def ::user (s/nilable number?))

(s/def ::id int?)
;; name-ref fixture 的 :user 引用的是 :users 的 :name（字符串），
;; 用另一个命名空间的同名关键字挂不同 spec，仍走 :req-un 的 :user。
(s/def :krro.name-ref/user string?)
(def ^:private users-spec (s/keys :req-un [::name] :opt-un [::id]))
(def ^:private posts-spec (s/keys :req-un [::user] :opt-un [::id]))

(defn- ct [dbdef params] (db/create-table dbdef params))

(def ^:private defs
  (-> (db/create {})
      (ct {:table :users :primary-key :id :spec users-spec})
      (ct {:table :posts :primary-key :id
           :spec posts-spec
           :foreign-keys [{:column :user
                           :references {:table :users :column :id}}]})))

(def ^:private cascade-defs
  (-> (db/create {})
      (ct {:table :users :primary-key :id :spec users-spec})
      (ct {:table :posts :primary-key :id
           :spec posts-spec
           :foreign-keys [{:column :user
                           :references {:table :users :column :id}
                           :on-delete :cascade}]})))

(def ^:private name-ref-defs
  (-> (db/create {})
      (ct {:table :users :spec users-spec})
      (ct {:table :posts :spec (s/keys :req-un [:krro.name-ref/user] :opt-un [::id])
           :foreign-keys [{:column :user
                           :references {:table :users :column :name}
                           :on-update :restrict}]})))

(defn- mk-db [data] (d/make-db [] data))
(defn- entries-of [db] (:entries (:diff-history db)))
(defn- data-of [r] (:data (:db r)))
(defn- current-of [db] (:current-idx (:diff-history db)))

(defn- save* [dbdef db table row & [metadata]]
  (db/save dbdef {:db db :table table :row row :metadata (or metadata {})}))

;; ═══════════════════════════════════════════════════════════
;; 参数契约（require-param! / 多态分派 / 哨兵只给 id）
;; ═══════════════════════════════════════════════════════════

(deftest params-contract-test
  (testing "缺必填参数不外抛：错误信息写进 :error / :error 的 :data"
    (let [r (db/save defs {:row {:name "a"}})
          e (:error r)]
      (is (some? e))
      (is (string? (:message e)))
      (is (= :db (:param (:data e))))
      (is (= [:row] (:available (:data e))))
      (is (nil? (:db r)))
      (is (identical? defs (:db-def r))))
    ;; :table 也是必填，不传时 :param 为 :table
    (let [e (:error (db/save defs {:db (mk-db {}) :row {:name "a"}}))]
      (is (some? e))
      (is (= :table (:param (:data e)))))
    (is (some? (:error (db/create-table (db/create {}) {:spec users-spec}))))
    (is (some? (:error (db/delete defs {:pred nil}))))
    (is (some? (:error (db/query defs {})))))
  (testing "existing-param：没传才用兜底值，显式 nil 原样保留"
    (let [db (mk-db {})]
      (is (instance? top.kzre.krro.core.db.QueryResult
                     (db/query defs {:db db :pred nil})))
      (is (= (:rows (db/query defs {:db db}))
             (:rows (db/query defs {:db db :idx nil})))))
    ;; :metadata 省略 → {}；显式 nil → 仍是 nil，不被兜底值吞掉
    (let [r1 (db/save defs {:db (mk-db {}) :table :users :row {:name "a"}})
          r2 (db/save defs {:db (mk-db {}) :table :users
                            :row {:name "a"} :metadata nil})]
      (is (= {} (:metadata (:entry r1))))
      (is (nil? (:metadata (:entry r2)))))
    ;; :last-id 显式 nil 是真实值，不退化成「未生成过」哨兵；
    ;; 状态在显式 DBState 里按表量化，不在 TableDef 上。
    (let [ddef (db/create-table (db/create {})
                                {:table :t :spec (s/keys :opt-un [::name])
                                 :last-id nil})
          td   (get-in ddef [:tables :t])]
      (is (nil? (get-in (db/state ddef) [:last-ids :t])))
      (is (nil? (:last-id td)))
      (is (= :t (:table td)))))
  (testing "delete 多态：:pred 与 :primary-key 恰好一个"
    (let [db (mk-db {:users {0 {:id 0 :name "a"}}})]
      (is (some? (:error (db/delete defs {:db db}))))
      (is (some? (:error (db/delete defs {:db db :pred nil :primary-key 0}))))
      (is (some? (:error (db/delete defs {:db db :primary-key nil}))))))
  (testing "query 多态：:pred 与 :primary-key 至多一个"
    (let [db (mk-db {})]
      (is (some? (:error (db/query defs {:db db :pred nil :primary-key 0}))))
      (is (some? (db/query defs {:db db :primary-key 0})))))
  (testing "没有 by-id 变体函数，也没有 where 宏"
    (is (nil? (ns-resolve 'top.kzre.krro.core.db 'delete-by-id)))
    (is (nil? (ns-resolve 'top.kzre.krro.core.db 'query-by-id)))
    (is (nil? (ns-resolve 'top.kzre.krro.core.db 'where)))
    (is (nil? (ns-resolve 'top.kzre.krro.core.db 'opt-param))))
  (testing "可见性：stencil? 公开，require-param! / existing-param / inc-id-fn 私有"
    (let [pub? (fn [sym] (nil? (:private (meta (ns-resolve 'top.kzre.krro.core.db sym)))))]
      (is (true? (pub? 'stencil?)))
      (is (= true (:private (meta (ns-resolve 'top.kzre.krro.core.db 'require-param!)))))
      (is (= true (:private (meta (ns-resolve 'top.kzre.krro.core.db 'existing-param)))))
      (is (= true (:private (meta (ns-resolve 'top.kzre.krro.core.db 'inc-id-fn))))))
    ;; 公开 stencil? 的实际用途：自定义 id-gen-fn 判首条 id
    (is (false? (db/stencil? 0)))
    (is (false? (db/stencil? nil)))
    (let [custom (fn [last] (if (db/stencil? last) 100 (inc last)))
          ddef   (db/create-table (db/create {})
                                  {:table :t :spec (s/keys :opt-un [::name])
                                   :id-gen-fn custom})
          r      (db/save ddef {:db (mk-db {}) :table :t :row {:name "a"}})]
      (is (= [100] (:keys r)))
      (is (= 100 (:id (first (:rows r)))))
      (is (= 100 (get-in (db/state (:db-def r)) [:last-ids :t]))))))

;; ═══════════════════════════════════════════════════════════
;; 定义是纯值
;; ═══════════════════════════════════════════════════════════

(deftest create-table-test
  (testing "create / create-table 返回新 DBDef，不修改入参"
    (let [empty (db/create {})
          one   (db/create-table empty {:table :users :spec users-spec})
          td    (get-in one [:tables :users])]
      (is (= {} (:tables empty)))
      (is (= #{:users} (set (keys (:tables one)))))
      (is (= :users (:table td)))
      (is (= :id (:primary-key td)))
      (is (= users-spec (:spec td)))
      (is (true? (:id-gen? td)))
      (is (ifn? (:id-gen-fn td)))
      ;; TableDef 是纯定义，无状态字段；该表 :last-ids 未生成过是哨兵
      (is (nil? (:last-id td)))
      (is (instance? top.kzre.krro.core.db.DBState (db/state one)))
      (is (db/stencil? (get-in (db/state one) [:last-ids :users])))))
  (testing "重复注册 / 非法外键定义记入 :error"
    (is (some? (:error (db/create-table defs {:table :users :spec users-spec}))))
    (is (some? (:error (db/create-table (db/create {})
                                  {:table :t :foreign-keys [{}]}))))
    (is (some? (:error (db/create-table (db/create {})
                                  {:table :t
                                   :foreign-keys [{:column :x
                                                   :references {:table :t}}]}))))
    (is (some? (:error (db/create-table (db/create {})
                                  {:table :t
                                   :foreign-keys [{:column :x
                                                   :references {:table :t :column :id}
                                                   :on-delete :bogus}]})))))
  (testing "外键默认值 :restrict，可改成 :cascade"
    (let [fk (first (:foreign-keys (get-in defs [:tables :posts])))]
      (is (= :restrict (:on-delete fk)))
      (is (= :restrict (:on-update fk)))
      (is (= :user (:column fk)))
      (is (= {:table :users :column :id} (:references fk))))
    (let [fk (first (:foreign-keys (get-in cascade-defs [:tables :posts])))]
      (is (= :cascade (:on-delete fk))))))

;; ═══════════════════════════════════════════════════════════
;; save
;; ═══════════════════════════════════════════════════════════

(deftest save-insert-test
  (testing "缺主键时自动 id 生成（哨兵 → 0），表索引与行内容一致"
    (let [r (save* defs (mk-db {}) :users {:name "a"})]
      (is (= 0 (:id (first (:rows r)))))
      (is (= [0] (:keys r)))
      (is (= {:id 0 :name "a"} (first (:rows r))))
      (is (= {0 {:id 0 :name "a"}} (get (data-of r) :users)))
      (is (= 0 (get-in (db/state (:db-def r)) [:last-ids :users])))))
  (testing "连续 insert：last-id 演进，冲突时继续往下生成"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users {:name "b"})
          r3 (save* (:db-def r2) (:db r2) :users {:name "c"})]
      (is (= [0 1 2] (map :id (mapcat :rows [r1 r2 r3]))))
      (is (= 2 (get-in (db/state (:db-def r3)) [:last-ids :users])))
      (is (= 3 (count (entries-of (:db r3)))))))
  (testing "每次 save = 一条 DiffEntry，metadata 原样落在 entry"
    (let [m {:who :alice :nested [1 2]}
          r (db/save defs {:db (mk-db {}) :table :users
                           :row {:name "a"} :metadata m})]
      (is (= 1 (count (entries-of (:db r)))))
      (is (some? (:entry r)))
      (is (= m (:metadata (:entry r))))
      (is (= [nil] (mapv :parent-idx (entries-of (:db r)))))
      (is (every? #(= :users (first (.getPath ^Oplog %))) (:ops (:entry r))))))
  (testing "ops 为空时 :entry 为 nil，无新增条目"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users (first (:rows r1)))]
      (is (nil? (:entry r2)))
      (is (identical? (:db r1) (:db r2)))
      (is (= 1 (count (entries-of (:db r2)))))))
  (testing ":table 必填、指定归属；:spec 只做行校验，不参与归属判断"
    (let [r (db/save defs {:db (mk-db {}) :table :users :row {:name "a"}})]
      (is (= [0] (:keys r)))
      (is (= {0 {:id 0 :name "a"}} (get (data-of r) :users))))
    ;; 缺 :table 记入 :error
    (is (some? (:error (db/save defs {:db (mk-db {}) :row {:name "a"}}))))
    ;; 表不存在记入 :error
    (is (some? (:error (db/save defs {:db (mk-db {}) :table :nope
                                     :row {:name "a"}}))))
    ;; 明确给了 :table 后，spec 不合格照样拒绝（不靠 spec 猜表）
    (is (some? (:error (save* defs (mk-db {}) :users {:unknown 1}))))
    ;; 两个表用同一个 spec 也不再有歧义：由 :table 决定
    (let [ambig (-> (db/create {})
                    (ct {:table :either :spec (s/keys :opt-un [::name])})
                    (ct {:table :also :spec (s/keys :opt-un [::name])}))]
      (is (nil? (:error (db/save ambig {:db (mk-db {}) :table :either
                                        :row {:name "a"}}))))
      (is (nil? (:error (db/save ambig {:db (mk-db {}) :table :also
                                        :row {:name "b"}})))))))

(deftest save-update-test
  (testing "同主键 save 是 update，不改表索引"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users {:id 0 :name "A"})]
      (is (= [0] (:keys r2)))
      (is (= {:id 0 :name "A"} (get-in (data-of r2) [:users 0])))
      (is (= 2 (count (entries-of (:db r2)))))
      (is (= (:data (d/db-undo (:db r2))) (data-of r1)))))
  (testing "父行被引用列变化：:on-update 默认 :restrict"
    (let [r1 (save* name-ref-defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:user "a"})]
      (is (some? (:entry r2)))
      (is (some? (:error (save* (:db-def r2) (:db r2) :users
                                {:id 0 :name "A"}))))))
  (testing "spec 校验失败 / 主键 nil 且关闭 id-gen"
    (is (some? (:error (save* defs (mk-db {}) :users {:name 42}))))
    (let [no-gen (db/create-table (db/create {})
                                  {:table :t :spec (s/keys :opt-un [::name])
                                   :id-gen? false})]
      (is (some? (:error (db/save no-gen {:db (mk-db {}) :table :t
                                          :row {:name "x"}})))))))

(deftest foreign-key-test
  (testing "外键值在父表不存在时拒绝"
    (is (some? (:error (save* defs (mk-db {}) :posts {:user 999})))))
  (testing "父行存在时通过；同一次 save 的 data 快照可见"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:user 0})]
      (is (= 0 (:user (get-in (data-of r2) [:posts 0]))))
      (is (= 2 (count (entries-of (:db r2)))))))
  (testing ":validator 契约为 (child-row parent-row)"
    (let [vdefs (-> (db/create {})
                    (ct {:table :users :spec users-spec})
                    (ct {:table :posts :spec posts-spec
                         :foreign-keys [{:column :user
                                         :references {:table :users :column :id}
                                         :validator (fn [child parent]
                                                      (is (map? child))
                                                      (is (map? parent))
                                                      (= "a" (:name parent)))}]}))
          r1 (save* vdefs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:user 0})]
      (is (some? (:entry r2))))))

;; ═══════════════════════════════════════════════════════════
;; delete（:pred / :primary-key 多态）
;; ═══════════════════════════════════════════════════════════

(deftest delete-test
  (testing ":pred 谓词删除，:restrict 遇子行记入 :error"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:user 0})]
      (is (some? (:error (db/delete (:db-def r2)
                              {:db (:db r2)
                               :pred #(= "a" (:name %))}))))))
  (testing "先删子行再删父行，:keys/:rows 与实际删除一致"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:user 0})
          r3 (db/delete (:db-def r2)
                        {:db (:db r2) :pred #(= 0 (:user %))})
          r4 (db/delete (:db-def r3)
                        {:db (:db r3) :primary-key 0})]
      (is (= [0] (:keys r3)))
      (is (= [0] (:keys r4)))
      (is (= {} (get-in (data-of r3) [:posts])))
      (is (= {} (get-in (data-of r4) [:users])))
      (is (= 4 (count (entries-of (:db r4)))))))
  (testing ":pred 是单参 (fn [row] bool)；显式 nil 表示全部"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:user 0})
          r3 (db/delete (:db-def r2)
                        {:db (:db r2) :pred #(= 0 (:user %))})]
      (is (= [0] (:keys r3)))
      (is (= {:user 0 :id 0} (first (:rows r3))))
      (is (= {} (get-in (data-of r3) [:posts])))
      (let [r4 (db/delete (:db-def r3) {:db (:db r3) :pred nil})]
        (is (= [0] (:keys r4)))
        (is (= {} (get-in (data-of r4) [:users]))))))
  (testing ":primary-key 即 by-id：跨表按主键值删"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (db/delete (:db-def r1) {:db (:db r1) :primary-key 0})]
      (is (= [0] (:keys r2)))
      (is (= {} (get-in (data-of r2) [:users])))))
  (testing ":cascade 递归删除子表"
    (let [r1 (save* cascade-defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:user 0})
          r3 (db/delete (:db-def r2) {:db (:db r2) :primary-key 0})]
      (is (= {} (get-in (data-of r3) [:users])))
      (is (= {} (get-in (data-of r3) [:posts])))
      (is (some? (:entry r3)))
      (is (= (:data (d/db-undo (:db r3))) (data-of r2))))))

;; ═══════════════════════════════════════════════════════════
;; 读（含任意历史节点）
;; ═══════════════════════════════════════════════════════════

(deftest query-test
  (let [r1 (save* defs (mk-db {}) :users {:name "a"})
        r2 (save* (:db-def r1) (:db r1) :posts {:user 0})
        r3 (save* (:db-def r2) (:db r2) :users {:id 0 :name "A"})
        ddefs (:db-def r3)
        db (:db r3)]
    (testing ":pred 是普通谓词函数，无 SQL 风格宏"
      (is (= ["A"] (mapv :name (:rows (db/query ddefs
                                                {:db db
                                                 :pred #(= "A" (:name %))}))))))
    (testing ":pred 跨所有表；省略或 nil 返回全部"
      (is (= 2 (count (:rows (db/query ddefs {:db db})))))
      (is (= 2 (count (:rows (db/query ddefs {:db db :pred nil})))))
      (is (= 1 (count (:rows (db/query ddefs
                                       {:db db
                                        :pred #(= 0 (:user %))}))))))
    (testing ":primary-key 即 by-id，跨表按主键值查"
      (let [q (db/query ddefs {:db db :primary-key 0})]
        (is (= 2 (count (:rows q))))
        (is (every? #(= 0 (:id %)) (:rows q))))
      (is (= [] (:rows (db/query ddefs {:db db :primary-key 999})))))
    (testing "从任意历史节点读：:root / entry idx，纯读不移动游标"
      (let [root-q (db/query ddefs {:db db :idx :root})
            at0    (db/query ddefs {:db db :idx 0 :primary-key 0})]
        (is (= 0 (count (:rows root-q))))
        (is (= ["a"] (mapv :name (:rows at0))))
        (is (= 2 (current-of db)))
        (is (= (:rows (db/query ddefs {:db db}))
               (:rows (db/query ddefs {:db db :idx nil}))))))))

;; ═══════════════════════════════════════════════════════════
;; 与 data.clj 的不变量 / AOF
;; ═══════════════════════════════════════════════════════════

(deftest data-layer-invariant-test
  (let [r1 (save* defs (mk-db {}) :users {:name "a"})
        r2 (save* (:db-def r1) (:db r1) :posts {:user 0})
        db (:db r2)]
    (testing "(:data db) 恒等于 current-idx 的单步重建结果"
      (is (= (:data db) (d/data-at db (current-of db))))
      (is (= (:data db)
             (d/rebuild-data db {} (current-of db)))))
    (testing "undo / redo 只在该 Database 自己的历史树上走"
      (let [u (d/db-undo db)]
        (is (= 0 (current-of u)))
        (is (= (data-of r1) (:data u)))
        (is (= (:data db) (:data (d/db-redo u))))))
    (testing "AOF 条目可 load-db 重放"
      (let [loaded (d/load-db [] {} (entries-of db))]
        (is (= (:data db) (:data loaded)))
        (is (= (entries-of db) (entries-of loaded)))))
    (testing "DBDef 不进 data 树：data 里只有已定义的表与行"
      (is (= #{:users :posts} (set (keys (:data db)))))
      (is (every? map? (vals (:data db)))))))

;; ═══════════════════════════════════════════════════════════
;; 对外错误边界：内部异常不外抛，写进 :error 并返回原数据
;; ═══════════════════════════════════════════════════════════

(deftest error-boundary-test
  (testing "成功时 :error 恒为 nil"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (db/query defs {:db (:db r1)})
          r3 (db/delete (:db-def r1) {:db (:db r1) :primary-key 0})
          d4 (db/create-table (db/create {}) {:table :t :spec users-spec})]
      (is (nil? (:error r1)))
      (is (nil? (:error r2)))
      (is (nil? (:error r3)))
      (is (nil? (:error d4)))))
  (testing "save 失败：返回原 db / 原 db-def，不写 AOF、不外抛"
    (let [db     (mk-db {:users {0 {:id 0 :name "a"}}})
          before (count (entries-of db))
          r      (save* defs db :users {:name 42})     ; spec 校验失败
          e      (:error r)]
      (is (some? e))
      (is (string? (:message e)))
      (is (= clojure.lang.ExceptionInfo (:class e)))
      (is (map? (:data e)))
      (is (identical? db (:db r)))
      (is (identical? defs (:db-def r)))
      (is (nil? (:entry r)))
      (is (= [] (:rows r)))
      (is (= [] (:keys r)))
      (is (= before (count (entries-of (:db r)))))))
  (testing "delete 失败：返回原 db，:rows/:keys 空"
    (let [db (mk-db {:users {0 {:id 0 :name "a"}}})
          r  (db/delete defs {:db db :primary-key nil})]
      (is (some? (:error r)))
      (is (identical? db (:db r)))
      (is (identical? defs (:db-def r)))
      (is (nil? (:entry r)))
      (is (= [] (:rows r)))
      (is (= [] (:keys r)))))
  (testing "query 失败：:rows 为空且 :error 有内容"
    (let [db (mk-db {})
          r  (db/query defs {:db db :pred nil :primary-key 0})]
      (is (some? (:error r)))
      (is (string? (:message (:error r))))
      (is (= [] (:rows r)))
      ;; :available 是全部 params key（含 :db），不是「选择器个数」
      (is (= #{:db :pred :primary-key}
             (set (:available (:data (:error r))))))))
  (testing "内部错误全覆盖，都不外抛"
    (let [db    (mk-db {})
          cases [(fn [] (save* defs db :posts {:user 999}))        ; 外键拒绝
                 (fn [] (db/delete defs {:db db}))                  ; 选择器缺失
                 (fn [] (db/save defs {:db db :table :nope
                                       :row {:name "a"}}))           ; 表不存在
                 (fn [] (db/save defs {:db db :row {:name "a"}}))   ; 缺 :table
                 (fn [] (db/query defs {:db db
                                        :pred #(= 1 %)
                                        :primary-key 0}))]]         ; 选择器歧义
      (doseq [f cases]
        (let [r (f)]
          (is (some? (:error r)))
          (is (string? (:message (:error r))))))))
  (testing "自定义 :id-gen-fn 抛异常也被边界接住，message/data 原样带出"
    (let [boom (fn [_] (throw (ex-info "id generator exploded" {:why :test})))
          ddef (db/create-table (db/create {})
                                {:table :t :spec (s/keys :opt-un [::name])
                                 :id-gen-fn boom})
          db   (mk-db {})
          r    (db/save ddef {:db db :table :t :row {:name "a"}})]
      (is (= "id generator exploded" (:message (:error r))))
      (is (= {:why :test} (:data (:error r))))
      (is (identical? db (:db r)))
      (is (nil? (:entry r)))))
  (testing "create-table 失败：返回原 dbdef 内容 + :error，且可继续链式使用"
    (let [empty (db/create {})
          bad   (db/create-table empty {:spec users-spec})]
      (is (some? (:error bad)))
      (is (= {} (:tables bad)))
      (is (nil? (:error (db/create-table bad {:table :t :spec users-spec}))))
      (is (= #{:t} (set (keys (:tables
                                (db/create-table bad {:table :t
                                                       :spec users-spec}))))))))
  (testing "失败后 db 的 current-idx 与历史树完全未动"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          db (:db r1)
          r2 (save* (:db-def r1) db :users {:name 42})]
      (is (= (current-of db) (current-of (:db r2))))
      (is (= (entries-of db) (entries-of (:db r2))))
      (is (= (:data db) (:data (:db r2)))))))

;; ═══════════════════════════════════════════════════════════
;; 第二处约束：data.clj 的叶子校验（保存时显式执行）
;; ═══════════════════════════════════════════════════════════

(defn- file-path [^java.io.File f] (.getPath f))

(defn- file-dt
  "把 java.io.File 注册成自定义叶子类型；流约定与 data_test 的 string-dt 同构。"
  []
  (reify IDataType
    (typeKey [_] :krro/file)
    (typeClass [_] java.io.File)
    (writeInstance [_ out inst]
      (.write ^java.io.OutputStream out
              (.getBytes ^String (file-path inst) "UTF-8")))
    (readInstance [_ in]
      (let [baos (java.io.ByteArrayOutputStream.)
            buf  (byte-array 256)]
        (loop []
          (let [n (.read ^java.io.InputStream in buf)]
            (when (pos? n) (.write baos buf 0 n) (recur))))
        (java.io.File. (String. (.toByteArray baos) "UTF-8"))))
    (writeDiff [_ out diff]
      (let [dos (java.io.DataOutputStream. out)
            ob  (.getBytes ^String (file-path (.undo ^DataDiff diff nil)) "UTF-8")
            nb  (.getBytes ^String (file-path (.apply ^DataDiff diff nil)) "UTF-8")]
        (.writeInt dos (alength ob)) (.write dos ob)
        (.writeInt dos (alength nb)) (.write dos nb)
        (.flush dos)))
    (readDiff [_ in]
      (let [dis (java.io.DataInputStream. in)
            oa  (byte-array (.readInt dis))]
        (.readFully dis oa)
        (let [na (byte-array (.readInt dis))]
          (.readFully dis na)
          (DataDiff.
            (reify IDiff (apply [_ _] (java.io.File. (String. na "UTF-8"))))
            (reify IDiff (apply [_ _] (java.io.File. (String. oa "UTF-8"))))))))
    (diff [_ old nxt]
      (DataDiff.
        (reify IDiff (apply [_ t] nxt))
        (reify IDiff (apply [_ t] old))))))

(deftest leaf-validation-test
  (testing "data.clj 允许的标量叶子全部通过"
    (let [db      (mk-db {})
          scalars [nil true 1 1.5 "s" :k 'sym \c
                   (java.util.UUID/randomUUID)
                   (java.util.Date.)
                   (java.net.URI. "http://example.com")]]
      (doseq [v scalars]
        (let [r (db/save defs {:db db :table :users
                               :row {:name "a" :extra v}})]
          (is (nil? (:error r)))
          (is (= [0] (:keys r)))))))
  (testing "嵌套 map / vector 内的标量也逐层通过"
    (let [r (db/save defs {:db (mk-db {}) :table :users
                           :row {:name "a"
                                 :extra {:x [1 nil {:y \c}]}}})]
      (is (nil? (:error r)))))
  (testing "函数 / atom / 未注册对象被拦下，:error 的 :data 带 table 与 path"
    (let [db (mk-db {})]
      (doseq [v [(fn []) (atom 1) (java.io.File. "/tmp/x")]]
        (let [r (db/save defs {:db db :table :users
                               :row {:name "a" :extra v}})]
          (is (some? (:error r)))
          (is (= "Invalid leaf value in row" (:message (:error r))))
          (is (= :users (:table (:data (:error r)))))
          (is (= [:extra] (:path (:data (:error r)))))
          (is (some? (:value-class (:data (:error r)))))
          (is (identical? db (:db r)))
          (is (nil? (:entry r)))))))
  (testing "嵌套容器深处的非法值也被逐层遍历拦下"
    (let [r (db/save defs {:db (mk-db {}) :table :users
                           :row {:name "a"
                                 :extra {:x [1 {:y (fn [])}]}}})]
      (is (some? (:error r)))
      (is (= [:extra :x 1 :y] (:path (:data (:error r)))))))
  (testing "diff-at 的 identical? 短路也不跳过叶子校验"
    ;; 新旧行共享同一个含非法叶子的容器，只改另一个字段；
    ;; 只靠变化路径 diff 会跳过该子树。
    (let [shared {:bad (fn [])}
          db     (mk-db {:users {0 {:id 0 :name "a" :shared shared}}})
          r      (db/save defs {:db db :table :users
                                :row {:id 0 :name "A" :shared shared}})]
      (is (some? (:error r)))
      (is (= [:shared :bad] (:path (:data (:error r)))))
      (is (identical? db (:db r)))
      (is (= 0 (count (entries-of (:db r)))))))
  (testing "已注册 IDataType 实例是合法叶子（用 (:data-types db) 判定）"
    (let [db (d/make-db [(file-dt)] {})
          r  (db/save defs {:db db :table :users
                            :row {:name "a" :file (java.io.File. "/tmp/x")}})]
      (is (nil? (:error r)))
      (is (= [0] (:keys r)))))
  (testing "IProxy 是合法叶子形态，db 层预检不物化它"
    (let [called (atom 0)
          proxy  (reify IProxy
                   (materialize [_] (swap! called inc) "proxied"))
          r      (db/save defs {:db (mk-db {}) :table :users
                                :row {:name "a" :extra proxy}})]
      (is (nil? (:error r))))))

;; ═══════════════════════════════════════════════════════════
;; 关联查询 inner-join / left-join
;; ═══════════════════════════════════════════════════════════

(defn- join-fixture []
  (let [r1 (save* defs (mk-db {}) :users {:name "a"})
        r2 (save* (:db-def r1) (:db r1) :users {:name "b"})
        r3 (save* (:db-def r2) (:db r2) :posts {:user 0})
        r4 (save* (:db-def r3) (:db r3) :posts {:user 0})]
    {:dbdef (:db-def r4) :db (:db r4)}))

(defn- join-params [f extra]
  (merge {:db (:db f)
          :table-a :users :table-b :posts
          :join-on {:local :id :foreign :user}
          :merge (fn [u p] {:user (:name u) :post (:id p)})}
         extra))

(deftest inner-join-test
  (let [f (join-fixture)]
    (testing "只保留两侧匹配的行，多个右匹配各出一行"
      (let [r (db/inner-join (:dbdef f) (join-params f {}))]
        (is (nil? (:error r)))
        (is (instance? top.kzre.krro.core.db.QueryResult r))
        (is (= 2 (count (:rows r))))
        (is (= #{"a"} (set (map :user (:rows r)))))
        (is (= #{0 1} (set (map :post (:rows r)))))))
    (testing "无匹配列时结果为空"
      (let [r (db/inner-join (:dbdef f)
                             (join-params f {:join-on {:local :name
                                                       :foreign :user}}))]
        (is (= [] (:rows r)))))
    (testing ":idx 从任意历史节点派生，纯读不移动游标"
      (let [r (db/inner-join (:dbdef f) (join-params f {:idx :root}))]
        (is (= [] (:rows r)))
        (is (= 3 (current-of (:db f)))))
      (let [r (db/inner-join (:dbdef f) (join-params f {:idx 0}))]
        (is (= [] (:rows r)))))))

(deftest left-join-test
  (let [f (join-fixture)]
    (testing "左表行全部保留；无匹配时 :merge 第二参数为 nil"
      (let [r (db/left-join (:dbdef f) (join-params f {}))]
        (is (nil? (:error r)))
        (is (= 3 (count (:rows r))))
        (is (= 2 (count (filter #(= "a" (:user %)) (:rows r)))))
        (is (= [{:user "b" :post nil}]
               (filter #(nil? (:post %)) (:rows r))))))
    (testing "右表多个匹配也各出一行（与 inner-join 一致）"
      (let [r (db/left-join (:dbdef f) (join-params f {}))]
        (is (= 2 (count (remove #(nil? (:post %)) (:rows r)))))))
    (testing ":idx 从任意历史节点派生"
      (let [r (db/left-join (:dbdef f) (join-params f {:idx 0}))]
        (is (= [{:user "a" :post nil}] (:rows r))))
      (is (= [] (:rows (db/left-join (:dbdef f)
                                     (join-params f {:idx :root}))))))))

(deftest join-params-contract-test
  (let [f (join-fixture)]
    (testing "缺必填参数 / 表不存在 / :join-on 不全 / :merge 非 ifn? 都写进 :error"
      (let [bad [(join-params f {:table-a nil})
                 (assoc (dissoc (join-params f {}) :table-b) :table-b nil)
                 (dissoc (join-params f {}) :table-a)
                 (dissoc (join-params f {}) :join-on)
                 (dissoc (join-params f {}) :merge)
                 (join-params f {:table-b :nope})
                 (join-params f {:join-on {}})
                 (join-params f {:merge 1})
                 (join-params f {:db nil})]]
        (doseq [p bad]
          (let [ri (db/inner-join (:dbdef f) p)
                rl (db/left-join (:dbdef f) p)]
            (is (some? (:error ri)))
            (is (some? (:error rl)))
            (is (= [] (:rows ri)))
            (is (= [] (:rows rl)))))))
    (testing "join 不外抛，失败时 :error 的 :message 可用"
      (let [r (db/inner-join (:dbdef f) (dissoc (join-params f {}) :join-on))]
        (is (string? (:message (:error r))))))))

;; ═══════════════════════════════════════════════════════════
;; 拓展 1：transact（多操作合成一条 entry）
;; ═══════════════════════════════════════════════════════════

(deftest transact-test
  (testing "多操作合成一条 DiffEntry；跨表累积，父行对子行外键可见"
    (let [db (mk-db {})
          r  (db/transact defs
                          {:db db
                           :ops [{:op :save :table :users :row {:name "a"}}
                                 {:op :save :table :posts :row {:user 0}}]
                           :metadata {:who :tx}})]
      (is (nil? (:error r)))
      (is (= 1 (count (entries-of (:db r)))))
      (is (some? (:entry r)))
      (is (= {:who :tx} (:metadata (:entry r))))
      (is (= [0 0] (:keys r)))
      (is (= 2 (count (:rows r))))
      (is (= {:users {0 {:id 0 :name "a"}}
              :posts {0 {:id 0 :user 0}}} (:data (:db r))))
      (is (= [nil] (mapv :parent-idx (entries-of (:db r)))))))
  (testing "单独先 save 子行会失败，transact 同批则成立"
    (is (some? (:error (save* defs (mk-db {}) :posts {:user 0}))))
    (is (nil? (:error (db/transact defs
                                   {:db (mk-db {})
                                    :ops [{:op :save :table :users :row {:name "a"}}
                                          {:op :save :table :posts :row {:user 0}}]})))))
  (testing "delete op 参与累积：同事务先写后删，最终状态一致"
    (let [r (db/transact defs
                         {:db (mk-db {})
                          :ops [{:op :save :table :users :row {:name "a"}}
                                {:op :delete :table :users :primary-key 0}]})]
      (is (nil? (:error r)))
      (is (= 1 (count (entries-of (:db r)))))
      (is (= {:users {}} (:data (:db r))))
      (is (= 2 (count (:keys r))))))
  (testing "全部无变化时 :entry 为 nil，不写空 AOF 条目"
    (let [r (db/transact defs {:db (mk-db {}) :ops []})]
      (is (nil? (:error r)))
      (is (nil? (:entry r)))
      (is (= 0 (count (entries-of (:db r)))))))
  (testing "非法 :ops 记入 :error 并返回原 db"
    (let [db (mk-db {})]
      (doseq [p [{:db db}
                 {:db db :ops :not-a-vector}
                 {:db db :ops [{:op :bogus}]}
                 {:db db :ops [{:op :save :row {:name "a"}}]}
                 {:db db :ops [{:op :save :table :nope :row {:name "a"}}]}]]
        (let [r (db/transact defs p)]
          (is (some? (:error r)))
          (is (identical? db (:db r)))
          (is (identical? defs (:db-def r)))
          (is (nil? (:entry r)))))))
  (testing "undo 一次撤回整批（事务边界 = 一条 entry）"
    (let [r (db/transact defs
                         {:db (mk-db {})
                          :ops [{:op :save :table :users :row {:name "a"}}
                                {:op :save :table :posts :row {:user 0}}]})
          u (d/db-undo (:db r))]
      (is (= {} (:data u)))
      (is (nil? (current-of u)))
      (is (= 1 (count (entries-of u)))))))

;; ═══════════════════════════════════════════════════════════
;; 拓展 2：:unique（含复合唯一）
;; ═══════════════════════════════════════════════════════════

(def ^:private unique-defs
  (-> (db/create {})
      (ct {:table :users :spec users-spec :unique :name})
      (ct {:table :pairs :spec (s/keys :opt-un [::id]) :unique [[:a :b]]})))

(deftest unique-constraint-test
  (testing ":unique 归一化成约束组向量"
    (let [u  (:unique (get-in unique-defs [:tables :users]))
          cp (:unique (get-in unique-defs [:tables :pairs]))]
      (is (= [[:name]] u))
      (is (= [[:a :b]] cp))))
  (testing "唯一列冲突记入 :error，返回原 db"
    (let [r1 (save* unique-defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users {:name "a"})
          e  (:error r2)]
      (is (nil? (:error r1)))
      (is (some? e))
      (is (= "Unique constraint violation" (:message e)))
      (is (= :users (:table (:data e))))
      (is (= [:name] (:columns (:data e))))
      (is (= ["a"] (:value (:data e))))
      (is (identical? (:db r1) (:db r2)))
      (is (nil? (:entry r2)))))
  (testing "更新自身不违反唯一（排除自身 pk）"
    (let [r1 (save* unique-defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users {:id 0 :name "A"})]
      (is (nil? (:error r2)))
      (is (= "A" (get-in (data-of r2) [:users 0 :name])))))
  (testing "复合唯一：组内两列组合才冲突"
    (let [ddef (:db-def (save* unique-defs (mk-db {}) :pairs {:a 1 :b 2}))
          d0   (:db (save* unique-defs (mk-db {}) :pairs {:a 1 :b 2}))]
      (is (nil? (:error (save* ddef d0 :pairs {:a 1 :b 3}))))
      (is (some? (:error (save* ddef d0 :pairs {:a 1 :b 2}))))))
  (testing "transact 同批两行唯一冲突也查出（基于累积 data）"
    (let [r (db/transact unique-defs
                         {:db (mk-db {})
                          :ops [{:op :save :table :users :row {:name "a"}}
                                {:op :save :table :users :row {:name "a"}}]})]
      (is (some? (:error r)))
      (is (= "Unique constraint violation" (:message (:error r))))
      (is (= 0 (count (entries-of (:db r)))))))
  (testing "delete 后唯一值可复用"
    (let [r1 (save* unique-defs (mk-db {}) :users {:name "a"})
          r2 (db/delete (:db-def r1) {:db (:db r1) :primary-key 0})
          r3 (save* (:db-def r2) (:db r2) :users {:name "a"})]
      (is (nil? (:error r3))))))

;; ═══════════════════════════════════════════════════════════
;; 拓展 3：validate-db（全快照体检）
;; ═══════════════════════════════════════════════════════════

(deftest validate-db-test
  (testing "自洽快照 :errors 为空，:error 为 nil，且不改状态"
    (let [db (mk-db {:users {0 {:id 0 :name "a"}}})
          r  (db/validate-db defs {:db db})]
      (is (instance? top.kzre.krro.core.db.ValidationResult r))
      (is (= [] (:errors r)))
      (is (nil? (:error r)))
      (is (= 0 (count (entries-of db))))
      (is (= {:users {0 {:id 0 :name "a"}}} (:data db)))))
  (testing "发现 spec 与 unique 违规，逐条带 :table / :path / :message / :data"
    (let [db (mk-db {:users {0 {:id 0 :name "a"}
                             1 {:id 1 :name 42}
                             2 {:id 2 :name "a"}}})
          r  (db/validate-db unique-defs {:db db})
          msgs (set (map :message (:errors r)))]
      (is (nil? (:error r)))
      (is (>= (count (:errors r)) 2))
      (is (contains? msgs "Spec validation failed for row"))
      (is (contains? msgs "Unique constraint violation"))
      (is (every? #(= :users (:table %)) (:errors r)))
      (is (every? #(vector? (:path %)) (:errors r)))
      (is (every? #(string? (:message %)) (:errors r)))
      (is (every? #(map? (:data %)) (:errors r)))))
  (testing "叶子违规也被收集（diff-at 的 identical? 短路盲区）"
    (let [db (mk-db {:users {0 {:id 0 :name "a" :bad (fn [])}}})
          r  (db/validate-db defs {:db db})]
      (is (= ["Invalid leaf value in row"] (mapv :message (:errors r))))
      (is (= [0] (:path (first (:errors r)))))
      (is (= [:bad] (:path (:data (first (:errors r))))))))
  (testing ":idx 从任意历史节点派生，纯读不移动游标"
    (let [r1 (save* unique-defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users {:name "b"})
          db (:db r2)
          at-root (db/validate-db (:db-def r2) {:db db :idx :root})]
      (is (= [] (:errors at-root)))
      (is (= 1 (current-of db)))))
  (testing "缺 :db 写进 :error，:errors 为空"
    (let [r (db/validate-db defs {})]
      (is (some? (:error r)))
      (is (= [] (:errors r))))))

;; ═══════════════════════════════════════════════════════════
;; 拓展 4：引用完整性的完整形态
;; ═══════════════════════════════════════════════════════════

(s/def ::ref (s/nilable string?))
(def ^:private deep-spec (s/keys :opt-un [::id ::ref]))

(defn- set-mode-defs [mode & [extra]]
  (-> (db/create {})
      (ct {:table :users :spec users-spec})
      (ct (merge {:table :posts :spec deep-spec
                  :foreign-keys [{:column :ref
                                  :references {:table :users :column :name}
                                  :on-delete mode}]}
                 extra))))

(def ^:private deep-defs
  (-> (db/create {})
      (ct {:table :users :spec users-spec})
      (ct {:table :posts :spec deep-spec
           :foreign-keys [{:column :ref
                           :references {:table :users :column :name}
                           :on-update :cascade}]})
      (ct {:table :comments :spec deep-spec
           :foreign-keys [{:column :ref
                           :references {:table :posts :column :ref}
                           :on-update :cascade}]})))

(def ^:private extractor-defs
  (-> (db/create {})
      (ct {:table :users :spec users-spec})
      (ct {:table :posts :spec deep-spec
           :foreign-keys [{:extractor (fn [row] (:ref row))
                           :write-back (fn [row v] (assoc row :ref v))
                           :references {:table :users :column :name}
                           :on-delete :set-null}]})))

(deftest referential-integrity-test
  (testing ":on-delete :set-null 回写子行引用值为 nil，不删子行"
    (let [ddef (set-mode-defs :set-null)
          r1   (save* ddef (mk-db {}) :users {:name "a"})
          r2   (save* (:db-def r1) (:db r1) :posts {:ref "a"})
          r3   (db/delete (:db-def r2) {:db (:db r2) :table :users :primary-key 0})]
      (is (nil? (:error r3)))
      (is (= {} (get-in (data-of r3) [:users])))
      (is (= {:id 0 :ref nil} (get-in (data-of r3) [:posts 0])))))
  (testing ":on-delete :set-default 用 :default 回写"
    (let [ddef' (-> (db/create {})
                    (ct {:table :users :spec users-spec})
                    (ct {:table :posts :spec deep-spec
                         :foreign-keys [{:column :ref
                                         :references {:table :users :column :name}
                                         :on-delete :set-default
                                         :default "none"}]}))
          r1 (save* ddef' (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:ref "a"})
          r3 (db/delete (:db-def r2) {:db (:db r2) :table :users :primary-key 0})]
      (is (nil? (:error r3)))
      (is (= {:id 0 :ref "none"} (get-in (data-of r3) [:posts 0])))))
  (testing ":on-update :cascade 递归到孙表"
    (let [r1 (save* deep-defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:ref "a"})
          r3 (save* (:db-def r2) (:db r2) :comments {:ref "a"})
          r4 (save* (:db-def r3) (:db r3) :users {:id 0 :name "A"})]
      (is (nil? (:error r4)))
      (is (= "A" (get-in (data-of r4) [:users 0 :name])))
      (is (= "A" (get-in (data-of r4) [:posts 0 :ref])))
      (is (= "A" (get-in (data-of r4) [:comments 0 :ref])))))
  (testing "extractor 型 fk 用 :write-back 参与 :set-null"
    (let [r1 (save* extractor-defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :posts {:ref "a"})
          r3 (db/delete (:db-def r2) {:db (:db r2) :table :users :primary-key 0})]
      (is (nil? (:error r3)))
      (is (= {:id 0 :ref nil} (get-in (data-of r3) [:posts 0])))))
  (testing "extractor 型 fk 缺 :write-back 时 create-table 拒绝回写模式"
    (is (some? (:error
                 (db/create-table (db/create {})
                                  {:table :posts :spec deep-spec
                                   :foreign-keys [{:extractor (fn [r] (:ref r))
                                                   :references {:table :users
                                                                :column :name}
                                                   :on-delete :set-null}]}))))))

;; ═══════════════════════════════════════════════════════════
;; 拓展 5：派生索引 + 查询参数
;; ═══════════════════════════════════════════════════════════

(def ^:private indexed-defs
  (-> (db/create {})
      (ct {:table :users :spec users-spec :indexes [:name]})))

(def ^:private idx-data
  {:users {0 {:id 0 :name "a"}
           1 {:id 1 :name "b"}
           2 {:id 2 :name "a"}}})

(deftest derived-index-and-query-options-test
  (testing ":indexes 是派生声明，不进 (:data db)"
    (let [db (mk-db idx-data)]
      (is (= [:name] (:indexes (get-in indexed-defs [:tables :users]))))
      (is (= #{:users} (set (keys (:data db)))))
      (is (= [] (:errors (db/validate-db indexed-defs {:db db}))))))
  (testing ":eq 走派生索引的结果与全表扫描一致"
    (let [db (mk-db idx-data)
          hit (db/query indexed-defs {:db db :table :users :eq {:name "a"}})
          scan (db/query defs {:db db :table :users :pred #(= "a" (:name %))})]
      (is (nil? (:error hit)))
      (is (= 2 (count (:rows hit))))
      (is (= (set (:rows scan)) (set (:rows hit))))
      (is (= [] (:rows (db/query indexed-defs
                                 {:db db :table :users :eq {:name "z"}}))))))
  (testing ":eq 与 :primary-key 共存时不丢选择器"
    (let [db (mk-db idx-data)]
      (is (= [{:id 1 :name "b"}]
             (:rows (db/query indexed-defs
                              {:db db :table :users :primary-key 1
                               :eq {:name "b"}}))))
      (is (= [] (:rows (db/query indexed-defs
                                 {:db db :table :users :primary-key 1
                                  :eq {:name "a"}}))))))
  (testing ":order-by / :limit / :select"
    (let [db (mk-db idx-data)
          q (db/query indexed-defs {:db db :table :users})]
      (is (= ["a" "a" "b"] (mapv :name (:rows (db/query indexed-defs
                                                          {:db db :table :users
                                                           :order-by :name})))))
      (is (= 2 (count (:rows (db/query indexed-defs
                                       {:db db :table :users :limit 2})))))
      (is (= #{{:name "a"} {:name "b"}}
             (set (:rows (db/query indexed-defs
                                   {:db db :table :users :select [:name]})))))
      (let [names (:rows (db/query indexed-defs
                                    {:db db :table :users
                                     :select :name}))]
        (is (= 3 (count names)))
        (is (= #{"a" "b"} (set names))))
      (is (= 3 (count (:rows q)))))))
  (testing "join 用右表派生索引时语义不变"
    (let [ddef (-> (db/create {})
                   (ct {:table :users :spec users-spec})
                   (ct {:table :posts :spec posts-spec :indexes [:user]}))
          r1 (save* ddef (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users {:name "b"})
          r3 (save* (:db-def r2) (:db r2) :posts {:user 0})
          r4 (save* (:db-def r3) (:db r3) :posts {:user 0})
          db (:db r4)
          q (db/inner-join (:db-def r4)
                           {:db db :table-a :users :table-b :posts
                            :join-on {:local :id :foreign :user}
                            :merge (fn [u p] [(:name u) (:id p)])})]
      (is (nil? (:error q)))
      (is (= #{["a" 0] ["a" 1]} (set (:rows q))))))

;; ═══════════════════════════════════════════════════════════
;; 显式量化状态 DBState / DBDef 独立于 Database 历史
;; ═══════════════════════════════════════════════════════════

(deftest dbdef-state-test
  (testing "create 单一 [params]；[state] 是 DBDef 正式字段，显式维护"
    (let [d0 (db/create {})]
      (is (instance? top.kzre.krro.core.db.DBDef d0))
      (is (= #{:tables :state} (set (keys (into {} d0)))))
      (is (= {} (:tables d0)))
      (is (instance? top.kzre.krro.core.db.DBState (:state d0)))
      (is (identical? (:state d0) (db/state d0)))
      (is (= {} (:last-ids (db/state d0))))))
  (testing ":state 可传普通 map 恢复，量化到每张表（不存在全局默认起点）"
    (let [d (db/create {:state {:last-ids {:users 100 :posts 0}}})]
      (is (instance? top.kzre.krro.core.db.DBState (db/state d)))
      (is (= {:users 100 :posts 0} (:last-ids (db/state d))))
      (is (= #{} (set (keys (:last-ids (db/state (db/create {})))))))
      ;; :state 也可直接传 DBState 实例，原样保留
      (let [st (db/state (db/create {:state {:last-ids {:users 7}}}))]
        (is (identical? st (db/state (db/create {:state st}))))
        (is (= 7 (get-in (db/state (db/create {:state st})) [:last-ids :users]))))))
  (testing "各表独立起点：create-table 继承 / 显式 :last-id 覆盖"
    (let [ddef (-> (db/create {:state {:last-ids {:users 100}}})
                   (ct {:table :users :spec users-spec})
                   (ct {:table :posts :spec posts-spec :last-id 0}))
          st   (db/state ddef)]
      (is (= 100 (get-in st [:last-ids :users])))
      (is (= 0 (get-in st [:last-ids :posts])))
      (is (nil? (:last-id (get-in ddef [:tables :users]))))  ; TableDef 无状态字段
      (let [r (save* ddef (mk-db {}) :users {:name "a"})]
        (is (nil? (:error r)))
        (is (= [101] (:keys r)))                     ; inc-id-fn(100) = 101
        (is (= 101 (get-in (db/state (:db-def r)) [:last-ids :users])))
        (is (= 0 (get-in (db/state (:db-def r)) [:last-ids :posts]))))))
  (testing "显式 :last-id nil 是合法 id 值，不退化成哨兵"
    (let [ddef (db/create-table (db/create {}) {:table :t :last-id nil})]
      (is (contains? (:last-ids (db/state ddef)) :t))
      (is (nil? (get-in (db/state ddef) [:last-ids :t])))))
  (testing "状态显式演进：连续 save 的 :last-ids 递增，不从 0 重新碰撞"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users {:name "b"})
          r3 (save* (:db-def r2) (:db r2) :users {:name "c"})]
      (is (= [0 1 2] (map (comp :id first :rows) [r1 r2 r3])))
      (is (= [0 1 2] (map #(get-in (db/state (:db-def %)) [:last-ids :users])
                          [r1 r2 r3])))
      ;; 原 DBDef 不被修改：每次演进都返回新值，原 :last-ids 项仍是哨兵
      (is (db/stencil? (get-in (db/state defs) [:last-ids :users])))
      (is (not (identical? defs (:db-def r1))))
      (is (= 0 (get-in (db/state (:db-def r1)) [:last-ids :users])))))
  (testing "DBState 不随 Database 回滚：undo 后继续 save 不撞车"
    (let [r1 (save* defs (mk-db {}) :users {:name "a"})
          r2 (save* (:db-def r1) (:db r1) :users {:name "b"})
          u  (d/db-undo (:db r2))                    ; 只回退 Database
          r3 (save* (:db-def r2) u :users {:name "c"})]
      (is (nil? (:error r3)))
      (is (= [2] (:keys r3)))                      ; 继续从 1 推到 2
      (is (= 2 (get-in (db/state (:db-def r3)) [:last-ids :users])))
      (is (= {0 {:id 0 :name "a"}} (get-in (:data u) [:users])))
      (is (= {0 {:id 0 :name "a"}, 2 {:id 2 :name "c"}}
             (get-in (data-of r3) [:users])))))
  (testing "DBState 不进 (:data db)，也不进 AOF entry"
    (let [r (save* defs (mk-db {}) :users {:name "a"})
          e (:entry r)]
      (is (not (contains? (:data (:db r)) :state)))
      (is (not (contains? (:data (:db r)) :last-ids)))
      (is (not (contains? (:data (:db r)) :tables)))
      (is (nil? (:state e)))
      (is (nil? (:last-ids e)))
      (is (= {} (:metadata e))))))
