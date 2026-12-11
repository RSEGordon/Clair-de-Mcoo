# 跑道警戒灯：两个黄灯头交替闪（wig-wag）
# 由 tick 每 5 tick 调一次；计数器 0..3 循环：
#   相位 0/1 = A 亮 / B 灭，相位 2/3 = A 灭 / B 亮 → 半周期 10 tick（0.5s），整周期 1s
# 亮 = brightness 15，灭 = brightness 2（保留黄色，只是暗下去，不换方块）
# 注意：data merge entity 只接受单个实体，必须 as @e[...] 再 merge @s
scoreboard players add #gb airport.guard 1
execute if score #gb airport.guard matches 4.. run scoreboard players set #gb airport.guard 0

execute if score #gb airport.guard matches ..1 as @e[type=minecraft:block_display,tag=airport_guard_a] run data merge entity @s {brightness:{block:15,sky:15}}
execute if score #gb airport.guard matches ..1 as @e[type=minecraft:block_display,tag=airport_guard_b] run data merge entity @s {brightness:{block:2,sky:2}}
execute if score #gb airport.guard matches 2.. as @e[type=minecraft:block_display,tag=airport_guard_a] run data merge entity @s {brightness:{block:2,sky:2}}
execute if score #gb airport.guard matches 2.. as @e[type=minecraft:block_display,tag=airport_guard_b] run data merge entity @s {brightness:{block:15,sky:15}}
