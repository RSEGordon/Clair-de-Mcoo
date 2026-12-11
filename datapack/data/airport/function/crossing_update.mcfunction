# 道口信号灯：每 5 tick 逐盏检测左右两侧的矿车（由 tick 预过滤 airport_cross_house 后调用）
# 每盏灯的控制器 = 外壳（block_display，带 airport_cross_axis_x / airport_cross_axis_z 方向标签）
# 执行位置 = 外壳的方块角；灯罩都在同一方块角，按距离 0.4 找
execute as @e[type=minecraft:block_display,tag=airport_cross_house] at @s run function airport:crossing_state
