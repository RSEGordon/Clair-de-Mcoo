# 红石灯灭：
# ① 首次看到红石灯（没有 init）→ 初始化成关（新灯 / 刚换成红石灯）
# ② 之前亮过（有 redstone 标记）→ 亮→灭复位一次
# ③ 已经初始化且未亮过 → 手动模式，不动
execute unless entity @s[tag=airport_search_redstone_init] run tag @s add airport_search_redstone_first
tag @s add airport_search_redstone_init
execute if entity @s[tag=airport_search_redstone_first] run function airport:search_redstone_force_off
execute if entity @s[tag=airport_search_redstone_first] run tag @s remove airport_search_redstone_first
execute if entity @s[tag=airport_search_redstone] run function airport:search_redstone_force_off
tag @s remove airport_search_redstone
