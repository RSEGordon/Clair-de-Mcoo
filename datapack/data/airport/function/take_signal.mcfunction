# 执行位置 = 信号灯的交互箱（26.24.1 起在灯体深度中心，距方块角 0.73~1.09，不再固定 0.75）
# 来源框类型记在交互箱上（一盏灯只有一个交互箱）：先判 glow，再兜底 plain
# 26.24.1：交互箱挪到 BODY_CZ 后离角最多约 1.1 格，旧的 distance=..1 在北/西朝向会漏判 → 放宽到 1.2
#   （同格两面墙各一盏时仍只能整组删，这是 26.13.0 起就有的限制）
# 灯体在方块角，所以每条先 align 再按 0.1 格精确删除
# 纸只在灯体存在时才给（防止残留交互箱刷物品）
execute align xyz if entity @e[tag=airport_signal_v1,distance=..0.1] unless entity @e[type=minecraft:interaction,tag=airport_signal_interact,tag=airport_src_glow,distance=..1.2] run give @s minecraft:item_frame 1
execute align xyz if entity @e[tag=airport_signal_v1,distance=..0.1] if entity @e[type=minecraft:interaction,tag=airport_signal_interact,tag=airport_src_glow,distance=..1.2] run give @s minecraft:glow_item_frame 1
execute align xyz if entity @e[tag=airport_signal_v1,distance=..0.1] run give @s minecraft:paper[minecraft:custom_name="机动车信号灯"] 1
execute align xyz run kill @e[type=minecraft:block_display,tag=airport_signal_v1,distance=..0.1]
execute align xyz run kill @e[type=minecraft:item_display,tag=airport_signal_v1,distance=..0.1]
playsound minecraft:block.iron_door.close master @s ~ ~ ~ 0.6 1.4
