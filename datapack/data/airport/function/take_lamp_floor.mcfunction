# 执行位置 = 普通灯的交互箱（格子中心）
# 同一格内唯一；信号灯的交互箱带 airport_signal_interact，不归这里删
kill @e[type=minecraft:interaction,tag=airport_lamp,tag=!airport_signal_interact,distance=..0.2]

# 对齐到方块角，就是这盏灯灯体所在的位置
execute align xyz run function airport:take_lamp_corner
