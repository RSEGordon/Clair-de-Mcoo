# 探照灯落姿态分派：按安装方式走各自的 112 套姿态表
# 由 tools/gen_searchlight.py 生成，勿手改
execute if entity @s[tag=airport_search_ceiling] run function airport:search_apply_pose_ceiling
execute unless entity @s[tag=airport_search_ceiling] run function airport:search_apply_pose_floor
