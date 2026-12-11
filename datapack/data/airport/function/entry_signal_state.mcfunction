# B型区段信号机：单盏状态判定（执行位置 = 外壳的方块角）
# #es: 0 = 绿，1 = 红，2 = 黄
# 优先级：
#   1) 紧贴的探测铁轨（灯周围一格内，含斜下/正下方 2 格）：
#      （压轨红 → 前 3s 红、后 3s 黄 → 绿；倒计时期间再压轨重新计时）
#      期间再有车压上 → 重新计时；归零 → 绿。探测模式下没有预告黄。
#   2) 附近没有探测铁轨 → 回退矿车扫描（本区段 0..48 红 / 预告段 48..96 黄）。
scoreboard players set #es airport.block 0
scoreboard players set #rs airport.block 0

# --- 1) 紧贴的探测铁轨：先看有没有车（powered=true） ---
execute if block ~ ~-1 ~ minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~ ~-2 ~ minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~1 ~ ~ minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~-1 ~ ~ minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~ ~ ~1 minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~ ~ ~-1 minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~1 ~-1 ~ minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~-1 ~-1 ~ minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~ ~-1 ~1 minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2
execute if block ~ ~-1 ~-1 minecraft:detector_rail[powered=true] run scoreboard players set #rs airport.block 2

# --- 1b) 探测铁轨存在但没车 → #rs=1（进入倒计时分支） ---
execute if score #rs airport.block matches 0 if block ~ ~-1 ~ minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~ ~-2 ~ minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~1 ~ ~ minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~-1 ~ ~ minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~ ~ ~1 minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~ ~ ~-1 minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~1 ~-1 ~ minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~-1 ~-1 ~ minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~ ~-1 ~1 minecraft:detector_rail run scoreboard players set #rs airport.block 1
execute if score #rs airport.block matches 0 if block ~ ~-1 ~-1 minecraft:detector_rail run scoreboard players set #rs airport.block 1

# --- 1c) 计时：压轨重置 120 tick；离轨每 5 tick 减 5；归零才绿 ---
execute if score #rs airport.block matches 2 run scoreboard players set @s airport.block 120
execute if score #rs airport.block matches 1 if score @s airport.block matches 5.. run scoreboard players remove @s airport.block 5
execute if score #rs airport.block matches 1 if score @s airport.block matches 1..4 run scoreboard players set @s airport.block 0
execute if score #rs airport.block matches 2 run scoreboard players set #es airport.block 1
execute if score #rs airport.block matches 1 if score @s airport.block matches 61.. run scoreboard players set #es airport.block 1
execute if score #rs airport.block matches 1 if score @s airport.block matches 1..60 run scoreboard players set #es airport.block 2

# --- 2) 没有探测铁轨才回退：本区段 0..48 有车 → 红 ---
execute if score #rs airport.block matches 0 if entity @s[tag=airport_entry_dir_n] positioned ~-1 ~-1 ~ if entity @e[type=#airport:trains,dx=2,dy=2,dz=48] run scoreboard players set #es airport.block 1
execute if score #rs airport.block matches 0 if entity @s[tag=airport_entry_dir_s] positioned ~-1 ~-1 ~-48 if entity @e[type=#airport:trains,dx=2,dy=2,dz=48] run scoreboard players set #es airport.block 1
execute if score #rs airport.block matches 0 if entity @s[tag=airport_entry_dir_w] positioned ~ ~-1 ~-1 if entity @e[type=#airport:trains,dx=48,dy=2,dz=2] run scoreboard players set #es airport.block 1
execute if score #rs airport.block matches 0 if entity @s[tag=airport_entry_dir_e] positioned ~-48 ~-1 ~-1 if entity @e[type=#airport:trains,dx=48,dy=2,dz=2] run scoreboard players set #es airport.block 1

# --- 2b) 本区段空、预告区段 48..96 有车 → 黄 ---
execute if score #rs airport.block matches 0 if score #es airport.block matches 0 if entity @s[tag=airport_entry_dir_n] positioned ~-1 ~-1 ~48 if entity @e[type=#airport:trains,dx=2,dy=2,dz=48] run scoreboard players set #es airport.block 2
execute if score #rs airport.block matches 0 if score #es airport.block matches 0 if entity @s[tag=airport_entry_dir_s] positioned ~-1 ~-1 ~-96 if entity @e[type=#airport:trains,dx=2,dy=2,dz=48] run scoreboard players set #es airport.block 2
execute if score #rs airport.block matches 0 if score #es airport.block matches 0 if entity @s[tag=airport_entry_dir_w] positioned ~48 ~-1 ~-1 if entity @e[type=#airport:trains,dx=48,dy=2,dz=2] run scoreboard players set #es airport.block 2
execute if score #rs airport.block matches 0 if score #es airport.block matches 0 if entity @s[tag=airport_entry_dir_e] positioned ~-96 ~-1 ~-1 if entity @e[type=#airport:trains,dx=48,dy=2,dz=2] run scoreboard players set #es airport.block 2

# 红：红灯 15，黄/绿 2
execute if score #es airport.block matches 1 as @e[type=minecraft:block_display,tag=airport_entry_red,distance=..0.4] run data merge entity @s {brightness:{block:15,sky:15}}
execute if score #es airport.block matches 1 as @e[type=minecraft:block_display,tag=airport_entry_yellow,distance=..0.4] run data merge entity @s {brightness:{block:2,sky:2}}
execute if score #es airport.block matches 1 as @e[type=minecraft:block_display,tag=airport_entry_green,distance=..0.4] run data merge entity @s {brightness:{block:2,sky:2}}
# 黄：黄灯 15，红/绿 2
execute if score #es airport.block matches 2 as @e[type=minecraft:block_display,tag=airport_entry_yellow,distance=..0.4] run data merge entity @s {brightness:{block:15,sky:15}}
execute if score #es airport.block matches 2 as @e[type=minecraft:block_display,tag=airport_entry_red,distance=..0.4] run data merge entity @s {brightness:{block:2,sky:2}}
execute if score #es airport.block matches 2 as @e[type=minecraft:block_display,tag=airport_entry_green,distance=..0.4] run data merge entity @s {brightness:{block:2,sky:2}}
# 绿：绿灯 15，红/黄 2
execute if score #es airport.block matches 0 as @e[type=minecraft:block_display,tag=airport_entry_green,distance=..0.4] run data merge entity @s {brightness:{block:15,sky:15}}
execute if score #es airport.block matches 0 as @e[type=minecraft:block_display,tag=airport_entry_red,distance=..0.4] run data merge entity @s {brightness:{block:2,sky:2}}
execute if score #es airport.block matches 0 as @e[type=minecraft:block_display,tag=airport_entry_yellow,distance=..0.4] run data merge entity @s {brightness:{block:2,sky:2}}

