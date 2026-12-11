# 黄闪警示灯（20 号）：墙面单灯头（黑外壳 + 黄灯罩），1 Hz 常闪
# 只支持墙面展示框（Facing 2/3/4/5）；地面框与天花板框不转换
# 几何与四朝向变换由 tools/gen_warning.py 写入 convert_now（勿手改数值）
tag @s add airport_kind_warning
function airport:convert_now
