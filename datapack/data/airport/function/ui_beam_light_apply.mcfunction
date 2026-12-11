# 面板共享亮度（执行者 = 玩家）：把 airport.beamlight 分数写进玩家身边最近探照灯交互箱的亮度总线
# 分数表（客户端 SearchlightPanelScreen）：airport.beamlight = 亮度百分比 10..150（100 = 当前效果）
# 和射程/张角是两条独立通道：这里只发布亮度，不碰 mcoo_beam 那条总线
# 拿不到箱子（玩家走远了）也照样清分，避免卡在每 tick 轮询里
execute at @e[type=minecraft:interaction,tag=airport_search_power,sort=nearest,limit=1,distance=..4.5] run function airport:search_beam_light_publish
scoreboard players set @s airport.beamlight 0
