# 复制/粘贴：强制关（执行位置 = 灯罩）。红石灯亮时服务端红石优先，拒绝手动改。
execute if entity @s[tag=airport_search_ceiling] if block ~ ~1 ~ minecraft:redstone_lamp[lit=true] run return 0
execute unless entity @s[tag=airport_search_ceiling] if block ~ ~-1 ~ minecraft:redstone_lamp[lit=true] run return 0
tag @s add airport_search_off
data merge entity @s {brightness:{block:2,sky:2}}
