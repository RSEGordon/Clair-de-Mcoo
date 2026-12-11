# 机动车信号灯：20s 两相位，X 轴 / Z 轴交替（全局同相）
# 由 tick 每 5 tick 调一次；#vs 由 signal_clock 推进（0..79，1 格 = 0.25s，80 格 = 20s）
#   Z 轴（Facing 2/3，南北向）：绿 0..27（7s）→ 黄 28..39（3s）→ 红 40..79（10s）
#   X 轴（Facing 4/5，东西向）：红 0..39（10s）→ 绿 40..67（7s）→ 黄 68..79（3s）
#   两轴相位相反：任一时刻只有一轴绿/黄，另一轴红，不会同时亮绿。
# 黄灯：亮 2 格/灭 2 格 = 0.5s 亮、0.5s 灭，共 3 闪（12 格 = 3s）
# 亮 = brightness 15，灭 = brightness 2（保留红/黄/绿灯罩颜色，不换方块）
# 注意：data merge entity 只接受单个实体，必须 as @e[...] 再 merge @s

# 每拍先把三只灯罩全部压暗，再点亮当前相位的灯（避免上一相位残留）
execute as @e[type=minecraft:block_display,tag=airport_sig_lens] run data merge entity @s {brightness:{block:2,sky:2}}

# Z 轴：绿 0..27
execute if score #vs airport.signal matches ..27 as @e[type=minecraft:block_display,tag=airport_sig_axis_z,tag=airport_sig_green] run data merge entity @s {brightness:{block:15,sky:15}}
# Z 轴：黄 28..39，0.5s 亮/0.5s 灭
execute if score #vs airport.signal matches 28..39 run scoreboard players operation #vt airport.signal = #vs airport.signal
execute if score #vs airport.signal matches 28..39 run scoreboard players remove #vt airport.signal 28
execute if score #vs airport.signal matches 28..39 run scoreboard players operation #vt airport.signal %= #c4 airport.signal
execute if score #vs airport.signal matches 28..39 if score #vt airport.signal matches ..1 as @e[type=minecraft:block_display,tag=airport_sig_axis_z,tag=airport_sig_yellow] run data merge entity @s {brightness:{block:15,sky:15}}
# Z 轴：红 40..79
execute if score #vs airport.signal matches 40.. as @e[type=minecraft:block_display,tag=airport_sig_axis_z,tag=airport_sig_red] run data merge entity @s {brightness:{block:15,sky:15}}

# X 轴：红 0..39
execute if score #vs airport.signal matches ..39 as @e[type=minecraft:block_display,tag=airport_sig_axis_x,tag=airport_sig_red] run data merge entity @s {brightness:{block:15,sky:15}}
# X 轴：绿 40..67
execute if score #vs airport.signal matches 40..67 as @e[type=minecraft:block_display,tag=airport_sig_axis_x,tag=airport_sig_green] run data merge entity @s {brightness:{block:15,sky:15}}
# X 轴：黄 68..79，0.5s 亮/0.5s 灭
execute if score #vs airport.signal matches 68..79 run scoreboard players operation #vt airport.signal = #vs airport.signal
execute if score #vs airport.signal matches 68..79 run scoreboard players remove #vt airport.signal 68
execute if score #vs airport.signal matches 68..79 run scoreboard players operation #vt airport.signal %= #c4 airport.signal
execute if score #vs airport.signal matches 68..79 if score #vt airport.signal matches ..1 as @e[type=minecraft:block_display,tag=airport_sig_axis_x,tag=airport_sig_yellow] run data merge entity @s {brightness:{block:15,sky:15}}
