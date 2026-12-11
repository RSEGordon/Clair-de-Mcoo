tag @s remove airport_papi_rot_0
tag @s remove airport_papi_rot_90
tag @s remove airport_papi_rot_180
tag @s remove airport_papi_rot_270
tag @s add airport_papi_rot_0
execute if entity @p[distance=..8,y_rotation=45.1..134.9] run tag @s add airport_papi_rot_270
execute if entity @p[distance=..8,y_rotation=135.1..224.9] run tag @s add airport_papi_rot_180
execute if entity @p[distance=..8,y_rotation=-180.0..-135.1] run tag @s add airport_papi_rot_180
execute if entity @p[distance=..8,y_rotation=-134.9..-45.1] run tag @s add airport_papi_rot_90
execute if entity @s[tag=airport_papi_rot_270] run tag @s remove airport_papi_rot_0
execute if entity @s[tag=airport_papi_rot_180] run tag @s remove airport_papi_rot_0
execute if entity @s[tag=airport_papi_rot_90] run tag @s remove airport_papi_rot_0

tag @s add airport_kind_papi
tag @s add airport_light_papi
function airport:convert_now