# 执行位置 = 被点的探照灯箱子（潜行回收）
# 兜底：按点击位置精确删（底座箱/灯头箱同 x/z，y 差 0.25），老灯没有俯仰箱也适用
kill @e[type=minecraft:interaction,tag=airport_search_interact,distance=..0.05]
execute positioned ~ ~0.2499 ~ run kill @e[type=minecraft:interaction,tag=airport_search_interact,distance=..0.05]
execute positioned ~ ~-0.2499 ~ run kill @e[type=minecraft:interaction,tag=airport_search_interact,distance=..0.05]
# 以灯罩为锚点删本灯三个箱子（as + at，@s 才是灯罩）：底座/灯头在固定偏移，俯仰箱按当前姿态偏移（80 档）
execute as @e[type=minecraft:block_display,tag=airport_light_search,sort=nearest,distance=..2,limit=1] at @s run function airport:search_pickup_at
