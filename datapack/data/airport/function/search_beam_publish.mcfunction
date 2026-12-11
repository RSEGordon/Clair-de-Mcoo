# 把玩家身上的两个分数装进 storage，再交给 macro 拼 CustomName（宏参数只能来自 storage / 实体 NBT）
# 执行位置 = 交互箱自身（ui_beam_apply 里 execute at 过来），@s 仍是玩家
function airport:search_beam_bus_ensure
execute store result storage airport:beam args.range int 1 run scoreboard players get @s airport.range
execute store result storage airport:beam args.fov int 1 run scoreboard players get @s airport.fov
function airport:search_beam_name with storage airport:beam args
