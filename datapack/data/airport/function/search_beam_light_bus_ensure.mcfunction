# 保证这盏灯的亮度总线存在：同格再一个 0 尺寸"数据交互箱"（和 mcoo_beam 总线并排，互不覆盖）
# 旧客户端不认识它 → 不受影响；新客户端读 "mcoo_beam_light <百分比>"
# 执行位置 = 底座交互箱自身（search_beam_light_publish 里 execute at 过来）
execute unless entity @e[type=minecraft:interaction,tag=airport_search_bus_light,distance=..0.05] run summon minecraft:interaction ~ ~ ~ {width:0.0f,height:0.0f,response:0b,Tags:["airport_search_bus_light"]}
