# A型区段信号机：每 5 tick 逐盏检查保护区段（由 tick 预过滤 airport_block_house 后调用）
# 每盏灯的控制器 = 外壳（block_display，带 airport_block_dir_* 方向标签）
# 执行位置 = 外壳的方块角；灯罩都在同一方块角，按距离 0.4 找
execute as @e[type=minecraft:block_display,tag=airport_block_house] at @s run function airport:block_signal_state
