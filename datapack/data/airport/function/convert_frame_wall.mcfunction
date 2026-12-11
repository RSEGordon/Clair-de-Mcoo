execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"机动车信号灯"}}} run function airport:convert_sig1
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"机动车信号灯"}}}} run function airport:convert_sig1
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"人行横道信号灯"}}} run function airport:convert_pedestrian
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"人行横道信号灯"}}}} run function airport:convert_pedestrian
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"黄闪警示灯"}}} run function airport:convert_warning
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"黄闪警示灯"}}}} run function airport:convert_warning
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"道口信号灯"}}} run function airport:convert_crossing
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"道口信号灯"}}}} run function airport:convert_crossing
# 26.23.4 改名：A型区段信号机（原 区间信号机）/ B型区段信号机（原 进站信号机）；旧名保留兼容
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"A型区段信号机"}}} run function airport:convert_block_signal
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"A型区段信号机"}}}} run function airport:convert_block_signal
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"区间信号机"}}} run function airport:convert_block_signal
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"区间信号机"}}}} run function airport:convert_block_signal
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"B型区段信号机"}}} run function airport:convert_entry_signal
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"B型区段信号机"}}}} run function airport:convert_entry_signal
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":"进站信号机"}}} run function airport:convert_entry_signal
execute if data entity @s {Item:{id:"minecraft:paper",components:{"minecraft:custom_name":{text:"进站信号机"}}}} run function airport:convert_entry_signal
