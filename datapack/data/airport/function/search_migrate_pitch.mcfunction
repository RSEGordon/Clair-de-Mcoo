# 探照灯俯仰标签迁移：旧序号标签 → 角度标签 airport_ptilt_*（加档位不用再重排）
# 旧 5 档 tilt_0..4 = -30/-15/0/+15/+30；更旧 3 档 pitch_0/1/2 = +15/0/-15
# 由 tools/gen_searchlight.py 生成，勿手改
execute if entity @s[tag=airport_tilt_0] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_m30
execute if entity @s[tag=airport_tilt_1] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_m15
execute if entity @s[tag=airport_tilt_2] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_0
execute if entity @s[tag=airport_tilt_3] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_p15
execute if entity @s[tag=airport_tilt_4] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_p30
execute if entity @s[tag=airport_pitch_0] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_p15
execute if entity @s[tag=airport_pitch_1] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_0
execute if entity @s[tag=airport_pitch_2] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_m15
execute unless entity @s[tag=airport_ptilt_m45] unless entity @s[tag=airport_ptilt_m30] unless entity @s[tag=airport_ptilt_m15] unless entity @s[tag=airport_ptilt_0] unless entity @s[tag=airport_ptilt_p15] unless entity @s[tag=airport_ptilt_p30] unless entity @s[tag=airport_ptilt_p45] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_ptilt_p15
execute as @e[tag=airport_search_rot,distance=..0.2] run tag @s remove airport_tilt_0
execute as @e[tag=airport_search_rot,distance=..0.2] run tag @s remove airport_tilt_1
execute as @e[tag=airport_search_rot,distance=..0.2] run tag @s remove airport_tilt_2
execute as @e[tag=airport_search_rot,distance=..0.2] run tag @s remove airport_tilt_3
execute as @e[tag=airport_search_rot,distance=..0.2] run tag @s remove airport_tilt_4
execute as @e[tag=airport_search_rot,distance=..0.2] run tag @s remove airport_pitch_0
execute as @e[tag=airport_search_rot,distance=..0.2] run tag @s remove airport_pitch_1
execute as @e[tag=airport_search_rot,distance=..0.2] run tag @s remove airport_pitch_2
