# 障碍灯：红色慢闪（航空惯例 ~30 闪/分钟）
# 由 tick 每 5 tick 调一次；计数器 0..7 循环 = 8 × 5 tick = 40 tick（2s）一个周期：
#   相位 0/1（10 tick = 0.5s）亮，相位 2..7（30 tick = 1.5s）灭 → 30 闪/分钟
# 注意：data merge entity 只接受单个实体，必须 as @e[...] 再 merge @s
scoreboard players add #ob airport.obstruction 1
execute if score #ob airport.obstruction matches 8.. run scoreboard players set #ob airport.obstruction 0

execute if score #ob airport.obstruction matches ..1 as @e[type=minecraft:block_display,tag=airport_light_obstruction] run data merge entity @s {brightness:{block:15,sky:15}}
execute if score #ob airport.obstruction matches 2.. as @e[type=minecraft:block_display,tag=airport_light_obstruction] run data merge entity @s {brightness:{block:0,sky:0}}
