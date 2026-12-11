# 探照灯光束：每 2 tick 由 tick 调用一次；场上没有开着的探照灯时调用方已预过滤
# 每盏灯的灯罩实体带 airport_search_head + airport_dir_*，逐盏撒粒子（关掉的跳过）
execute as @e[type=minecraft:block_display,tag=airport_search_head,tag=!airport_search_off] at @s run function airport:search_beam_one
