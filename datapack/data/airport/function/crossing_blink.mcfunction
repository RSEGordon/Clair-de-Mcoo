# 道口信号灯：左右双红交替闪（1s 周期 = 4 拍 × 5 tick，每侧亮 0.5s）
# 由 tick 每 5 tick 调用；#cb 0..3 循环；灯罩上的 airport.warn：0 = 待机，1 = 有车
# 待机 / 不该亮的相位一律压暗（brightness 2，保留红色只压暗），和机动车灯同一套观感
scoreboard players add #cb airport.warn 1
execute if score #cb airport.warn matches 4.. run scoreboard players set #cb airport.warn 0

# 先全部压暗，再点亮该亮的那一侧：3 条 merge 与灯数无关
execute as @e[type=minecraft:block_display,tag=airport_cross_lens] run data merge entity @s {brightness:{block:2,sky:2}}
execute as @e[type=minecraft:block_display,tag=airport_cross_a] if score @s airport.warn matches 1 if score #cb airport.warn matches ..1 run data merge entity @s {brightness:{block:15,sky:15}}
execute as @e[type=minecraft:block_display,tag=airport_cross_b] if score @s airport.warn matches 1 if score #cb airport.warn matches 2.. run data merge entity @s {brightness:{block:15,sky:15}}
