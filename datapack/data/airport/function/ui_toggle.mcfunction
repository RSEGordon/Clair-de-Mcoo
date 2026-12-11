# 面板：开/关（执行者 = 玩家；取玩家 4.5 格内最近的探照灯交互箱，再对它执行）
execute at @e[type=minecraft:interaction,tag=airport_lamp,sort=nearest,limit=1,distance=..4.5] run function airport:search_toggle
