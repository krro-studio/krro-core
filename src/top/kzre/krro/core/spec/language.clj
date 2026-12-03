(ns top.kzre.krro.core.spec.language
  (:require
    [clojure.spec.alpha :as s]))

(s/def ::language
  #{
    :zh-Hans  ;; 汉语(简体)
    :zh-Hant  ;; 汉语(繁体)
    :en       ;; 英语(默认US标准)
    :ja       ;; 日语
    :ko       ;; 韩语
    :vi       ;; 越南语
    :th       ;; 泰语
    :id       ;; 印度尼西亚语
    :ms       ;; 马来语
    :fil      ;; 菲律宾语
    :hi       ;; 印地语
    :ur       ;; 乌尔都语
    :ar       ;; 阿拉伯语
    :fa       ;; 波斯语
    :tr       ;; 土耳其语
    :ru       ;; 俄语
    :fr       ;; 法语
    :de       ;; 德语
    :es       ;; 西班牙语
    :pt       ;; 葡萄牙语
    :it       ;; 意大利语
    })