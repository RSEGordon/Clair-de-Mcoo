# 执行位置 = 灯罩（方块角）：本灯 0.9 格内没有底座箱就补一个（其它箱子不动）
# 半径取 0.9：本灯底座箱在 0.707 处（吊装 0.79）；相邻灯底座箱 ≥1.58 处，不会误判（0.6 会漏判本灯箱子 → 补出重复箱）
# 由 tools/build.py 校验；手动维护用，不在 tick 里
execute if entity @s[tag=airport_search_ceiling] unless entity @e[type=minecraft:interaction,tag=airport_search_power,distance=..0.9] run summon minecraft:interaction ~0.5 ~0.75 ~0.5 {width:0.5f,height:0.25f,response:1b,Tags:["airport_lamp","airport_search_interact","airport_search_power","airport_search_ceiling"]}
execute unless entity @s[tag=airport_search_ceiling] unless entity @e[type=minecraft:interaction,tag=airport_search_power,distance=..0.9] run summon minecraft:interaction ~0.5 ~ ~0.5 {width:0.5f,height:0.25f,response:1b,Tags:["airport_lamp","airport_search_interact","airport_search_power"]}
