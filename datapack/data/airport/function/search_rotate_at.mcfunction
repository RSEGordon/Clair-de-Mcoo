# 探照灯转向：@s（灯罩）当前 airport_dir_* → 下一档，俯仰不变
# 三步：记 target → 落变换（search_apply_pose）→ 换 dir 标签
# 由 tools/gen_searchlight.py 生成，勿手改
# 26.26.0 及更早的老灯先迁到 5 档俯仰标签（search_migrate_pitch）
function airport:search_migrate_pitch
execute if entity @s[tag=airport_dir_0] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d1
execute if entity @s[tag=airport_dir_1] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d2
execute if entity @s[tag=airport_dir_2] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d3
execute if entity @s[tag=airport_dir_3] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d4
execute if entity @s[tag=airport_dir_4] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d5
execute if entity @s[tag=airport_dir_5] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d6
execute if entity @s[tag=airport_dir_6] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d7
execute if entity @s[tag=airport_dir_7] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d8
execute if entity @s[tag=airport_dir_8] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d9
execute if entity @s[tag=airport_dir_9] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d10
execute if entity @s[tag=airport_dir_10] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d11
execute if entity @s[tag=airport_dir_11] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d12
execute if entity @s[tag=airport_dir_12] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d13
execute if entity @s[tag=airport_dir_13] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d14
execute if entity @s[tag=airport_dir_14] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d15
execute if entity @s[tag=airport_dir_15] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_d0
execute if entity @s[tag=airport_ptilt_m45] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_p0
execute if entity @s[tag=airport_ptilt_m30] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_p1
execute if entity @s[tag=airport_ptilt_m15] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_p2
execute if entity @s[tag=airport_ptilt_0] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_p3
execute if entity @s[tag=airport_ptilt_p15] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_p4
execute if entity @s[tag=airport_ptilt_p30] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_p5
execute if entity @s[tag=airport_ptilt_p45] as @e[tag=airport_search_rot,distance=..0.2] run tag @s add airport_target_p6
function airport:search_apply_pose
