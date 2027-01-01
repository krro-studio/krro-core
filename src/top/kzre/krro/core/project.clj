(ns ^:deprecated top.kzre.krro.core.project
  (:require
    [top.kzre.krro.core.resource :as res]))

(defonce ^:deprecated project (atom {}))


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

