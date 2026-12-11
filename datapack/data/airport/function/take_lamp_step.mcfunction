# 执行位置 = 被点中的交互箱（普通灯在格子中心，信号灯在灯心）
# 统一规则（26.25.0）：**潜行 + 右键**才回收，防止误触；探照灯的普通右键用于开面板/开关

# 信号灯：交互箱带 airport_signal_interact，潜行时走精确回收（不碰同格的其它灯）
execute if entity @e[type=minecraft:interaction,tag=airport_signal_interact,distance=..0.2] if predicate airport:is_sneaking run function airport:take_signal

# 探照灯：底座箱 = 开/关，灯头箱 = 转向，后盖箱 = 俯仰（普通右键都不回收；装了客户端会先被客户端接管）
execute if entity @e[type=minecraft:interaction,tag=airport_search_power,distance=..0.2] unless predicate airport:is_sneaking run function airport:search_toggle
execute if entity @e[type=minecraft:interaction,tag=airport_search_aim,distance=..0.2] unless predicate airport:is_sneaking run function airport:search_rotate
execute if entity @e[type=minecraft:interaction,tag=airport_search_pitch,distance=..0.2] unless predicate airport:is_sneaking run function airport:search_pitch

# 探照灯：潜行 + 右键任一箱 = 回收（先删同灯的箱子，再交回普通灯路径收展示实体）
execute if entity @e[type=minecraft:interaction,tag=airport_search_interact,distance=..0.2] if predicate airport:is_sneaking run function airport:search_pickup

# 旧版探照灯（v1 单箱、没有 power/aim 标签）：潜行 + 右键回收，避免卡住收不走
execute if entity @e[type=minecraft:interaction,tag=airport_search_interact,distance=..0.2] unless entity @e[type=minecraft:interaction,tag=airport_search_power,distance=..0.2] unless entity @e[type=minecraft:interaction,tag=airport_search_aim,distance=..0.2] if predicate airport:is_sneaking run function airport:search_pickup

# 普通灯：没有信号/探照灯箱子时，且潜行 + 右键，才回收（先把交互箱删掉，再对齐到方块角）
execute unless entity @e[type=minecraft:interaction,tag=airport_signal_interact,distance=..0.2] unless entity @e[type=minecraft:interaction,tag=airport_search_interact,distance=..0.2] if predicate airport:is_sneaking run function airport:take_lamp_floor

# 信号灯的交互箱留到这里删（只有潜行回收时才删）
execute if entity @e[type=minecraft:interaction,tag=airport_signal_interact,distance=..0.2] if predicate airport:is_sneaking run kill @e[type=minecraft:interaction,tag=airport_signal_interact,distance=..0.2]
