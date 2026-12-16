# krro-core

;; TODO 容灾，如果磁盘文件部分顺坏，要能给出恢复方案
;; Databases 多实例，不如走底层 vfs 分区，路径重映射等等

TODO 重分发配置

* 数据流模块
core.data
core.data.clj 
core.reframe

重分发到 krro.core.data

core.util 分发到 krro.core.util 模块


其他的 分发到 krro.core.app

| 模块                   | 包含内容                                         | 依赖   |
|----------------------|----------------------------------------------|------|
| 工具模块(krro.core.util) | core.util                                    | 无    |
| 数据流(krro.core.data)  | core.data<br/>core.data.clj<br/>core.reframe | 工具模块 |
| 应用抽象(krro.core.app)  | core.spec<br/>core.ui<br/>core 的其他命名空间       | 工具模块 |

krro-aot 主要目标是把 已经捆绑好的jar中的clojure编译成class 文件并打包，不会重新管内部jar的分发
krro 模块全走 krro 开头如上述的 krro.core.app 按主要分层进行分割. 
kotlin 部分以 platform 为分模块，如 krro.platform.app, krro.platform.openapi 等等
重分发的责任给 krro-build. 需要携带 krro-package.edn 文件来声明重分发和依赖.