(ns top.kzre.krro.core.log
  "日志宏")

(def ^:dynamic *log-enabled* false)
(def ^:dynamic *log-level* :info)

(defn- level-number [level]
  (case  level
    :trace 5
    :debug 4
    :info 3
    :warn 2
    :error 1))

(defn- coerce
  "把参数转成可安全拼接的字符串。
   非字符串用 pr-str + try/catch——防循环引用 / 栈溢出。
   宏内部使用——不作为公共 API。"
  [x]
  (if (string? x)
    x
    (try
      (pr-str x)
      (catch Throwable _
        (str "#<unprintable:" (.getName (class x)) ">")))))

(defmacro log [level params]
  (binding [*out* *err*]
        (print (coerce params))))

(defmacro log-leveled [level params]
  (when (and *log-enabled*
             (>= (level-number level) (level-number *log-level*)))
    `(log ~level ~params)))


(defmacro trace [& opts] `(log-leveled :info ~opts))
(defmacro debug [& opts] `(log-leveled :debug ~opts))
(defmacro info [& opts] `(log-leveled :info ~opts))
(defmacro warn [& opts] `(log-leveled :warn ~opts))
(defmacro error [& opts] `(log-leveled :info ~opts))