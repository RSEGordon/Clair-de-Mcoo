# 道口信号灯（24 号）：墙面横向双红大板，左右检测矿车 → 交替闪 + 警铃
# 只支持墙面展示框（Facing 2/3/4/5）；地面框与天花板框不转换
# 几何与四朝向变换由 tools/gen_crossing.py 写入 convert_now（勿手改数值）
tag @s add airport_kind_crossing
function airport:convert_now
