# 保证这盏灯的共享总线存在：同格一个 0 尺寸"数据交互箱"
# 为什么不用底座箱本身：Jade 之类会把 CustomName 当实体名显示（实测 CustomNameVisible:0 也显示），
# 而 0 尺寸 interaction 没有碰撞盒 → 原版不渲染、Jade 也指不到，但实体元数据照样同步给所有客户端。
# 执行位置 = 底座交互箱自身（search_beam_publish 里 execute at 过来）
execute unless entity @e[type=minecraft:interaction,tag=airport_search_bus,distance=..0.05] run summon minecraft:interaction ~ ~ ~ {width:0.0f,height:0.0f,response:0b,Tags:["airport_search_bus"]}
