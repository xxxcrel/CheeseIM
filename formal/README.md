# CheeseIM 形式化验证

在仓库根目录执行 `./formal/run.sh`。需要 Bash、Java、curl 和 sha256sum。首次运行从 [TLA+ 官方发行版](https://github.com/tlaplus/tlaplus/releases/tag/v1.7.4) 下载 v1.7.4 到 `formal/tools/tla2tools.jar`，离线环境可预置同一文件。每次运行校验 SHA-256。

[入站模型](ingress/README.md) 使用 TLC 广度优先检查，配置为两个 worker、2 GiB 最大堆。脚本先检查两个故障配置的退出码和指定不变量，再检查正常配置。三项均符合预期时退出码为 0。每次运行覆盖 `formal/results/<配置名>.log`，其中保留完整反例和状态统计。

验证范围以各模型的初始条件、动作和公平性假设为界。业务链路变更时同步核对模型动作与源码，真实缺陷的最短复现顺序用于补充实现层回归用例。
