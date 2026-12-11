# B型区段信号机（22 号）：墙面竖向三灯（上红 / 中黄 / 下绿），矿车占用两段式闭塞
# 只支持墙面展示框（Facing 2/3/4/5）；地面框与天花板框不转换
# 灯面朝来车方向；本区段 = 灯背面 0..48 格，预告区段 = 48..96 格（3 区块制）
# 几何与四朝向变换由 tools/gen_entry_signal.py 写入 convert_now（勿手改数值）
tag @s add airport_kind_entry
function airport:convert_now
