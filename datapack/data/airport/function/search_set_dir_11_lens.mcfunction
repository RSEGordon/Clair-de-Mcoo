# 复制/粘贴：把水平朝向直接设到 yaw 247.5°（airport_dir_11），俯仰保持不变
# 由 tools/gen_searchlight.py 生成，勿手改
function airport:search_migrate_pitch
tag @s add airport_target_d11
execute if entity @s[tag=airport_ptilt_m45] run tag @s add airport_target_p0
execute if entity @s[tag=airport_ptilt_m30] run tag @s add airport_target_p1
execute if entity @s[tag=airport_ptilt_m15] run tag @s add airport_target_p2
execute if entity @s[tag=airport_ptilt_0] run tag @s add airport_target_p3
execute if entity @s[tag=airport_ptilt_p15] run tag @s add airport_target_p4
execute if entity @s[tag=airport_ptilt_p30] run tag @s add airport_target_p5
execute if entity @s[tag=airport_ptilt_p45] run tag @s add airport_target_p6
function airport:search_apply_pose
