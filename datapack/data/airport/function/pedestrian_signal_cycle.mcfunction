# 人行横道信号灯：20s，与同朝向机动车灯同相
# 行人面对的方向 = 行人走的方向，横穿的是**垂直方向**的道路：
#   同一面墙上，机动车绿/黄时行人绿，机动车红时行人红；
#   此时行人正在横穿的那条垂直道路是红的，所以人车不冲突。
# 由 tick 每 5 tick 调用；#vs 由 signal_clock 推进（0..79 = 20s）
#   Z 向行人（Facing 2/3，南北向）：绿 0..27 → 绿闪 28..39 → 红 40..79
#   X 向行人（Facing 4/5，东西向）：红 0..39 → 绿 40..67 → 绿闪 68..79
# 亮 = brightness 15，灭 = brightness 2；绿闪 0.5s 亮/0.5s 灭，共 3 闪
# 注意：data merge entity 只接受单个实体，必须 as @e[...] 再 merge @s
scoreboard players set #pvt airport.signal 0

# 每拍先把行人灯罩全部压暗，再按轴向/相位点亮
execute as @e[type=minecraft:block_display,tag=airport_ped_lens] run data merge entity @s {brightness:{block:2,sky:2}}

# Z 向行人：绿 0..27
execute if score #vs airport.signal matches ..27 as @e[type=minecraft:block_display,tag=airport_ped_axis_z,tag=airport_ped_green] run data merge entity @s {brightness:{block:15,sky:15}}
# Z 向行人：绿闪 28..39
execute if score #vs airport.signal matches 28..39 run scoreboard players operation #pvt airport.signal = #vs airport.signal
execute if score #vs airport.signal matches 28..39 run scoreboard players remove #pvt airport.signal 28
execute if score #vs airport.signal matches 28..39 run scoreboard players operation #pvt airport.signal %= #c4 airport.signal
execute if score #vs airport.signal matches 28..39 if score #pvt airport.signal matches ..1 as @e[type=minecraft:block_display,tag=airport_ped_axis_z,tag=airport_ped_green] run data merge entity @s {brightness:{block:15,sky:15}}
# Z 向行人：红 40..79
execute if score #vs airport.signal matches 40.. as @e[type=minecraft:block_display,tag=airport_ped_axis_z,tag=airport_ped_red] run data merge entity @s {brightness:{block:15,sky:15}}

# X 向行人：红 0..39
execute if score #vs airport.signal matches ..39 as @e[type=minecraft:block_display,tag=airport_ped_axis_x,tag=airport_ped_red] run data merge entity @s {brightness:{block:15,sky:15}}
# X 向行人：绿 40..67
execute if score #vs airport.signal matches 40..67 as @e[type=minecraft:block_display,tag=airport_ped_axis_x,tag=airport_ped_green] run data merge entity @s {brightness:{block:15,sky:15}}
# X 向行人：绿闪 68..79
execute if score #vs airport.signal matches 68..79 run scoreboard players operation #pvt airport.signal = #vs airport.signal
execute if score #vs airport.signal matches 68..79 run scoreboard players remove #pvt airport.signal 68
execute if score #vs airport.signal matches 68..79 run scoreboard players operation #pvt airport.signal %= #c4 airport.signal
execute if score #vs airport.signal matches 68..79 if score #pvt airport.signal matches ..1 as @e[type=minecraft:block_display,tag=airport_ped_axis_x,tag=airport_ped_green] run data merge entity @s {brightness:{block:15,sky:15}}
