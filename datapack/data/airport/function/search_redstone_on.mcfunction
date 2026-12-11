# 红石灯亮：强制开；记下“亮过”用于亮→灭复位，并算作已初始化
tag @s add airport_search_redstone_init
tag @s add airport_search_redstone
tag @s remove airport_search_off
data merge entity @s {brightness:{block:15,sky:15}}
