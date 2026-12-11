execute as @e[type=minecraft:block_display,tag=airport_papi_head] at @s if entity @p[distance=..160] run function airport:papi_head_update
execute as @e[type=minecraft:block_display,tag=airport_papi_head] at @s unless entity @p[distance=..160] run data merge entity @s {block_state:{Name:"minecraft:white_concrete"}}
