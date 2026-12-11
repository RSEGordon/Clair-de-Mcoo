# 信号灯共用时钟：tick 每 5 tick 调一次；#vs 0..79（80 × 5 tick = 400 tick = 20s）
# 机动车信号灯与行人信号灯共用同一个时钟，保证两轴/人车相位长期不漂移。
scoreboard players add #vs airport.signal 1
execute if score #vs airport.signal matches 80.. run scoreboard players set #vs airport.signal 0
