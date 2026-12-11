# B型区段信号机：每 5 tick 逐盏检查本区段 + 预告区段（由 tick 预过滤 airport_entry_house 后调用）
# 每盏灯的控制器 = 外壳（block_display，带 airport_entry_dir_* 方向标签）
execute as @e[type=minecraft:block_display,tag=airport_entry_house] at @s run function airport:entry_signal_state
