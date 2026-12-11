# 探照灯灯头箱被右键：找到本灯的灯罩，水平 +22.5°（16 档循环）
execute as @e[type=minecraft:block_display,tag=airport_search_head,sort=nearest,distance=..1.2,limit=1] at @s run function airport:search_rotate_at
