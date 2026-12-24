# 更新日志

## 1.0.0

- 首个版本（Minecraft 26.3 / Fabric）。
- 只有主动打开过某个容器的玩家，才会收到之后的内容变化推送。
- 服务端通过 `ServerPlayer.openMenu` 记录订阅，通过 `BlockEntity.setChanged` 标记变化并比对快照。
- 客户端通过自定义负载接收快照，并写入 ChestTracker 的 Memory Bank。
- 支持双箱、箱子/陷阱箱、木桶、潜影盒、漏斗、熔炉、酿造台、投掷器/发射器等方块实体容器。
- 会话级订阅：重登/重启后需重新打开容器。
