# 执行位置 = 灯罩。off 标签存在 = 关；切换 = 调绝对电源函数（红石灯亮时由它们拒绝手动改）
execute if entity @s[tag=airport_search_off] run function airport:search_power_on_at
execute unless entity @s[tag=airport_search_off] run function airport:search_power_off_at
