# 锚定到"被点中的那个交互箱"（它在格子中心，唯一对应一盏灯）
execute at @e[type=minecraft:interaction,tag=airport_lamp,sort=nearest,limit=1,distance=..2.0] run function airport:take_lamp_step
