# 执行位置 = 目标灯的灯体（方块角）
# 只处理同一格内的部件（0.3 格），不会波及相邻的灯

# 按来源类型返还展示框
execute if entity @e[type=minecraft:block_display,tag=airport_body,tag=airport_src_glow,distance=..0.3] run give @s minecraft:glow_item_frame 1
execute if entity @e[type=minecraft:block_display,tag=airport_body,tag=airport_src_plain,distance=..0.3] run give @s minecraft:item_frame 1

# 按灯罩类型返还对应的纸
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_white_edge,distance=..0.3] run give @s minecraft:paper[minecraft:custom_name="白色跑道边线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_yellow_edge,distance=..0.3] run give @s minecraft:paper[minecraft:custom_name="黄色跑道边线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_blue_edge,distance=..0.3] run give @s minecraft:paper[minecraft:custom_name="蓝色滑行道边线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_white_center,distance=..0.3] run give @s minecraft:paper[minecraft:custom_name="白色跑道中线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_red_center,distance=..0.3] run give @s minecraft:paper[minecraft:custom_name="红色跑道中线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_green_center,distance=..0.3] run give @s minecraft:paper[minecraft:custom_name="绿色滑行道中线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_red_end,distance=..0.3] run give @s minecraft:paper[minecraft:custom_name="红色跑道端灯"] 1

# 删除这盏灯的部件：灯体/灯罩在原点，交互箱在格心（距离 0.707）
kill @e[type=minecraft:block_display,tag=airport_lamp,distance=..0.3]
kill @e[type=minecraft:interaction,tag=airport_lamp,distance=..1.0]
playsound minecraft:block.iron_door.close master @s ~ ~ ~ 0.6 1.4
