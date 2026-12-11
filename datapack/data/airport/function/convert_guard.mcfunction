# 跑道警戒灯（14 号）：按最近的玩家决定朝向（与端灯同一套 yaw 分档）
# yaw: 0=南 90=西 180/-180=北 -90=东；四朝向几何由 tools/gen_guard.py 推导生成
tag @s remove airport_rot_0
tag @s remove airport_rot_90
tag @s remove airport_rot_180
tag @s remove airport_rot_270

tag @s add airport_rot_0
execute if entity @p[distance=..8,y_rotation=45.1..134.9] run tag @s add airport_rot_90
execute if entity @p[distance=..8,y_rotation=135.1..180.0] run tag @s add airport_rot_180
execute if entity @p[distance=..8,y_rotation=-180.0..-135.1] run tag @s add airport_rot_180
execute if entity @p[distance=..8,y_rotation=-134.9..-45.1] run tag @s add airport_rot_270

# 只保留一个朝向标签
execute if entity @s[tag=airport_rot_90] run tag @s remove airport_rot_0
execute if entity @s[tag=airport_rot_180] run tag @s remove airport_rot_0
execute if entity @s[tag=airport_rot_270] run tag @s remove airport_rot_0

tag @s add airport_kind_guard
tag @s add airport_light_guard
function airport:convert_now
