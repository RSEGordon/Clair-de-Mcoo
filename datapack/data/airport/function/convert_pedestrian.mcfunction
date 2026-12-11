# 人行横道信号灯：墙面竖向双灯（上红 / 下绿），与同朝向机动车信号灯反相
# 角度/朝向由展示框的 Facing 决定，convert_now 里按 Facing 2/3/4/5 生成
tag @s add airport_kind_pedestrian
tag @s add airport_light_pedestrian
function airport:convert_now
