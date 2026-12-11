# 只处理名字精确匹配的纸（兼容纯字符串 / 文本组件两种存法）
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"白色跑道边线灯"}}} run function airport:convert_white
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"白色跑道边线灯"}}}} run function airport:convert_white

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"黄色跑道边线灯"}}} run function airport:convert_yellow
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"黄色跑道边线灯"}}}} run function airport:convert_yellow

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"蓝色滑行道边线灯"}}} run function airport:convert_blue
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"蓝色滑行道边线灯"}}}} run function airport:convert_blue

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"白色跑道中线灯"}}} run function airport:convert_center_white
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"白色跑道中线灯"}}}} run function airport:convert_center_white

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"绿色滑行道中线灯"}}} run function airport:convert_center_green
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"绿色滑行道中线灯"}}}} run function airport:convert_center_green

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"跑道端灯"}}} run function airport:convert_end_red
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"跑道端灯"}}}} run function airport:convert_end_red

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"红色跑道中线灯"}}} run function airport:convert_center_red
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"红色跑道中线灯"}}}} run function airport:convert_center_red
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"快速出口滑行道指示灯"}}} run function airport:convert_retil
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"快速出口滑行道指示灯"}}}} run function airport:convert_retil
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"跑道接地带灯"}}} run function airport:convert_tdz
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"跑道接地带灯"}}}} run function airport:convert_tdz
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"侧边短排灯"}}} run function airport:convert_side_row
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"侧边短排灯"}}}} run function airport:convert_side_row
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"进近中线灯"}}} run function airport:convert_approach
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"进近中线灯"}}}} run function airport:convert_approach
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"PAPI灯"}}} run function airport:convert_papi
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"PAPI灯"}}}} run function airport:convert_papi

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"跑道警戒灯"}}} run function airport:convert_guard
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"跑道警戒灯"}}}} run function airport:convert_guard

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"跑道入口翼排灯"}}} run function airport:convert_wingbar
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"跑道入口翼排灯"}}}} run function airport:convert_wingbar

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"障碍灯"}}} run function airport:convert_obstruction
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"障碍灯"}}}} run function airport:convert_obstruction

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"绿色直升机坪灯"}}} run function airport:convert_helipad
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"绿色直升机坪灯"}}}} run function airport:convert_helipad

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"白色直升机坪灯"}}} run function airport:convert_helipad_white
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"白色直升机坪灯"}}}} run function airport:convert_helipad_white

execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"光束灯"}}} run function airport:convert_search
execute if entity @s run execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"光束灯"}}}} run function airport:convert_search