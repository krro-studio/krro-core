(ns ^:deprecated top.kzre.krro.core.resource
  "统一的编解码系统，上下文驱动的编码，纯数据驱动的解码。
   编码器根据 ctx (keyword) 决定序列化策略（如 :memory/:project-save/:vcs）。
   解码器无需上下文，代理 map 自带足够的类型和数据信息。
   注册的编解码器签名为：
     encoder: (fn [obj ctx] -> proxy-map)
     decoder: (fn [proxy-map] -> obj)
   pred 可以是函数或 Class，若为 Class 则自动优化为 instance? 检查并建立快速索引。
   "
  (:import (clojure.lang IDeref IPersistentMap IRecord)
           (java.net URI)
           (java.util Date UUID)
           (top.kzre.krro.core ResourceDelay)))

;; ── 工具：区分普通 Map 和 DefRecord ────────────────
(defn primitive-map?
  "判断是否为普通不可变 map（非 defrecord）。"
  [x]
  (and (map? x)
       (not (instance? IRecord x))
       (instance? IPersistentMap x)))

;; ── 编解码注册表 ──────────────────────────────────
(defonce ^:private codec-registry (atom {}))
(defonce ^:private class->type-atom (atom {}))   ;; Class → type-kw 快速索引

(defn reg-resource
  "注册一个编解码器对。resource-type 为 ::resource-type 的值。
   pred-or-clz:   可以是函数 (fn [obj] -> boolean?) 或 Class（自动转为 instance? 检查）
   encoder: (fn [obj ctx] -> proxy-map)
   decoder: (fn [proxy-map] -> obj)"
  [resource-type pred-or-clz encoder decoder]
  {:pre [(keyword? resource-type)
         (or (ifn? pred-or-clz) (class? pred-or-clz))   ;; 允许 Class 类型
         (ifn? encoder)
         (ifn? decoder)]}
  (let [;; 若 pred-or-clz 是 Class，生成等效的 instance? 函数
        pred-fn (if (class? pred-or-clz)
                  (fn [obj] (instance? pred-or-clz obj))
                  pred-or-clz)
        ;; 自动包装旧式单参数编码器
        wrap-encoder (fn [f]
                       (if (and f (= (count (first (:arglists (meta f)))) 1))
                         (fn [obj _ctx] (f obj))
                         f))]
    (swap! codec-registry assoc resource-type
           {:encoder (wrap-encoder encoder)
            :decoder decoder
            :pred pred-fn})
    ;; 若 pred-or-clz 是 Class，则建立 Class → resource-type 的快速索引
    (when (class? pred-or-clz)
      (swap! class->type-atom assoc pred-or-clz resource-type))))

(def ^:deprecated register-codec! reg-resource)
(defn- get-resource-type [encoded]
  (get encoded ::resource-type))

(defn- resource-type? [encoded resource-type]
  (= (::resource-type encoded) resource-type))

(defn encoded? [m]
  (and (primitive-map? m)
       (get-resource-type m)))

;; ── 内部查找编码器（利用 Class 快速索引） ────────────────────────────────
(defn- try-encode-object
  "为给定对象自动查找第一个可成功编码的注册编码器，传递上下文 ctx。
   优先通过对象 class 快速查找编码器；若快速路径未成功，则遍历所有 pred 函数作为回退。"
  [obj ctx]
  (or
    (let [class-type-kw @class->type-atom]
      (when-let [resource-type (get class-type-kw (class obj))]
        (when-let [{:keys [encoder]} (get @codec-registry resource-type)]
          (let [encoded (encoder obj ctx)]
            (if (primitive-map? encoded)
              (assoc encoded ::resource-type resource-type)
              (throw (ex-info "encoded resource must be a primitive map!" {:resource-type  resource-type})))))))
    (let [entries @codec-registry]
      (some (fn [[type-kw {:keys [pred encoder]}]]
              (when (pred obj)
                (let [encoded (encoder obj ctx)]
                  (when (and (primitive-map? encoded) (resource-type? encoded type-kw))
                    encoded))))
            entries))))


(defn encode
  "自顶向下递归编码。未注册编码器的非标量对象将立即抛出异常。
   ctx 为上下文 keyword，默认 :memory。"
  ([data] (encode data :memory))
  ([data ctx]
   (cond
     (primitive-map? data) (into {} (map (fn [[k v]] [k (encode v ctx)]) data))
     (vector? data) (mapv #(encode % ctx) data)
     (seq? data)    (map #(encode % ctx) data)
     (set? data)    (into #{} (map #(encode % ctx) data))

     ;; EDN 原生标量：直接通过
     (or (nil? data)
         (boolean? data)
         (number? data)
         (string? data)
         (keyword? data)
         (symbol? data)
         (char? data)
         (instance? Date data)
         (instance? UUID data)
         (instance? URI data))
     data

     ;; 其他 Java 对象：尝试编码
     :else
     (if-let [encoded (try-encode-object data ctx)]
       (encode encoded ctx)   ;; 递归编码代理 map
       (throw (ex-info (str "No encoder found for object: " (pr-str data)
                           "\n all codec"  (pr-str @class->type-atom))
                       {:object data
                        :type   (type data)}))))))

;; ── 解码（自底向上惰性，无需上下文） ──────────────────────────
(defn- decode*
  "对已处理子节点的代理 map 执行实际解码，支持递归解码。无需上下文。"
  ([encoded] (decode* encoded 5))
  ([encoded depth]
   (if (pos? depth)
     (if-let [type-kw (get-resource-type encoded)]
       (if-let [{:keys [decoder]} (get @codec-registry type-kw)]
         (let [result (decoder encoded)]
           (if (encoded? result)
             (decode* result (dec depth))
             result))
         encoded)
       encoded)
     encoded)))

(defn- shallow-realize
  "递归强制所有嵌套集合中的 delay，返回完全具体化的版本。"
  [x]
  (cond
    (instance? IDeref x) (shallow-realize @x)
    (map? x) (into {} (map (fn [[k v]] [k (shallow-realize v)]) x))
    (vector? x) (mapv shallow-realize x)
    (seq? x) (doall (map shallow-realize x))
    (set? x) (into #{} (map shallow-realize x))
    :else x))


(defmacro ^:private decode-delay
  [& body]
  (list 'new 'top.kzre.krro.core.ResourceDelay (list* `^{:once true} fn* [] body)))

(defn- resource-delay? [m]
  (instance? ResourceDelay m))

(defn- lazy-decode
  "自底向上惰性解码，返回的结构中代理 map 被 delay 替换。无需上下文。"
  [m]
  (cond
    (primitive-map? m)
    (let [processed (into {} (map (fn [[k v]] [k (lazy-decode v)]) m))]
      (if (encoded? m)
        (decode-delay (decode* (shallow-realize processed)))
        processed))

    (vector? m) (mapv lazy-decode m)
    (seq? m)    (map lazy-decode m)
    (set? m)    (into #{} (map lazy-decode m))
    :else       m))

(defn decode
  "对数据创建自底向上惰性解码包装。无上下文，纯数据驱动。"
  [data]
  (lazy-decode data))

;; ── 强制求值, ──────────────────────────────────────
(defn- realize
  "递归强制所有 delay，返回完全具体化的数据。"
  [x]
  (cond
    (resource-delay? x) (realize @x)
    (primitive-map? x) (into {} (map (fn [[k v]] [k (realize v)]) x))
    (vector? x) (mapv realize x)
    (seq? x) (map realize x)
    (set? x) (into #{} (map realize x))
    :else x))


(defn activate-resource!
  "将项目原子中指定路径的代理数据具体化为可用对象。立即激活。"
  [project-atom paths]
  (let [encoded (get-in @project-atom paths)]
    (when (some? encoded)
      (let [realized (-> encoded decode realize)]
        (swap! project-atom assoc-in paths realized)
        realized))))

(defn get-resource!
  "获取直接编码资源。
  和 activate-resource! 区别是， activate-resource! 总是递归激活，即便获取的是已经激活的编码对象。
  当你确认资源总是整体被编码，就使用这个方法，如果你获取的是粗粒度的资源组，使用activate-resource! 以
  确保内部资源都被激活。"
  [project-atom path]
  (when-let [val (get-in @project-atom path)]
    (if (encoded? val)
      (activate-resource! project-atom path)
      val)
    ))

(defn deactivate-resource!
  "将项目原子中指定路径的活跃对象编码为代理 map。
   编码时可指定上下文 ctx，默认为 :project-save，用于控制持久化策略。"
  ([project-atom path] (deactivate-resource! project-atom path :project-save))
  ([project-atom path ctx]
   (let [val (get-in @project-atom path)]
     (when (some? val)
       (let [encoded (encode val ctx)]
         (swap! project-atom assoc-in path encoded)
         encoded)))))

