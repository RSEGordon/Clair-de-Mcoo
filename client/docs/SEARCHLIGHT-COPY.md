# SEARCHLIGHT-COPY.md — 「灯光参数复制器」契约（D65）

> 适用：数据包 **26.32.0+** + 客户端模组 **26.12.22+**。功能只做在客户端模组里；
> 没装模组的玩家完全不受影响，数据包不因本功能增加任何必需依赖。
> 实现：`client/.../client/SearchlightCopyTool.java` + `mixin/SearchlightCopyMixin.java`；
> 服务端动作：`ui_dir_apply` / `ui_power_apply` / `search_power_on_at` / `search_power_off_at` /
> `search_set_dir_N_lens`（N = 0..15，由 `tools/gen_searchlight.py` 生成）。

## 1. 工具与手势

- 工具 = **紫水晶碎片（`minecraft:amethyst_shard`）**，铁砧改名为 **「灯光参数复制器」**。
- 判定 = 物品类型 + `minecraft:custom_name` 文本精确等于该名字（主手优先、副手其次；
  兼容文本组件与字符串形式的 JSON 两种存法，命令/存档给的名字也能用）。
- 左键手势（`MultiPlayerGameMode.attack(Player, Entity)` HEAD）：

| 手势 | 行为 |
| :--- | :--- |
| 拿工具 + 潜行 + 左键灯 | **复制**整灯参数到内存剪贴板，动作条显示“已复制 …” |
| 拿工具 + 普通左键灯 | **粘贴**剪贴板到该灯，动作条显示“已粘贴 …” / “已粘贴（数值相同）” |
| 拿工具 + 左键，剪贴板为空 | 动作条“剪贴板为空：潜行 + 左键复制一盏光束灯”，不发命令 |
| 拿工具 + 左键非灯实体 | 不取消、不处理，放行原版攻击 |
| 不带工具 / 点非灯 | 完全放行，正常挖掘/攻击不受影响 |

潜行判定用三条件（`isShiftKeyDown() || isCrouching() || pose == CROUCHING`），Toggle Sneak 也算。
命中灯 = 命中 `Interaction`（0.5×0.25 底座箱等）或 `Display`，再用 `blockPosition` 反查同格灯罩；
瞄准底座、灯鼓、后盖、灯罩都算“这盏灯”。命中后取消攻击包，服务端收不到 `ServerboundAttackPacket`。

**按住左键只处理一次**：`attack` 在按住时会每 tick 调用；客户端维护“本次按下已处理”标记，
`Minecraft#tick` TAIL 检测攻击键松开后重置。实测按住 2 秒只复制一次，松开再按可再次触发。

## 2. 复制/粘贴的字段

| 字段 | 来源（读客户端同步数据） | 粘贴触发 | 服务端落地 |
| :--- | :--- | :--- | :--- |
| 张角 | `BeamConfigStore` 的 `mcoo_beam` 总线（默认 45°） | `airport.fov` | `ui_beam_apply` → `mcoo_beam` |
| 射程 | 同上（默认 100 格，10..200） | `airport.range` | 同上（**必须后发**） |
| 亮度 | `mcoo_beam_light` 总线（默认 100%，10..150） | `airport.beamlight` | `ui_beam_light_apply` |
| 绝对朝向 | 灯罩 `left_rotation` → 水平方向角 → 0..15 档 | `airport.dir`（1..16） | `ui_dir_apply` → `search_set_dir_N_lens` |
| 俯仰 | 灯罩方向的世界俯仰角 → 7 档（0=−45° … 6=+45°） | `airport.ui`（10..16） | 既有 `ui_set_tilt_*` |
| 开关 | 灯罩 `brightness` override（15=开 / 2=关） | `airport.power`（1/2） | `ui_power_apply` → `search_power_on/off_at` |

- **绝对朝向**：`airport_dir_i` 对应 yaw `i × 22.5°`（0=南）；客户端用
  `yaw = atan2(−dx, dz)` 反算并四舍五入到 16 档。吊装灯的方向向量同样是世界方向，
  所以同一套档位在地面/吊装通用。
- **俯仰**：地面/吊装的同一个 `airport_ptilt_*` 标签世界俯仰角一致（D54），客户端按几何角度
  反算档位，粘贴到另一种安装方式也正确。
- **开关**：只复制“开/关”这个可见状态；**红石锁定状态复制不了**。粘贴时若目标被红石灯强锁，
  服务端 `search_power_on_at/off_at` 会拒绝手动改（红石优先），客户端仍显示“已粘贴”，
  这是已知且可接受的限制。
- **粘贴语义 = 覆盖全部字段**，但只对与目标当前值不同的字段发 trigger：
  同值粘贴 0 条；只差开关 1 条；典型整灯粘贴 6 条（dir/tilt/power/fov/range/beamlight）。
- **顺序**：先 fov 后 range（D61 的跨 tick 坑）；dir/tilt/power 是独立 objective，
  同一 tick 内全部发送也不会互相覆盖，服务端按 `tick` 的轮询顺序各自消费。

## 3. 服务端动作（数据包契约）

`load.mcfunction` 新增：

```mcfunction
scoreboard objectives add airport.dir trigger    # 1..16 = 朝向档 0..15 + 1
scoreboard objectives add airport.power trigger  # 1=开 / 2=关
```

`tick.mcfunction` 每 tick enable + 轮询，处理完把分数清零：

```mcfunction
scoreboard players enable @a airport.dir
execute as @a[scores={airport.dir=1..16}] at @s run function airport:ui_dir_apply
scoreboard players enable @a airport.power
execute as @a[scores={airport.power=1..2}] at @s run function airport:ui_power_apply
```

- `ui_dir_apply`：4.5 格内最近的 `airport_lamp` 交互箱 → 1.2 格内灯罩 → 对应
  `search_set_dir_<N>_lens`；后者把当前 `ptilt` 复制成 target、写 `airport_target_dN`，
  再走 `search_apply_pose` 统一落变换并换标签（**不碰开关/总线**）。
- `ui_power_apply`：同样定位灯罩 → `search_power_on_at` / `search_power_off_at`；
  两个函数各自做红石锁检查，设置/删除 `airport_search_off` 并把 `brightness` 写成 15 / 2。
- `search_toggle_at`（右键开关）改为复用上述两个绝对电源函数，行为与 D60 一致；
  旧的红石锁检查不再重复两套。

## 4. 剪贴板

- **只存内存**（`SearchlightCopyTool.clipboard`），一次一份、覆盖式；重启客户端丢失。
- 内容为六元组：`dir, tilt, on, range, angle, brightness`；复制时用
  `BeamConfigStore.refreshAt` 即时读该格两条总线，再把 `SearchlightCone.extract(lens)` 的
  方向/开关一起快照。
- 不写 `config/`，不跨存档/跨服务器保留；换维度/换服后旧剪贴板不会自动套到新灯上
  （坐标不参与匹配，粘贴只认当前左键的灯）。

## 5. 反馈与限制

- 反馈只用动作条（`Hud#setOverlayMessage`），不刷聊天；复制/粘贴成功各一条，空剪贴板/目标异常有提示。
- 每次粘贴会有 2–6 条 `/trigger` 反馈进聊天（原版行为，见 `docs/NEW-SESSION.md` §2 任务 2 的噪声问题），当前接受。
- 服务端按“玩家 4.5 格内最近底座箱”定位：左键时玩家本来就在灯旁；若在粘贴瞬间被传送/走远，
  可能落到另一盏灯（与右键面板同一限制）。
- 只读客户端拿得到的数据：实体 `Tags`、计分板、storage 读不到，所以红石锁/`airport_search_*`
  内部标签不参与复制。
- 没装 HiOre 也能用本工具（不依赖面板）；本工具也不要求服务端装模组。

## 6. 验收

实机见 `docs/evidence/2026-12-11-searchlight-copy-paste.md`：

1. A 灯调成 60°/180 格/40%/135°/−30°/关，潜行左键复制 → 左键 B/C/吊装灯，三盏全部一致；
2. 同值再粘贴 0 条 trigger；只差电源时 1 条；
3. 空剪贴板提示、不带工具放行、按住左键 2 秒只复制一次；
4. C 灯在未粘贴前保持默认，粘贴后与 A 一致；
5. 服务端 `data get` 验证 `airport_dir_6` / `airport_ptilt_m30` / `airport_search_off` /
   `mcoo_beam 180 60` / `mcoo_beam_light 40`。
