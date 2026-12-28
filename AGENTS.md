# 仓库协作约定

- 本仓负责 Minecraft Java 版 26.2 的铺路：饮马驿站之间的官道，原版村庄、柴家村和江湖据点之间的小路，以及路上的路亭、路标和过水（踏石、桥、码头）。
- 只读别的仓：聚落位置照原版结构放置规则推算（调 Wild-Houses 的 `WildStructure.check`/`describe`），江湖据点读 Story 的只读门面 `dev.kizuna.meridian.story.api.JianghuSites`。不改 Wild-Houses、Story 的选址或放置代码。
- 性能是硬约束：规划不建、不载入区块（地形用生成器噪声取样），规划和寻路只在后台线程；铺设跟着区块生成的装饰阶段走，只写本区块；已生成的区块在主线程补铺，每刻不超过 2 毫秒，只铺玩家附近已载入的区块；桥整座走补铺，桥位区块没齐、或有玩家方块就不放。改动后要重量性能，数字写进交付。
- 不在 `CHUNK_LOAD` 回调里改方块（会卡死区块系统），只登记。
- Meridian 各附属按完整装配运行；不得添加缺少必需附属时的替代路径、降级或可选依赖判断。
- 简体中文沟通、文档与函数内意图注释；公开标识符用英文。
- 文档唯一编辑源为 `docs/wiki/`，README 仅作入口。
- 未获授权不提交、推送或远端建仓。许可为 PolyForm Noncommercial 1.0.0。

## 构建和测试

构建、测试一律走工作区的 `kz`（`~/Code/Kizuna-remote-session/scripts/kz`），不直接运行 `./gradlew`。

- 单测、构建和服务端 GameTest：`kz test ~/Code/<本仓的 worktree>`
- 客户端实拍和量性能：`kz client ~/Code/<本仓的 worktree> roads`，参数见 `docs/wiki/Performance.md`
