# 探照灯底座箱被右键：找到本灯的灯罩，切换开/关
execute as @e[type=minecraft:block_display,tag=airport_search_head,sort=nearest,distance=..1.2,limit=1] at @s run function airport:search_toggle_at
