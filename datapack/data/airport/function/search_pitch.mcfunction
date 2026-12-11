# 探照灯后盖箱被右键：找到本灯的灯罩，俯仰循环（上仰 15° → 持平 → 下压 15°）
execute as @e[type=minecraft:block_display,tag=airport_search_head,sort=nearest,distance=..1.2,limit=1] at @s run function airport:search_pitch_at
