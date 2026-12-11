# 维护用（手动执行，不进 tick）：给场上所有"丢了底座交互箱"的探照灯补回箱子。
# 用法（OP）：/function airport:search_repair
# 背景：26.26.0 早期回收逻辑会用 1.1 半径连带删掉邻居的俯仰箱，可能留下"看得见、点不着"的鬼灯；
# 修好逻辑后，已经坏掉的灯不会自动恢复，跑一次这个即可。
execute as @e[type=minecraft:block_display,tag=airport_search_head] at @s run function airport:search_repair_at
