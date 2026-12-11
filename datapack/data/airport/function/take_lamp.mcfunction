# 由 advancement 触发：玩家右键了某个实体
# 只处理"视线前方 1.5 格内正好有灯具交互箱"的情况
execute anchored eyes positioned ^ ^ ^2.5 run function airport:take_lamp_ray
advancement revoke @s only airport:pickup_lamp
