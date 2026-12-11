# 每 5 tick：只遍历探照灯灯罩，按附着方块的红石灯状态同步
execute as @e[type=minecraft:block_display,tag=airport_search_head] at @s run function airport:search_redstone_at
