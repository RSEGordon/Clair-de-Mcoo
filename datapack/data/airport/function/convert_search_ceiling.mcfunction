# 探照灯（25 号）吊装：天花板框（Facing 0）；按最近玩家 yaw 分 16 档（每 22.5°），灯面朝视线方向
# 由 tools/gen_searchlight.py 生成，勿手改
# 吊装 = 地面姿态绕灯的水平朝向轴转 180°（底座贴天花板）；默认持平，上仰会立刻顶到天花板
tag @s add airport_kind_search_ceiling
tag @s add airport_search_ceiling
tag @s remove airport_dir_0
tag @s remove airport_dir_1
tag @s remove airport_dir_2
tag @s remove airport_dir_3
tag @s remove airport_dir_4
tag @s remove airport_dir_5
tag @s remove airport_dir_6
tag @s remove airport_dir_7
tag @s remove airport_dir_8
tag @s remove airport_dir_9
tag @s remove airport_dir_10
tag @s remove airport_dir_11
tag @s remove airport_dir_12
tag @s remove airport_dir_13
tag @s remove airport_dir_14
tag @s remove airport_dir_15

tag @s add airport_dir_0
execute if entity @p[distance=..8,y_rotation=11.25..33.74] run tag @s add airport_dir_1
execute if entity @p[distance=..8,y_rotation=33.75..56.24] run tag @s add airport_dir_2
execute if entity @p[distance=..8,y_rotation=56.25..78.74] run tag @s add airport_dir_3
execute if entity @p[distance=..8,y_rotation=78.75..101.24] run tag @s add airport_dir_4
execute if entity @p[distance=..8,y_rotation=101.25..123.74] run tag @s add airport_dir_5
execute if entity @p[distance=..8,y_rotation=123.75..146.24] run tag @s add airport_dir_6
execute if entity @p[distance=..8,y_rotation=146.25..168.74] run tag @s add airport_dir_7
execute if entity @p[distance=..8,y_rotation=168.75..180] run tag @s add airport_dir_8
execute if entity @p[distance=..8,y_rotation=-180..-168.76] run tag @s add airport_dir_8
execute if entity @p[distance=..8,y_rotation=-168.75..-146.26] run tag @s add airport_dir_9
execute if entity @p[distance=..8,y_rotation=-146.25..-123.76] run tag @s add airport_dir_10
execute if entity @p[distance=..8,y_rotation=-123.75..-101.26] run tag @s add airport_dir_11
execute if entity @p[distance=..8,y_rotation=-101.25..-78.76] run tag @s add airport_dir_12
execute if entity @p[distance=..8,y_rotation=-78.75..-56.26] run tag @s add airport_dir_13
execute if entity @p[distance=..8,y_rotation=-56.25..-33.76] run tag @s add airport_dir_14
execute if entity @p[distance=..8,y_rotation=-33.75..-11.26] run tag @s add airport_dir_15

execute if entity @s[tag=airport_dir_1] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_2] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_3] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_4] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_5] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_6] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_7] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_8] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_9] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_10] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_11] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_12] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_13] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_14] run tag @s remove airport_dir_0
execute if entity @s[tag=airport_dir_15] run tag @s remove airport_dir_0

function airport:convert_now
