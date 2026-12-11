# 黄闪警示灯：单灯头常闪，1 Hz（4 拍 × 5 tick：2 拍亮 0.5s / 2 拍灭 0.5s）
# 由 tick 每 5 tick 调用；计数器 #wb 0..3 循环；亮 = brightness 15，灭 = 2（保留黄色，只压暗）
# 所有黄闪灯同相（共用一套计数器）；要"各灯错相"得改成按实体记相位，先不做
# 注意：data merge entity 只接受单个实体，必须 as @e[...] 再 merge @s
scoreboard players add #wb airport.warn 1
execute if score #wb airport.warn matches 4.. run scoreboard players set #wb airport.warn 0

execute if score #wb airport.warn matches ..1 as @e[type=minecraft:block_display,tag=airport_warn_lens] run data merge entity @s {brightness:{block:15,sky:15}}
execute if score #wb airport.warn matches 2.. as @e[type=minecraft:block_display,tag=airport_warn_lens] run data merge entity @s {brightness:{block:2,sky:2}}
