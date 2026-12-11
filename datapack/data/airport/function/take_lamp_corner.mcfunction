# 执行位置 = 这盏灯的灯体（方块角）
# 只处理同一格内的部件（0.2 格），相邻灯不会受影响

# 按来源类型返还展示框
execute if entity @e[type=minecraft:block_display,tag=airport_body,tag=airport_src_glow,distance=..0.2] run give @s minecraft:glow_item_frame 1
execute if entity @e[type=minecraft:block_display,tag=airport_body,tag=airport_src_plain,distance=..0.2] run give @s minecraft:item_frame 1

# 按灯罩类型返还对应的纸
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_white_edge,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="白色跑道边线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_yellow_edge,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="黄色跑道边线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_blue_edge,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="蓝色滑行道边线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_white_center,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="白色跑道中线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_red_center,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="红色跑道中线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_green_center,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="绿色滑行道中线灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_red_end,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="跑道端灯"] 1

execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_guard,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="跑道警戒灯"] 1

execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_wing,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="跑道入口翼排灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_obstruction,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="障碍灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_helipad,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="绿色直升机坪灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_helipad_white,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="白色直升机坪灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_pedestrian,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="人行横道信号灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_warning,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="黄闪警示灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_block_signal,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="A型区段信号机"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_entry,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="B型区段信号机"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_crossing,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="道口信号灯"] 1
execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_search,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="光束灯"] 1

execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_yellow_retil,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="快速出口滑行道指示灯"] 1

execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_white_tdz,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="跑道接地带灯"] 1

execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_red_side,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="侧边短排灯"] 1

execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_white_approach,distance=..0.2] run give @s minecraft:paper[minecraft:custom_name="进近中线灯"] 1

execute if entity @e[type=minecraft:block_display,tag=airport_lens,tag=airport_light_papi,distance=..4.6] run give @s minecraft:paper[minecraft:custom_name="PAPI灯"] 1

# 删除这盏灯（含 PAPI 的 4 个灯头）
kill @e[type=minecraft:block_display,tag=airport_papi_head,distance=..4.6]

# 删除这盏灯的灯体/灯罩
kill @e[type=minecraft:block_display,tag=airport_lamp,distance=..0.2]
playsound minecraft:block.iron_door.close master @s ~ ~ ~ 0.6 1.4
