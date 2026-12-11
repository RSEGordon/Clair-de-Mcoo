# A型区段信号机（21 号）：墙面竖向双灯（上红下绿），矿车占用自动闭塞
# 只支持墙面展示框（Facing 2/3/4/5）；地面框与天花板框不转换
# 灯面朝来车方向；保护区段在灯背面（列车前进方向）延伸 48 格 = 3 区块
# 几何与四朝向变换由 tools/gen_block_signal.py 写入 convert_now（勿手改数值）
tag @s add airport_kind_block
function airport:convert_now
