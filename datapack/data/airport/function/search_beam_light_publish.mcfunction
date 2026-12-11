# 把玩家身上的亮度分数装进 storage，再交给 macro 拼 CustomName
# 执行位置 = 交互箱自身（ui_beam_light_apply 里 execute at 过来），@s 仍是玩家
function airport:search_beam_light_bus_ensure
execute store result storage airport:beamlight args.percent int 1 run scoreboard players get @s airport.beamlight
function airport:search_beam_light_name with storage airport:beamlight args
