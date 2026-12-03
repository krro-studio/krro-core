(ns top.kzre.krro.core.variable
  (:require [top.kzre.krro.core.util.heartbeat-flag :as hb]))

;; 全局 DEBUG 模式,线程独立
(def ^:dynamic *debug* true)

;; 全局命令禁用
(defonce ^:deprecated command-disabled (hb/heartbeat-flag))
;; 全局 i18n
(def language (atom :zh-Hans))
