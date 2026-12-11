# 面板滑条：把俯仰设到 下压 30°（airport_ptilt_m30），水平朝向不变
# 由 tools/gen_searchlight.py 生成，勿手改
function airport:search_migrate_pitch
tag @s add airport_target_p1
execute if entity @s[tag=airport_dir_0] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d0
execute if entity @s[tag=airport_dir_1] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d1
execute if entity @s[tag=airport_dir_2] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d2
execute if entity @s[tag=airport_dir_3] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d3
execute if entity @s[tag=airport_dir_4] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d4
execute if entity @s[tag=airport_dir_5] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d5
execute if entity @s[tag=airport_dir_6] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d6
execute if entity @s[tag=airport_dir_7] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d7
execute if entity @s[tag=airport_dir_8] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d8
execute if entity @s[tag=airport_dir_9] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d9
execute if entity @s[tag=airport_dir_10] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d10
execute if entity @s[tag=airport_dir_11] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d11
execute if entity @s[tag=airport_dir_12] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d12
execute if entity @s[tag=airport_dir_13] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d13
execute if entity @s[tag=airport_dir_14] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d14
execute if entity @s[tag=airport_dir_15] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d15
function airport:search_apply_pose
