# 客户端「灯光参数复制器」粘贴电源（D65）：执行者 = 玩家，airport.power = 1 开 / 2 关
# 和 ui_set_tilt_* 同一套定位：4.5 格内最近的底座交互箱 → 1.2 格内的灯罩。
# 红石优先级由 search_power_*_at 负责：红石灯亮时手动改会被拒绝，客户端仍显示“已粘贴”。
execute if score @s airport.power matches 1 at @e[type=minecraft:interaction,tag=airport_lamp,sort=nearest,limit=1,distance=..4.5] as @e[type=minecraft:block_display,tag=airport_search_head,sort=nearest,limit=1,distance=..1.2] at @s run function airport:search_power_on_at
execute if score @s airport.power matches 2 at @e[type=minecraft:interaction,tag=airport_lamp,sort=nearest,limit=1,distance=..4.5] as @e[type=minecraft:block_display,tag=airport_search_head,sort=nearest,limit=1,distance=..1.2] at @s run function airport:search_power_off_at
scoreboard players set @s airport.power 0
