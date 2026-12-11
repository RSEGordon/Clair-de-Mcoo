# 面板共享张角/射程（执行者 = 玩家）：把两个分数写进玩家身边最近探照灯交互箱的共享总线
# 分数表（客户端 SearchlightPanelScreen）：airport.range = 射程 10..200 格 / airport.fov = 张角 15/30/45/60°
# 协议：客户端**先发 fov 再发 range**，tick 只按 airport.range=10.. 触发——这样两条命令跨 tick 也不会丢角度：
#   fov 单独到达时不被消费（range 还是 0），等 range 到了两个值都在
# 拿不到箱子（玩家走远了）也照样清分，避免卡在每 tick 轮询里
execute if score @s airport.fov matches ..4 run scoreboard players set @s airport.fov 45
execute at @e[type=minecraft:interaction,tag=airport_search_power,sort=nearest,limit=1,distance=..4.5] run function airport:search_beam_publish
scoreboard players set @s airport.range 0
scoreboard players set @s airport.fov 0
