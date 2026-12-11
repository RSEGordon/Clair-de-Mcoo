# 客户端面板动作分发：执行者 = 玩家，按 airport.ui 的分数执行一次动作并归零
# 分数表（客户端 SearchlightPanelScreen）：1 开关 / 2 转向+ / 3 转向− /
#   10..16 俯仰直接设到某一档（0=-45° / 1=-30° / 2=-15° / 3=0° / 4=+15° / 5=+30° / 6=+45°）
# 复制/粘贴的绝对朝向、绝对电源走独立 trigger（airport.dir / airport.power，见 D65），不在这里。
execute if score @s airport.ui matches 1 run function airport:ui_toggle
execute if score @s airport.ui matches 2 run function airport:ui_rotate
execute if score @s airport.ui matches 3 run function airport:ui_rotate_rev
execute if score @s airport.ui matches 10 run function airport:ui_set_tilt_0
execute if score @s airport.ui matches 11 run function airport:ui_set_tilt_1
execute if score @s airport.ui matches 12 run function airport:ui_set_tilt_2
execute if score @s airport.ui matches 13 run function airport:ui_set_tilt_3
execute if score @s airport.ui matches 14 run function airport:ui_set_tilt_4
execute if score @s airport.ui matches 15 run function airport:ui_set_tilt_5
execute if score @s airport.ui matches 16 run function airport:ui_set_tilt_6
scoreboard players set @s airport.ui 0
