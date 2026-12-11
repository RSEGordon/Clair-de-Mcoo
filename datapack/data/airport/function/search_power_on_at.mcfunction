# 复制/粘贴：强制开（执行位置 = 灯罩）。红石灯亮时服务端红石优先，拒绝手动改。
execute if entity @s[tag=airport_search_ceiling] if block ~ ~1 ~ minecraft:redstone_lamp[lit=true] run return 0
execute unless entity @s[tag=airport_search_ceiling] if block ~ ~-1 ~ minecraft:redstone_lamp[lit=true] run return 0
tag @s remove airport_search_off
data merge entity @s {brightness:{block:15,sky:15}}
