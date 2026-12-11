(ns top.kzre.krro.core.variable
  (:require [top.kzre.krro.core.util.heartbeat-flag :as hb]))

;; 全局 DEBUG 模式,线程独立
(def ^:dynamic *debug* true)

;; 全局命令禁用
(defonce ^:deprecated command-disabled (hb/heartbeat-flag))
;; 全局 i18n
(def language (atom :zh-Hans))

(defn get-language [] @language)

(def ^:private version (atom nil))

(defn set-version!
  "设置应用版本字符串. 一般为 语义版本，
  也可以是 应用分支-语义版本，总之能区分应用的不同构建.
  如 pro-0.1.0."
  [v]
  (reset! version v))

(defn get-version []
  @version)