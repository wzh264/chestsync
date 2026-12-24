# Chest Sync（箱子内容同步）

面向 **Minecraft 26.3 / Fabric** 的“只向打开过容器的玩家推送内容变化”模组。同一个 jar 同时装到服务端和客户端；客户端收到更新后通过反射写入 **ChestTracker（26.3 移植版）** 的记忆库。

- 只有**真正打开过某个容器**的玩家，才会在之后收到这个容器的内容变化推送。
- 没有打开过的玩家不会收到任何内容，即使他在同一区块、同服、同队。
- 服务端自己判断变化，不信任客户端请求；客户端没有“订阅任意箱子”的接口。
- 支持箱子、陷阱箱、木桶、潜影盒、漏斗、熔炉类、酿造台、发射器、投掷器、合成器等以方块实体保存物品的容器。
- 双箱会解析为两个方块位置，合并成一格记录，推送时一起发送。

## 环境要求

| 项目 | 版本 |
| --- | --- |
| Minecraft | 26.3 |
| Fabric Loader | 0.20.1 或更高 |
| Fabric API | 0.170.0+26.3 或兼容版本 |
| Java | 25 |
| ChestTracker（仅客户端） | 26.3 移植版，例如 2.8.4+26.3 |

## 安装

把 `release/chestsync-1.0.1-mc26.3.jar` 放入：

- 服务端的 `mods/`；
- 需要自动更新 ChestTracker 缓存的客户端 `mods/`（同时安装 ChestTracker）。

客户端未安装 ChestTracker 时本模组不会报错，只是不会把更新写入 ChestTracker。客户端未安装本模组时，服务端不会向该玩家推送（`canSend` 为 false），也不影响正常游戏。

## 使用

1. 玩家正常打开一次箱子/容器（会看到原版界面）。
2. 关闭界面后，ChestTracker 会记录一次记忆；服务端同时记下“该玩家打开过这个容器”，并把这条订阅写入世界数据文件。
3. 之后其他玩家、漏斗、发射器等修改该容器时，服务端比较内容快照，只向该玩家发送变化后的快照，客户端直接更新 ChestTracker 记忆。
4. 玩家再次打开该容器时，会重新发送一次当前快照用于校准。

首次安装本模组后，需要自己打开一次容器来建立订阅。建立之后，客户端或服务器重启都不需要再重新打开：玩家登录时，服务端会按持久化的订阅重新发送当前内容，即使玩家离线期间容器内容已经变化。

方块被破坏、替换或双箱拆分后，订阅会在玩家上线校验时失效，需要重新打开新容器。

## 持久化数据

订阅信息写入世界目录：

- 专用服务器：`world/chestsync/subscriptions.json`
- 单人游戏：`saves/<世界名>/chestsync/subscriptions.json`

文件按玩家 UUID 保存每个已打开容器的维度、根坐标、全部位置、容器方块 ID。玩家重登或服务器重启后，服务端读取该文件，并在玩家登录时重新发送其已订阅容器的当前内容。如果容器所在区块尚未加载，服务端会等到区块加载后的周期校验再发送；在此之前客户端仍显示旧缓存。

订阅不会自动过期。长期不上线的玩家条目会一直保留，直到该玩家重新上线触发校验，或手动删除该文件。

## 行为与边界

- **末影箱**：不处理。它的内容按玩家分别保存，不在方块实体里，菜单槽位指向的是玩家自己的末影箱物品栏。
- **实体容器**：不处理。箱子矿车、马/羊驼/鹦鹉螺/木船箱子等使用实体容器，不是方块实体。
- **非物品容器**：工作台、附魔台、铁砧、切石机、织布机等菜单里没有方块实体容器槽位，会被自动忽略。
- **双箱**：以两个方块位置中 `BlockPos.asLong()` 最小的位置为根，与 ChestTracker 使用的 `ConnectedBlocksGrabber` 排序一致。
- **自定义名称**：客户端更新时会保留 ChestTracker 原来保存的名称；第一次建立记忆时没有旧名称，要等玩家关闭界面后 ChestTracker 才会补上名称。
- **区块未加载**：容器所在区块没有被任何玩家加载时，服务端读不到内容，也就无法立即推送；等区块加载后，周期校验会补发最新快照。
- **同位置替换**：如果服务器停机期间原容器被拆掉并在同一位置放了**同类型**容器，服务端无法区分新旧容器，可能继续沿用旧订阅；换成其他类型方块时，玩家上线校验会移除订阅。
- **记忆键**：使用维度的 `Identifier`（`minecraft:overworld`、`minecraft:the_nether`、`minecraft:the_end`），即 ChestTracker 默认 provider 的键。若使用自定义 provider，需要调整 `ChestTrackerBridge` 中的 key。
- **服务器方配置**：没有配置文件；订阅只在玩家打开容器时产生，没有命令或网络包可以让客户端主动订阅某个坐标。需要清空全部订阅时，删除世界目录下的 `chestsync/subscriptions.json` 并重启服务器即可。
- **隐私提示**：玩家一旦打开过容器，之后容器里的变化也会持续同步给他（即使他后来离开该区域）。这是“已打开玩家才推送”的直接结果，服务器管理员应自行评估是否适合允许这类信息。

## 实现概览

- `ServerPlayerMixin`：注入 `ServerPlayer.openMenu(MenuProvider)` 返回处，容器界面打开成功后调用 `SubscriptionManager.onMenuOpened`。
- `BlockEntityMixin`：注入 `BlockEntity.setChanged()`，把已订阅容器的位置标记为 dirty。
- `CompoundContainerAccessor`：读取双箱的 `CompoundContainer.container1/container2`。
- `SubscriptionManager`：维护 `(维度, 根坐标) -> 玩家集合`、`(维度, 位置) -> 根坐标` 的反向索引，保存上次发送的快照，在服务端 tick 末尾比较并推送；每 20 tick 兜底校验一次（处理不调用 `setChanged` 的模组容器以及被破坏的容器）。订阅通过世界目录下 `chestsync/subscriptions.json` 持久化，玩家登录事件会为每个已订阅容器安排一次重新同步。
- `ContainerSyncPayload`：自定义 S2C 负载，字段为 `维度, 根坐标, 所有位置, 容器方块 ID, 物品列表, removed`。物品列表使用 `ItemStack.OPTIONAL_LIST_STREAM_CODEC`，保留完整数据组件。
- 客户端 `ChestTrackerBridge`：用反射调用 ChestTracker 的 `MemoryBankAccess` / `MemoryBank` / `MemoryBuilder` API，避免编译期硬依赖 ChestTracker 及其嵌套库。

## 构建

在正常网络环境下：

```powershell
.\gradlew.bat build
```

产物：`build/libs/chestsync-1.0.1.jar`。

仓库的 `release/` 目录已经放了针对 MC 26.3 构建好的 `chestsync-1.0.1-mc26.3.jar`。本版本已用 Minecraft 26.3 + Fabric API 0.170.0+26.3 的类路径编译通过，核对了所有 Mixin 目标签名，并在一个最小 Fabric 26.3 服务端上启动验证过：`chestsync` 正常加载、Mixin 正常应用、持久化订阅文件能够加载并在停止服务器时重新保存。由于当前开发环境无法启动真实客户端，联机界面与 ChestTracker 写入效果仍建议在测试服里验证一次。

## 许可

MIT，见 [LICENSE](LICENSE)。
