# 执行位置 = 灯罩（方块角）。地面灯附着方块 = 下方；吊装灯 = 上方。
# 不是红石灯 → 清掉红石标记，保持手动模式
execute if entity @s[tag=airport_search_ceiling] unless block ~ ~1 ~ minecraft:redstone_lamp run function airport:search_redstone_none
execute unless entity @s[tag=airport_search_ceiling] unless block ~ ~-1 ~ minecraft:redstone_lamp run function airport:search_redstone_none

# 红石灯亮 → 强制开（手动开关在 search_toggle_at 里被拦截）
execute if entity @s[tag=airport_search_ceiling] if block ~ ~1 ~ minecraft:redstone_lamp[lit=true] run function airport:search_redstone_on
execute unless entity @s[tag=airport_search_ceiling] if block ~ ~-1 ~ minecraft:redstone_lamp[lit=true] run function airport:search_redstone_on

# 红石灯灭 → 首次初始化成关 / 亮→灭复位一次；之后进入手动模式
execute if entity @s[tag=airport_search_ceiling] if block ~ ~1 ~ minecraft:redstone_lamp[lit=false] run function airport:search_redstone_off
execute unless entity @s[tag=airport_search_ceiling] if block ~ ~-1 ~ minecraft:redstone_lamp[lit=false] run function airport:search_redstone_off
