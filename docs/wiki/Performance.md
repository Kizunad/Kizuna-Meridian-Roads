# 性能实测

客户端测试 `RoadsClientTest`（`kz client <worktree> roads`），系统属性用 `-Proads.xxx=` 传：

| 属性 | 意思 |
|---|---|
| `roads.disabled=true` | 整套不开，量对照 |
| `roads.area=cx,cz` | 生成窗口（32×32 区块）西北角 |
| `roads.flight=x,z;x,z;…` | 跑图航线 |
| `roads.round=名字` | 这一轮的名字 |
| `roads.round=bridge` | 只跑架桥实拍：沿官道逐座拍侧面、桥头和俯看，一条路上放好的不到三种就换下一条，报告写放好几座和补铺耗时 |
| `roads.seed=` | 种子，默认 20261203 |

报告写在运行目录 `roads-client-<轮>.txt`。数字见交付记录。
