# 每 tick 只检查"里面是纸"的展示框（避免对全服展示框逐个跑函数）
# 朝上（Facing 1）→ 机场灯；墙面四向（2/3/4/5）→ 信号灯；朝下（0）→ 只认探照灯（吊装）
execute as @e[type=minecraft:item_frame,nbt={Facing:1b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame
execute as @e[type=minecraft:glow_item_frame,nbt={Facing:1b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame
execute as @e[type=minecraft:item_frame,nbt={Facing:0b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_ceiling
execute as @e[type=minecraft:glow_item_frame,nbt={Facing:0b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_ceiling
execute as @e[type=minecraft:item_frame,nbt={Facing:2b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_wall
execute as @e[type=minecraft:glow_item_frame,nbt={Facing:2b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_wall
execute as @e[type=minecraft:item_frame,nbt={Facing:3b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_wall
execute as @e[type=minecraft:glow_item_frame,nbt={Facing:3b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_wall
execute as @e[type=minecraft:item_frame,nbt={Facing:4b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_wall
execute as @e[type=minecraft:glow_item_frame,nbt={Facing:4b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_wall
execute as @e[type=minecraft:item_frame,nbt={Facing:5b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_wall
execute as @e[type=minecraft:glow_item_frame,nbt={Facing:5b,Item:{id:"minecraft:paper"}}] at @s run function airport:convert_frame_wall

# 客户端面板动作：保证所有玩家都能 /trigger，然后轮询（每 tick；分数 0 时不跑）
scoreboard players enable @a airport.ui
execute as @a[scores={airport.ui=1..}] at @s run function airport:ui_apply

# 客户端「灯光参数复制器」粘贴（D65）：绝对朝向 / 绝对电源，独立于 airport.ui，互不覆盖
scoreboard players enable @a airport.dir
execute as @a[scores={airport.dir=1..16}] at @s run function airport:ui_dir_apply
scoreboard players enable @a airport.power
execute as @a[scores={airport.power=1..2}] at @s run function airport:ui_power_apply

# 探照灯张角/射程共享（D61）：分数是"待发布的整数值"，写进交互箱 CustomName 后所有客户端读同一份
scoreboard players enable @a airport.range
scoreboard players enable @a airport.fov
execute as @a[scores={airport.range=10..}] at @s run function airport:ui_beam_apply

# 探照灯光束亮度共享（D63）：独立通道，只发布亮度百分比
scoreboard players enable @a airport.beamlight
execute as @a[scores={airport.beamlight=10..}] at @s run function airport:ui_beam_light_apply


# PAPI 每 5 tick 更新一次
scoreboard players add #pt airport.papi 1
execute if score #pt airport.papi matches 5.. run function airport:papi_tick
# 跑道警戒灯交替闪：同一 5 tick 节拍；场上没有警戒灯就直接跳过（标签+limit=1 预过滤）
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_guard_a,limit=1] run function airport:guard_blink
# 障碍灯慢闪：同样 5 tick 节拍，场上没有障碍灯就跳过
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_light_obstruction,tag=airport_lens,limit=1] run function airport:obstruction_blink
# 信号灯共用时钟：每 5 tick 推进 #vs（机动车 + 行人共用，20s 一周期）
execute if score #pt airport.papi matches 5.. run function airport:signal_clock
# 机动车信号灯两轴交替：同样 5 tick 节拍，场上没有信号灯灯罩就跳过
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_sig_lens,limit=1] run function airport:vehicle_signal_cycle
# 人行横道信号灯：同样 5 tick 节拍，场上没有行人灯灯罩就跳过
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_ped_lens,limit=1] run function airport:pedestrian_signal_cycle
# 黄闪警示灯：同样 5 tick 节拍（1s 周期），场上没有黄闪灯就跳过
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_warn_lens,limit=1] run function airport:warning_blink
# A型区段信号机：同样 5 tick 节拍，场上没有 A型区段信号机就跳过（矿车占用自动闭塞）
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_block_house,limit=1] run function airport:block_signal_update
# B型区段信号机：同样 5 tick 节拍（本区段红 / 预告区段黄），场上没有就跳过
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_entry_house,limit=1] run function airport:entry_signal_update
# 道口信号灯：先检测左右有没有车，再按节拍交替闪（场上没有道口灯就跳过）
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_cross_house,limit=1] run function airport:crossing_update
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_cross_lens,limit=1] run function airport:crossing_blink
# 探照灯红石灯传感器：每 5 tick 同步（只扫探照灯灯罩；场上没有就跳过）
execute if score #pt airport.papi matches 5.. if entity @e[type=minecraft:block_display,tag=airport_search_head,limit=1] run function airport:search_redstone_update
# 探照灯光束已改为客户端渲染（client/ mcoo_lights），数据包不再撒粒子；
# 没装客户端模组的玩家只看到灯体，不再有短粒子兜底（D45）。
execute if score #pt airport.papi matches 5.. run scoreboard players set #pt airport.papi 0
