(ns ^:deprecated top.kzre.krro.core.project
  "全局项目数据管理。运行时项目数据是普通的不可变 EDN map，存储在 atom 中。

  放弃可持久化的项目原子，接受运行时和写入磁盘时候结构不一致。
  持久化项目数据是两部分。
  edn 头部，和字节尾部。
  加载项目时候字节尾部会读取为响应式刷新的懒资源代理。"
  (:require
    [top.kzre.krro.core.resource :as res]))

(defonce project (atom {}))


;; ── 资源便捷操作 ──────────────────────────────────
(defn activate-resource!
  [ks]
  (res/activate-resource! project ks))

(defn deactivate-resource!
  [ks]
  (res/deactivate-resource! project ks))

(defn get-in-project!
  [path]
  (res/get-resource! project path))


(defn init-project! [] (reset! project {}))



(defonce ^:private protected-keys (atom #{}))

(defn register-protected-key! [kw]
  (swap! protected-keys conj kw))

(defn user-data
  "返回项目的用户数据部分，剔除所有受保护的键。没经过解码，仅处理保护键行为."
  ([]
   (reduce dissoc @project @protected-keys))
  ([project]
   (if (map? project)
     (reduce dissoc project @protected-keys)
     (reduce dissoc @project @protected-keys))))

(defn protected-data []
  (select-keys @project @protected-keys))

