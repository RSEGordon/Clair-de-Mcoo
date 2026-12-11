execute if entity @s[tag=airport_papi_rot_0] run data merge entity @s {transformation:{translation:[-0.3f,1.2f,-0.0975f],left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f],scale:[0.6f,0.6f,0.075f]}}
execute if entity @s[tag=airport_papi_rot_90] run data merge entity @s {transformation:{translation:[-0.0975f,1.2f,0.3f],left_rotation:[0f,0.707107f,0f,0.707107f],right_rotation:[0f,0f,0f,1f],scale:[0.6f,0.6f,0.075f]}}
execute if entity @s[tag=airport_papi_rot_180] run data merge entity @s {transformation:{translation:[0.3f,1.2f,0.0975f],left_rotation:[0f,1f,0f,0f],right_rotation:[0f,0f,0f,1f],scale:[0.6f,0.6f,0.075f]}}
execute if entity @s[tag=airport_papi_rot_270] run data merge entity @s {transformation:{translation:[0.0975f,1.2f,-0.3f],left_rotation:[0f,0.707107f,0f,-0.707107f],right_rotation:[0f,0f,0f,1f],scale:[0.6f,0.6f,0.075f]}}
execute store result score #hx airport.papi run data get entity @s Pos[0] 1000
execute store result score #hy airport.papi run data get entity @s Pos[1] 1000
execute store result score #hz airport.papi run data get entity @s Pos[2] 1000
execute store result score #px airport.papi run data get entity @p Pos[0] 1000
execute store result score #py airport.papi run data get entity @p Pos[1] 1000
execute store result score #pz airport.papi run data get entity @p Pos[2] 1000
scoreboard players operation #fwd airport.papi = #hz airport.papi
scoreboard players operation #fwd airport.papi -= #pz airport.papi
execute if entity @s[tag=airport_papi_rot_180] run scoreboard players operation #fwd airport.papi = #pz airport.papi
execute if entity @s[tag=airport_papi_rot_180] run scoreboard players operation #fwd airport.papi -= #hz airport.papi
execute if entity @s[tag=airport_papi_rot_90] run scoreboard players operation #fwd airport.papi = #hx airport.papi
execute if entity @s[tag=airport_papi_rot_90] run scoreboard players operation #fwd airport.papi -= #px airport.papi
execute if entity @s[tag=airport_papi_rot_270] run scoreboard players operation #fwd airport.papi = #px airport.papi
execute if entity @s[tag=airport_papi_rot_270] run scoreboard players operation #fwd airport.papi -= #hx airport.papi
scoreboard players operation #fwd airport.papi /= #c10 airport.papi
scoreboard players set #behind airport.papi 0
execute if score #fwd airport.papi matches ..0 run scoreboard players set #behind airport.papi 1
execute if score #behind airport.papi matches 1 run data merge entity @s {block_state:{Name:"minecraft:white_concrete"}}
scoreboard players set #ok airport.papi 0
execute if score #fwd airport.papi matches 1000.. run scoreboard players set #ok airport.papi 1
scoreboard players operation #d2 airport.papi = #fwd airport.papi
scoreboard players operation #d2 airport.papi *= #fwd airport.papi
scoreboard players operation #t airport.papi = #d2 airport.papi
scoreboard players operation #t airport.papi /= #c100 airport.papi
execute if entity @s[tag=airport_papi_i0] run scoreboard players operation #t airport.papi *= #k62 airport.papi
execute if entity @s[tag=airport_papi_i1] run scoreboard players operation #t airport.papi *= #k46 airport.papi
execute if entity @s[tag=airport_papi_i2] run scoreboard players operation #t airport.papi *= #k14 airport.papi
execute if entity @s[tag=airport_papi_i3] run scoreboard players operation #t airport.papi *= #k02 airport.papi
scoreboard players operation #t airport.papi /= #c1000 airport.papi
scoreboard players operation #thi airport.papi = #t airport.papi
scoreboard players operation #thi airport.papi *= #c11 airport.papi
scoreboard players operation #thi airport.papi /= #c10 airport.papi
scoreboard players operation #tlo airport.papi = #t airport.papi
scoreboard players operation #tlo airport.papi *= #c9 airport.papi
scoreboard players operation #tlo airport.papi /= #c10 airport.papi
scoreboard players operation #dy airport.papi = #py airport.papi
scoreboard players operation #dy airport.papi -= #hy airport.papi
scoreboard players add #dy airport.papi 120
scoreboard players operation #dy airport.papi /= #c10 airport.papi
scoreboard players operation #dy2 airport.papi = #dy airport.papi
scoreboard players operation #dy2 airport.papi *= #dy airport.papi
execute if score #ok airport.papi matches 1 if data entity @s {block_state:{Name:"minecraft:red_concrete"}} if score #dy airport.papi matches 1.. if score #dy2 airport.papi > #thi airport.papi run data merge entity @s {block_state:{Name:"minecraft:white_concrete"}}
execute if score #ok airport.papi matches 1 if data entity @s {block_state:{Name:"minecraft:white_concrete"}} unless score #dy airport.papi matches 1.. run data merge entity @s {block_state:{Name:"minecraft:red_concrete"}}
execute if score #ok airport.papi matches 1 if data entity @s {block_state:{Name:"minecraft:white_concrete"}} if score #dy airport.papi matches 1.. if score #tlo airport.papi >= #dy2 airport.papi run data merge entity @s {block_state:{Name:"minecraft:red_concrete"}}
