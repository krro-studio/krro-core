(ns top.kzre.krro.core.context
  "参数化上下文")

(defprotocol IContext
  (params-atom [this] "获取参数原子，方便监听.")
  (params [this] "返回当前的参数快照map")
  (param [this key] "获取 Frame 的自定义参数，可提供默认值")
  (set-param! [this key value] "设置参数")
  (remove-param! [this key] "移除参数"))


(defn ensure-param!
  "获取 frame 参数 key 的值。若不存在，则原子地调用 init 生成默认值并设置。
   init 仅会在首次缺失时执行一次（通过 locking 保证）。
   适用于启动时初始化 frame 局部状态。"
  [frame key init]
  (let [pa (params-atom frame)]
    (locking pa
      (let [val @pa]
        (if (contains? val key)
          (get val key)
          (let [new-val (if (fn? init) (init) init)]
            (swap! pa assoc key new-val)
            new-val))))))