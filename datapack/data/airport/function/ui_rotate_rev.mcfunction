# 面板：水平转向 −22.5°（执行者 = 玩家；取最近的探照灯交互箱）
execute at @e[type=minecraft:interaction,tag=airport_lamp,sort=nearest,limit=1,distance=..4.5] run function airport:search_rotate_rev
