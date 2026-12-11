# A型区段信号机：单盏状态判定（执行位置 = 外壳的方块角）
# #bs: 0 = 绿，1 = 红
# 优先级：
#   1) 紧贴的探测铁轨（灯周围一格内，含斜下/正下方 2 格）：
#      压轨 → 红 + 计时重置；离轨 → 倒计时 120 tick（6s = 48 格 ÷ 8 格/s），
#      倒计时归零前一直红；期间再有车压上 → 重新计时；归零 → 绿。
#   2) 附近没有探测铁轨 → 回退矿车扫描（灯背面 48 格，左右各 1 格、下 1 上 1）。
scoreboard players set #bs airport.block 0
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
execute if score #rs airport.block matches 2 run scoreboard players set #bs airport.block 1
execute if score #rs airport.block matches 1 if score @s airport.block matches 1.. run scoreboard players set #bs airport.block 1

# --- 2) 没有探测铁轨才回退矿车扫描：灯背面 48 格 ---
execute if score #rs airport.block matches 0 if entity @s[tag=airport_block_dir_n] positioned ~-1 ~-1 ~ if entity @e[type=#airport:trains,dx=2,dy=2,dz=48] run scoreboard players set #bs airport.block 1
execute if score #rs airport.block matches 0 if entity @s[tag=airport_block_dir_s] positioned ~-1 ~-1 ~-48 if entity @e[type=#airport:trains,dx=2,dy=2,dz=48] run scoreboard players set #bs airport.block 1
execute if score #rs airport.block matches 0 if entity @s[tag=airport_block_dir_w] positioned ~ ~-1 ~-1 if entity @e[type=#airport:trains,dx=48,dy=2,dz=2] run scoreboard players set #bs airport.block 1
execute if score #rs airport.block matches 0 if entity @s[tag=airport_block_dir_e] positioned ~-48 ~-1 ~-1 if entity @e[type=#airport:trains,dx=48,dy=2,dz=2] run scoreboard players set #bs airport.block 1

# 红：红灯 15 / 绿灯 2
execute if score #bs airport.block matches 1 as @e[type=minecraft:block_display,tag=airport_block_red,distance=..0.4] run data merge entity @s {brightness:{block:15,sky:15}}
execute if score #bs airport.block matches 1 as @e[type=minecraft:block_display,tag=airport_block_green,distance=..0.4] run data merge entity @s {brightness:{block:2,sky:2}}
# 绿：绿灯 15 / 红灯 2
execute if score #bs airport.block matches 0 as @e[type=minecraft:block_display,tag=airport_block_green,distance=..0.4] run data merge entity @s {brightness:{block:15,sky:15}}
execute if score #bs airport.block matches 0 as @e[type=minecraft:block_display,tag=airport_block_red,distance=..0.4] run data merge entity @s {brightness:{block:2,sky:2}}

